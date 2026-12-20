#!/usr/bin/env bash
# Creates a payment, pays it with the simulated provider and waits until it can be refunded. Prints its id.
#
#   ./scripts/make-refundable-payment.sh                 # ₹750.00 for City Hospital (the demo data)
#   ./scripts/make-refundable-payment.sh 1500.00         # another amount
#   KEY_ID=hpgk_... KEY_SECRET=... ./scripts/make-refundable-payment.sh   # another hospital
#   BASE_URL=https://... ./scripts/make-refundable-payment.sh
#
# The hospital key comes from KEY_ID / KEY_SECRET, or else from the demo data's sign-in details
# (.devcontainer/.state/seed-output.txt in Codespaces and Dev Containers). Needs curl and jq, and a stack
# running the simulated payment provider (the local default). A payment can only be refunded with the key of
# the hospital that created it.
#
# Last lines of the output, for scripts:  PAYMENT_ID=<id>
set -euo pipefail
cd "$(dirname "$0")/.."

BASE_URL="${BASE_URL:-http://localhost:8080}"
AMOUNT="${1:-750.00}"
SEED_OUTPUT=.devcontainer/.state/seed-output.txt

fail() { echo "error: $*" >&2; exit 1; }
command -v jq >/dev/null || fail "jq is required (sudo apt-get install -y jq)."
[[ "$AMOUNT" =~ ^[0-9]+\.[0-9]{2}$ ]] || fail "amount must look like 750.00 (got '$AMOUNT')."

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

TOKEN=$(curl -s -u "$KEY_ID:$KEY_SECRET" -d grant_type=client_credentials "$BASE_URL/oauth2/token" | jq -r '.access_token // empty')
[[ -n "$TOKEN" ]] || fail "sign-in failed at $BASE_URL. Is HPG running, and is the key right (and the hospital ACTIVE)?"
AUTH=(-H "Authorization: Bearer $TOKEN")

echo "Creating a payment of INR $AMOUNT..."
PAYMENT=$(curl -s -X POST "$BASE_URL/api/v1/payments" "${AUTH[@]}" -H "Idempotency-Key: $(uuid)" \
  -H 'Content-Type: application/json' \
  -d "{\"merchantReference\":\"OPD-REFUND-$(date +%s)\",\"amount\":{\"amount\":\"$AMOUNT\",\"currency\":\"INR\"},\"description\":\"Refund test\",\"sendCheckoutLink\":false}")
PAYMENT_ID=$(jq -r '.id // empty' <<<"$PAYMENT")
[[ -n "$PAYMENT_ID" ]] || fail "could not create the payment: $(jq -c '{errorCode, detail}' <<<"$PAYMENT" 2>/dev/null || echo "$PAYMENT")"
CHECKOUT=$(jq -r '.checkoutUrl' <<<"$PAYMENT")

echo "Paying it with the simulated provider..."
CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$BASE_URL/checkout/${CHECKOUT##*/}/simulate?outcome=SUCCESS")
[[ "$CODE" == 200 ]] || fail "simulated payment returned HTTP $CODE (is the provider 'simulated'? Real Razorpay needs a real checkout)."

status() { curl -s "$BASE_URL/api/v1/payments/$PAYMENT_ID" "${AUTH[@]}" | jq -r '.status'; }
STATUS=""
for _ in $(seq 1 20); do
  STATUS=$(status)
  [[ "$STATUS" == AUTHORIZED ]] && {   # manual-capture hospitals: take the money now
    echo "Capturing it (the hospital uses manual capture)..."
    curl -s -o /dev/null -X POST "$BASE_URL/api/v1/payments/$PAYMENT_ID/capture" "${AUTH[@]}" -H "Idempotency-Key: $(uuid)"
  }
  [[ "$STATUS" == CAPTURED ]] && break
  sleep 1
done
[[ "$STATUS" == CAPTURED ]] || fail "payment $PAYMENT_ID is $STATUS, not CAPTURED, after 20 s."

# refund-service learns about the capture through Kafka: wait until it accepts refunds for this payment.
echo "Waiting until refund-service knows about it..."
# Probe with MORE than was paid: refund-service answers PAYMENT_NOT_YET_REFUNDABLE until the capture has arrived,
# then REFUND_EXCEEDS_CAPTURED_AMOUNT. Neither creates a refund.
TOO_MUCH=$(awk -v a="$AMOUNT" 'BEGIN { printf "%.2f", a + 1 }')
READY=""
for _ in $(seq 1 30); do
  PROBE=$(curl -s -X POST "$BASE_URL/api/v1/refunds" "${AUTH[@]}" -H "Idempotency-Key: $(uuid)" \
    -H 'Content-Type: application/json' \
    -d "{\"paymentId\":\"$PAYMENT_ID\",\"amount\":{\"amount\":\"$TOO_MUCH\",\"currency\":\"INR\"}}")
  CODE=$(jq -r '.errorCode // empty' <<<"$PROBE")
  [[ "$CODE" == REFUND_EXCEEDS_CAPTURED_AMOUNT ]] && { READY=yes; break; }
  [[ "$CODE" == PAYMENT_NOT_YET_REFUNDABLE ]] || fail "unexpected answer from refund-service: $(jq -c . <<<"$PROBE" 2>/dev/null || echo "$PROBE")"
  sleep 1
done
[[ -n "$READY" ]] || fail "refund-service still does not know payment $PAYMENT_ID after 30 s (is it running? docker compose logs refund-service)."

cat <<EOF

Ready to refund: INR $AMOUNT captured.

  PAYMENT_ID=$PAYMENT_ID

Refund part of it:
  curl -s -X POST $BASE_URL/api/v1/refunds -H "Authorization: Bearer \$TOKEN" \\
    -H "Idempotency-Key: \$(cat /proc/sys/kernel/random/uuid)" -H 'Content-Type: application/json' \\
    -d '{"paymentId":"$PAYMENT_ID","amount":{"amount":"200.00","currency":"INR"},"reason":"Test cancelled"}'
(use the same hospital's key for \$TOKEN; in Postman or the dashboard, sign in as that hospital)
PAYMENT_ID=$PAYMENT_ID
EOF
