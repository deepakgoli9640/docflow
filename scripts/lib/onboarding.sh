# Shared helpers for hospital onboarding (source after GW is set).
#
# Locally every email lands in Mailpit (http://localhost:8025); these helpers read the verification code
# from Mailpit's API the way a person would read it in their inbox.

MAILPIT=${MAILPIT:-http://localhost:8025}

# mailpit_code <email> [seconds]: prints the newest 6-digit HPG verification code emailed to <email>
mailpit_code() {
  local email=$1 timeout=${2:-15} code
  for ((i = 0; i < timeout; i++)); do
    code=$(curl -sf "$MAILPIT/api/v1/messages?limit=100" 2>/dev/null | jq -r --arg e "$email" \
      '[.messages[] | select(any(.To[]; .Address == $e))][0].Subject // ""' | grep -oE '^[0-9]{6}' || true)
    if [[ -n $code ]]; then echo "$code"; return 0; fi
    sleep 1
  done
  echo "No verification email to $email in Mailpit ($MAILPIT). Is Mailpit running?" >&2
  return 1
}

# kyc_json <account holder> [account number]: KYC details for a private limited company (PAN AAACH1234K)
kyc_json() {
  jq -n --arg holder "$1" --arg acct "${2:-50100012345678}" '{
    businessType: "PRIVATE_LIMITED", pan: "AAACH1234K", gstin: "29AAACH1234K1Z5",
    registrationNumber: "KA/BLR/CE/2019/0042",
    authorisedSignatory: {name: "Dr. Asha Rao", designation: "Director"},
    bankAccount: {accountHolderName: $holder, accountNumber: $acct, ifsc: "HDFC0001234"}}'
}

# verify_email <merchant token> <email>: reads the code from Mailpit and confirms it
verify_email() {
  local code
  code=$(mailpit_code "$2") || return 1
  curl -sf -X POST "$GW/api/v1/merchants/me/email-verification/confirm" -H "Authorization: Bearer $1" \
    -H 'Content-Type: application/json' -d "{\"code\":\"$code\"}" | jq -e '.emailVerified == true' >/dev/null
}
