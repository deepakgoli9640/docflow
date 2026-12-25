#!/usr/bin/env bash
# End-to-end test of City Hospital Billing against a running HPG (run connect-demo.sh first).
# Covers: payment request -> patient pays -> webhook marks the bill PAID; a lost response retried with the
# same key (HPG replays); the buggy-client fault (new key) stopped by HPG's duplicate-bill rule; a refund
# completed by webhook; reconciliation. Needs curl, jq; HPG in full mode (notification-service for webhooks).
set -euo pipefail

GW=${GW:-http://localhost:8080}
BILLING=${BILLING:-http://localhost:8095}
DESK=${DESK:-desk:desk}
command -v jq >/dev/null || { echo "jq is required"; exit 1; }

step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
expect() { if [[ "$1" != "$2" ]]; then echo "FAIL: $3 (expected $1, got $2)"; exit 1; fi; echo "ok: $3 -> $2"; }
api() { curl -sf -u "$DESK" -X "$1" "$BILLING/api$2" -H 'Content-Type: application/json' ${3:+-d "$3"}; }
faults() { api PUT /faults "$1" >/dev/null; }
bill_json() { jq -n --arg d "$1" --arg a "$2" '{patientName:"Asha Rao", patientEmail:"asha.rao@example.com",
  patientPhone:"+919800001234", description:$d, amount:$a}'; }
wait_status() { # wait_status <billNo> <status> [seconds]
  local s
  for ((i = 0; i < ${3:-30}; i++)); do
    s=$(api GET "/bills/$1" | jq -r .bill.status)
    [[ $s == "$2" ]] && { echo "$s"; return 0; }
    sleep 1
  done
  echo "$s"
}
pay() { # pay <checkoutUrl>: the patient pays on HPG's (simulated) checkout page
  local path=${1#*://*/}
  curl -sf -o /dev/null -X POST "$GW/$path/simulate" -d outcome=SUCCESS
}

faults '{"LOSE_FIRST_RESPONSE":false,"DOUBLE_SEND":false,"NEW_KEY_ON_RETRY":false,"HPG_UNREACHABLE":false}'

step "1. Raise a bill: the payment request goes out through the outbox"
B=$(api POST /bills "$(bill_json 'Consultation and lab tests' 1500.00)" | jq -r .bill.billNo)
expect AWAITING_PAYMENT "$(wait_status "$B" AWAITING_PAYMENT)" "$B accepted by HPG"
URL=$(api GET "/bills/$B" | jq -r .bill.checkoutUrl)
echo "payment link: $URL"

step "2. The patient pays; HPG's webhook (or the poller) marks the bill PAID"
pay "$URL"
expect PAID "$(wait_status "$B" PAID 60)" "$B paid"
api GET "/bills/$B" | jq -r '.history[] | "  \(.source)\t\(.toStatus)\t\(.note)"'

step "3. Lost response: HPG creates the payment but the answer is dropped; the retry replays it"
faults '{"LOSE_FIRST_RESPONSE":true}'
B2=$(api POST /bills "$(bill_json 'X-ray' 800.00)" | jq -r .bill.billNo)
expect AWAITING_PAYMENT "$(wait_status "$B2" AWAITING_PAYMENT 30)" "$B2 accepted"
faults '{"LOSE_FIRST_RESPONSE":false}'
J=$(api GET "/bills/$B2")
jq -r '.requests[0].attempts[] | "  attempt \(.attemptNo): \(.outcome) \(.detail)"' <<<"$J"
expect "TIMEOUT REPLAYED" "$(jq -r '[.requests[0].attempts[].outcome] | join(" ")' <<<"$J")" "same key, replayed"
expect 1 "$(jq -r '[.requests[0].attempts[].sentKey] | unique | length' <<<"$J")" "keys used"

step "4. Buggy client (new key on retry): HPG's one-live-payment-per-bill rule stops the duplicate"
faults '{"LOSE_FIRST_RESPONSE":true,"NEW_KEY_ON_RETRY":true}'
B3=$(api POST /bills "$(bill_json 'Physiotherapy' 600.00)" | jq -r .bill.billNo)
expect AWAITING_PAYMENT "$(wait_status "$B3" AWAITING_PAYMENT 30)" "$B3 accepted"
faults '{"LOSE_FIRST_RESPONSE":false,"NEW_KEY_ON_RETRY":false}'
J=$(api GET "/bills/$B3")
jq -r '.requests[0].attempts[] | "  attempt \(.attemptNo): \(.outcome) key \(.sentKey[0:8]) \(.detail)"' <<<"$J"
expect "TIMEOUT DUPLICATE" "$(jq -r '[.requests[0].attempts[].outcome] | join(" ")' <<<"$J")" "409 DUPLICATE_PAYMENT, linked"

step "5. Refund part of the paid bill; refund.completed (or the poller) updates it"
api POST "/bills/$B/refunds" '{"amount":"500.00","reason":"Insurance covered the lab tests"}' >/dev/null
expect PARTIALLY_REFUNDED "$(wait_status "$B" PARTIALLY_REFUNDED 90)" "$B partly refunded"

step "6. Reconciliation against HPG"
api POST "/reconciliation/run?hours=1" | jq -r '.run | "checked \(.checked), matched \(.matched), fixed \(.fixed), open \(.openIssues)"'

echo
echo "PASSED"
