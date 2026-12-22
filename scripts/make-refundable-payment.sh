#!/usr/bin/env bash
# Creates payments, pays them with the simulated provider and waits until they can be refunded. Prints their ids.
#
#   ./scripts/make-refundable-payment.sh                  # one ₹750.00 payment for City Hospital (the demo data)
#   ./scripts/make-refundable-payment.sh 1500.00          # another amount
#   ./scripts/make-refundable-payment.sh --count 10       # ten payments
#   ./scripts/make-refundable-payment.sh -n 5 2000.00     # five payments of ₹2000.00
#   KEY_ID=hpgk_... KEY_SECRET=... ./scripts/make-refundable-payment.sh   # another hospital
#   BASE_URL=https://... ./scripts/make-refundable-payment.sh
#
# The hospital key comes from KEY_ID / KEY_SECRET, or else from the demo data's sign-in details
# (.devcontainer/.state/seed-output.txt in Codespaces and Dev Containers). Needs curl and jq, and a stack
# running the simulated payment provider (the local default). A payment can only be refunded with the key of
# the hospital that created it. Each payment counts towards the hospital's daily limit.
#
# Last lines of the output, for scripts: one  PAYMENT_ID=<id>  line per payment.
set -euo pipefail
cd "$(dirname "$0")/.."

usage() { sed -n '2,16p' "$0" | sed 's/^# \{0,1\}//'; }
fail() { echo "error: $*" >&2; exit 1; }

BASE_URL="${BASE_URL:-http://localhost:8080}"
SEED_OUTPUT=.devcontainer/.state/seed-output.txt
COUNT=1
AMOUNT=750.00
while [[ $# -gt 0 ]]; do
  case "$1" in
    -n|--count) [[ $# -ge 2 ]] || fail "$1 needs a number."; COUNT="$2"; shift 2 ;;
    --count=*) COUNT="${1#*=}"; shift ;;
    -h|--help) usage; exit 0 ;;
    -*) fail "unknown option '$1' (see --help)." ;;
    *) AMOUNT="$1"; shift ;;
  esac
done

command -v jq >/dev/null || fail "jq is required (sudo apt-get install -y jq)."
[[ "$AMOUNT" =~ ^[0-9]+\.[0-9]{2}$ ]] || fail "amount must look like 750.00 (got '$AMOUNT')."
[[ "$COUNT" =~ ^[1-9][0-9]*$ && "$COUNT" -le 1000 ]] || fail "--count must be a number from 1 to 1000 (got '$COUNT')."

KEY_ID="${KEY_ID:-}"
KEY_SECRET="${KEY_SECRET:-}"
if [[ -z "$KEY_ID" || -z "$KEY_SECRET" ]]; then
  [[ -f "$SEED_OUTPUT" ]] || fail "no hospital key. Set KEY_ID and KEY_SECRET, or load the demo data first:
       ./scripts/seed-demo-data.sh | tee $SEED_OUTPUT"
  KEY_ID=$(grep -o 'API key ID: [^ ]*' "$SEED_OUTPUT" | awk '{print $4}' | head -1)
  KEY_SECRET=$(grep -A1 'API key ID' "$SEED_OUTPUT" | grep -o 'Secret: *[^ ]*' | awk '{print $2}' | head -1)
  [[ -n "$KEY_ID" && -n "$KEY_SECRET" ]] || fail "could not read the hospital key from $SEED_OUTPUT."
fi

uuid() { cat /proc/sys/kernel/random/uuid 2>/dev/null || uuidgen; }

# Tokens live 15 minutes; a long run signs in again every 5 minutes.
TOKEN=""; SIGNED_IN_AT=0
sign_in() {
  if [[ -z "$TOKEN" || $(( $(date +%s) - SIGNED_IN_AT )) -gt 300 ]]; then
    # "|| true": with set -e a refused connection would end the script before the helpful message below.
    TOKEN=$(curl -s -u "$KEY_ID:$KEY_SECRET" -d grant_type=client_credentials "$BASE_URL/oauth2/token" \
      | jq -r '.access_token // empty' 2>/dev/null || true)
    [[ -n "$TOKEN" ]] || fail "sign-in failed at $BASE_URL. Is HPG running, and is the key right (and the hospital ACTIVE)?"
    SIGNED_IN_AT=$(date +%s)
  fi
  AUTH=(-H "Authorization: Bearer $TOKEN")
}

