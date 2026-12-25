#!/usr/bin/env bash
# End-to-end test of realistic hospital onboarding through the API gateway (http://localhost:8080):
# register -> email code (read from Mailpit) -> KYC with bank account check -> operations review -> ACTIVE
# -> first payment. Requires curl, jq, and the stack running:
#   docker compose -f deploy/docker-compose.yml --profile infra --profile core up -d
set -euo pipefail

cd "$(dirname "$0")/.."
GW=${GW:-http://localhost:8080}
OPS_SECRET=$(grep '^HPG_OPS_CLIENT_SECRET=' deploy/env/.env | cut -d= -f2-)
command -v jq >/dev/null || { echo "jq is required"; exit 1; }
# shellcheck source=lib/onboarding.sh
source scripts/lib/onboarding.sh

step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
expect() { # expect <expected> <actual> <label>
    if [[ "$1" != "$2" ]]; then echo "FAIL: $3 (expected $1, got $2)"; exit 1; fi
    echo "ok: $3 -> $2"
}
call() { # call <method> <path> <token> [json]: prints the body, then the HTTP status on the last line
  curl -s -w '\n%{http_code}' -X "$1" "$GW$2" -H "Authorization: Bearer $3" -H 'Content-Type: application/json' \
    ${4:+-d "$4"}
}
status_of() { tail -1 <<<"$1"; }
body_of() { sed '$d' <<<"$1"; }

step "1. Register (public): the hospital gets an API key at once and starts PENDING_ACTIVATION"
EMAIL="billing+$(date +%s%N)@sunrisehospital.example"
REG=$(curl -sf -X POST "$GW/api/v1/merchants" -H 'Content-Type: application/json' \
  -d "{\"legalName\":\"Sunrise Hospital Pvt Ltd\",\"displayName\":\"Sunrise Hospital\",\"contactEmail\":\"$EMAIL\",\"contactPhone\":\"+919800004321\"}")
MID=$(jq -r .merchant.id <<<"$REG")
expect PENDING_ACTIVATION "$(jq -r .merchant.status <<<"$REG")" "status after registering"
echo "next step: $(jq -r .nextStep <<<"$REG")"
TOKEN=$(curl -sf -u "$(jq -r .apiKey.keyId <<<"$REG"):$(jq -r .apiKey.keySecret <<<"$REG")" \
  -d grant_type=client_credentials "$GW/oauth2/token" | jq -r .access_token)
OPS=$(curl -sf -u "ops-console:$OPS_SECRET" -d grant_type=client_credentials "$GW/oauth2/token" | jq -r .access_token)

step "2. Nothing works for money yet"
R=$(call POST /api/v1/admin/merchants/"$MID"/activate "$OPS" '{"reason":"skip it"}')
expect 409 "$(status_of "$R")" "plain activation before onboarding"
expect ONBOARDING_INCOMPLETE "$(body_of "$R" | jq -r .errorCode)" "error code"
R=$(call PUT /api/v1/merchants/me/kyc "$TOKEN" "$(kyc_json 'SUNRISE HOSPITAL PRIVATE LIMITED')")
expect EMAIL_NOT_VERIFIED "$(body_of "$R" | jq -r .errorCode)" "KYC before verifying the email"

step "3. Verify the email with the code from Mailpit (wrong code first)"
R=$(call POST /api/v1/merchants/me/email-verification/confirm "$TOKEN" '{"code":"000000"}')
CODE=$(mailpit_code "$EMAIL")
if [[ $CODE != 000000 ]]; then
  expect 422 "$(status_of "$R")" "wrong code"
  echo "remaining attempts: $(body_of "$R" | jq -r .remainingAttempts)"
fi
R=$(call POST /api/v1/merchants/me/email-verification/confirm "$TOKEN" "{\"code\":\"$CODE\"}")
expect true "$(body_of "$R" | jq -r .emailVerified)" "email verified with the emailed code"
echo "next: $(body_of "$R" | jq -r .nextAction)"

step "4. Submit KYC with someone else's bank account: the bank check catches it"
R=$(call PUT /api/v1/merchants/me/kyc "$TOKEN" "$(kyc_json 'SUNRISE HOSPITAL PRIVATE LIMITED' 50100012341111)")
expect NAME_MISMATCH "$(body_of "$R" | jq -r .bankAccount.check.status)" "account in another name"
R=$(call POST /api/v1/admin/merchants/"$MID"/kyc/approve "$OPS" '{"reason":"looks fine"}')
expect BANK_ACCOUNT_NOT_VERIFIED "$(body_of "$R" | jq -r .errorCode)" "operations cannot approve it"

step "5. Resubmit with the hospital's own account"
R=$(call PUT /api/v1/merchants/me/kyc "$TOKEN" "$(kyc_json 'Sunrise Hospital Private Limited')")
expect VERIFIED "$(body_of "$R" | jq -r .bankAccount.check.status)" "bank check"
echo "bank: $(body_of "$R" | jq -r .bankAccount.check.message)"
expect OPERATIONS "$(call GET /api/v1/merchants/me/onboarding "$TOKEN" | sed '$d' | jq -r .waitingOn)" "now waiting on"

step "6. Operations review: queue, details, reject, resubmit, approve"
R=$(call GET "/api/v1/admin/merchants?kycStatus=SUBMITTED&sort=updatedAt,asc&size=100" "$OPS")
expect true "$(body_of "$R" | jq --arg id "$MID" '[.content[].id] | index($id) != null')" "hospital is in the review queue"
expect AAACH1234K "$(call GET /api/v1/admin/merchants/"$MID"/kyc "$OPS" | sed '$d' | jq -r .pan)" "reviewer sees the full PAN"
R=$(call POST /api/v1/admin/merchants/"$MID"/kyc/reject "$OPS" '{"reason":"Upload a current registration certificate."}')
expect REJECTED "$(body_of "$R" | jq -r .kycStatus)" "reject"
call GET /api/v1/merchants/me/onboarding "$TOKEN" | sed '$d' | jq -r '"hospital sees: " + .nextAction'
R=$(call PUT /api/v1/merchants/me/kyc "$TOKEN" "$(kyc_json 'Sunrise Hospital Private Limited' | jq '.registrationNumber = "KA/BLR/CE/2024/0042"')")
expect SUBMITTED "$(body_of "$R" | jq -r .status)" "resubmitted"
R=$(call POST /api/v1/admin/merchants/"$MID"/kyc/approve "$OPS" '{"reason":"Renewed certificate verified"}')
expect 200 "$(status_of "$R")" "approve"
expect ACTIVE "$(body_of "$R" | jq -r .status)" "approval activates the hospital"

step "7. The hospital can take payments once the activation reaches payment-service (Kafka)"
# shellcheck source=lib/merchant.sh
source scripts/lib/merchant.sh
wait_until_payable AUTO 60 && echo "ok: payment created"

step "8. Audit trail"
docker compose -f deploy/docker-compose.yml exec -T postgres psql -U postgres -d merchant_db -tA -c \
  "SELECT action FROM merchant_audit_log WHERE merchant_id = '$MID' ORDER BY id" 2>/dev/null | paste -sd' ' - \
  || echo "(skipped: needs docker compose access to postgres)"

printf '\n\033[1;32mOnboarding smoke test passed\033[0m (merchant %s; emails at %s)\n' "$MID" "$MAILPIT"
