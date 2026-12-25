#!/usr/bin/env bash
# Demo helper: onboards a new hospital in HPG and connects City Hospital Billing to it, end to end.
#
# It plays three people in turn, each using only what they would really have:
#   1. The hospital, on HPG's public API: register, verify email (code from Mailpit), submit KYC.
#   2. HPG operations (needs HPG's ops secret from deploy/env/.env): approve the KYC, which activates it.
#   3. The hospital's IT team, on the billing system: save the API key and webhook secret, register the
#      webhook URL with HPG.
# By hand the same is: HPG dashboard "Register and start onboarding" -> billing Settings page.
#
# Needs curl and jq, HPG running (gateway on :8080, Mailpit on :8025) and billing running (:8095).
set -euo pipefail

HERE=$(cd "$(dirname "$0")/.." && pwd)
REPO=$(cd "$HERE/../.." && pwd)
GW=${GW:-http://localhost:8080}
BILLING=${BILLING:-http://localhost:8095}
DESK=${DESK:-desk:desk}
HPG_URL_FOR_BILLING=${HPG_URL_FOR_BILLING:-http://api-gateway:8080}  # as seen from the billing container
OPS_SECRET=${HPG_OPS_SECRET:-$(grep '^HPG_OPS_CLIENT_SECRET=' "$REPO/deploy/env/.env" | cut -d= -f2-)}
command -v jq >/dev/null || { echo "jq is required"; exit 1; }
# shellcheck source=../../../scripts/lib/onboarding.sh
source "$REPO/scripts/lib/onboarding.sh"

step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }

step "1. The hospital registers with HPG (public API)"
EMAIL="accounts+$(date +%s)@cityhospital.example"
REG=$(curl -sf -X POST "$GW/api/v1/merchants" -H 'Content-Type: application/json' \
  -d "{\"legalName\":\"City Hospital Pvt Ltd\",\"displayName\":\"City Hospital\",\"contactEmail\":\"$EMAIL\",\"contactPhone\":\"+919800001111\"}")
MID=$(jq -r .merchant.id <<<"$REG")
KEY_ID=$(jq -r .apiKey.keyId <<<"$REG")
KEY_SECRET=$(jq -r .apiKey.keySecret <<<"$REG")
WEBHOOK_SECRET=$(jq -r .webhookSecret <<<"$REG")
echo "merchant $MID, API key $KEY_ID (secrets shown once; kept only in this shell)"
TOKEN=$(curl -sf -u "$KEY_ID:$KEY_SECRET" -d grant_type=client_credentials "$GW/oauth2/token" | jq -r .access_token)

step "2. The hospital verifies its email and submits KYC"
verify_email "$TOKEN" "$EMAIL" && echo "email verified (code read from Mailpit)"
curl -sf -X PUT "$GW/api/v1/merchants/me/kyc" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d "$(kyc_json 'CITY HOSPITAL PRIVATE LIMITED')" | jq -r '"KYC submitted; bank check: " + .bankAccount.check.status'

step "3. HPG operations approve the KYC (this activates the hospital)"
OPS=$(curl -sf -u "ops-console:$OPS_SECRET" -d grant_type=client_credentials "$GW/oauth2/token" | jq -r .access_token)
curl -sf -X POST "$GW/api/v1/admin/merchants/$MID/kyc/approve" -H "Authorization: Bearer $OPS" \
  -H 'Content-Type: application/json' -d '{"reason":"Demo: documents verified"}' | jq -r '"hospital is " + .status'

step "4. The hospital's IT team connects City Hospital Billing"
curl -sf -u "$DESK" -X POST "$BILLING/api/connection" -H 'Content-Type: application/json' \
  -d "$(jq -n --arg u "$HPG_URL_FOR_BILLING" --arg k "$KEY_ID" --arg s "$KEY_SECRET" --arg w "$WEBHOOK_SECRET" \
        '{baseUrl:$u, keyId:$k, keySecret:$s, webhookSecret:$w}')" | jq -r .result
curl -sf -u "$DESK" -X POST "$BILLING/api/connection/webhook" | jq -r .result

echo
echo "Done. Open $BILLING (desk / desk) and raise a bill."