# Creates one payment and leaves its id in PAYMENT_ID once refund-service accepts refunds for it.
make_one() {
  local n="$1" label="$2" payment checkout code status probe ready=""
  sign_in
  echo "$label Creating a payment of INR $AMOUNT..."
  # Unique per payment: a reference reused while a payment is live is refused (409 DUPLICATE_PAYMENT).
  payment=$(curl -s -X POST "$BASE_URL/api/v1/payments" "${AUTH[@]}" -H "Idempotency-Key: $(uuid)" \
    -H 'Content-Type: application/json' \
    -d "{\"merchantReference\":\"OPD-REFUND-$(date +%s%N)-$n\",\"amount\":{\"amount\":\"$AMOUNT\",\"currency\":\"INR\"},\"description\":\"Refund test\",\"sendCheckoutLink\":false}" || true)
  PAYMENT_ID=$(jq -r '.id // empty' <<<"$payment" 2>/dev/null || true)
  [[ -n "$PAYMENT_ID" ]] || fail "could not create payment $n: $(jq -c '{errorCode, detail}' <<<"$payment" 2>/dev/null || echo "$payment")"
  checkout=$(jq -r '.checkoutUrl' <<<"$payment")

  echo "$label Paying it with the simulated provider..."
  code=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$BASE_URL/checkout/${checkout##*/}/simulate?outcome=SUCCESS" || true)
  [[ "$code" == 200 ]] || fail "simulated payment returned HTTP $code (is the provider 'simulated'? Real Razorpay needs a real checkout)."

  for _ in $(seq 1 20); do
    status=$(curl -s "$BASE_URL/api/v1/payments/$PAYMENT_ID" "${AUTH[@]}" | jq -r '.status' 2>/dev/null || true)
    if [[ "$status" == AUTHORIZED ]]; then   # manual-capture hospitals: take the money now
      echo "$label Capturing it (the hospital uses manual capture)..."
      curl -s -o /dev/null -X POST "$BASE_URL/api/v1/payments/$PAYMENT_ID/capture" "${AUTH[@]}" -H "Idempotency-Key: $(uuid)"
    fi
    [[ "$status" == CAPTURED ]] && break
    sleep 1
  done
  [[ "$status" == CAPTURED ]] || fail "payment $PAYMENT_ID is $status, not CAPTURED, after 20 s."

  # refund-service learns about the capture through Kafka. Probe with MORE than was paid: it answers
  # PAYMENT_NOT_YET_REFUNDABLE until the capture has arrived, then REFUND_EXCEEDS_CAPTURED_AMOUNT. Neither creates a refund.
  echo "$label Waiting until refund-service knows about it..."
  for _ in $(seq 1 30); do
    probe=$(curl -s -X POST "$BASE_URL/api/v1/refunds" "${AUTH[@]}" -H "Idempotency-Key: $(uuid)" \
      -H 'Content-Type: application/json' \
      -d "{\"paymentId\":\"$PAYMENT_ID\",\"amount\":{\"amount\":\"$TOO_MUCH\",\"currency\":\"INR\"}}" || true)
    code=$(jq -r '.errorCode // empty' <<<"$probe" 2>/dev/null || true)
    [[ "$code" == REFUND_EXCEEDS_CAPTURED_AMOUNT ]] && { ready=yes; break; }
    [[ "$code" == PAYMENT_NOT_YET_REFUNDABLE ]] || fail "unexpected answer from refund-service: $(jq -c . <<<"$probe" 2>/dev/null || echo "$probe")"
    sleep 1
  done
  [[ -n "$ready" ]] || fail "refund-service still does not know payment $PAYMENT_ID after 30 s (is it running? docker compose logs refund-service)."
  echo "$label Ready: $PAYMENT_ID"
}

TOO_MUCH=$(awk -v a="$AMOUNT" 'BEGIN { printf "%.2f", a + 1 }')
IDS=()
for n in $(seq 1 "$COUNT"); do
  label=""; [[ "$COUNT" -gt 1 ]] && label="[$n/$COUNT]"
  make_one "$n" "$label"
  IDS+=("$PAYMENT_ID")
done

if [[ "$COUNT" -eq 1 ]]; then
  cat <<EOF

Ready to refund: INR $AMOUNT captured.

  PAYMENT_ID=${IDS[0]}

Refund part of it:
  curl -s -X POST $BASE_URL/api/v1/refunds -H "Authorization: Bearer \$TOKEN" \\
    -H "Idempotency-Key: \$(cat /proc/sys/kernel/random/uuid)" -H 'Content-Type: application/json' \\
    -d '{"paymentId":"${IDS[0]}","amount":{"amount":"200.00","currency":"INR"},"reason":"Test cancelled"}'
(use the same hospital's key for \$TOKEN; in Postman or the dashboard, sign in as that hospital)
EOF
else
  echo
  echo "Ready to refund: $COUNT payments of INR $AMOUNT captured."
  echo "All ids only:  ./scripts/make-refundable-payment.sh --count $COUNT | grep '^PAYMENT_ID=' | cut -d= -f2"
fi
printf 'PAYMENT_ID=%s\n' "${IDS[@]}"
