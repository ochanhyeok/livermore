#!/usr/bin/env bash
# Livermore demo: A2A quote -> human-approved HSP payment -> hard crash right after submit
# -> restart -> recovery by query only -> finalized -> receipt on HSK Chain. Zero duplicates.
#
#   scripts/demo.sh          interactive (asks before signing and before submitting)
#   scripts/demo.sh --yes    approve automatically (for rehearsals)
#
# Needs: .env with CHAOS_ENABLED=true (see .env.example). Runs on port ${PORT:-8080}.
set -euo pipefail
cd "$(dirname "$0")/.."

PORT="${PORT:-8080}"
BASE="http://localhost:$PORT"
JAR="build/libs/livermore-0.1.0.jar"
LOG="data/demo-app.log"
AUTO="${1:-}"
KEY="demo-$(date +%s)"
TASK="Translate the HSK Chain whitepaper abstract into Korean"

bold() { printf '\n\033[1m%s\033[0m\n' "$*"; }
step() { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
json() { python3 -c "import sys,json; d=json.load(sys.stdin); $1"; }
# Stop if the payment is not where we expect it, and say why (balance, policy, gateway error...).
expect() {
  local s; s=$(echo "$1" | json "print(d['status'])")
  if [[ "$s" != "$2" ]]; then
    echo "  stopped at $s (expected $2): $(echo "$1" | json "print(d.get('lastError') or '')")"
    exit 1
  fi
}

start_app() {
  mkdir -p data
  java -jar "$JAR" >>"$LOG" 2>&1 &
  for _ in $(seq 1 80); do curl -sf "$BASE/actuator/health" >/dev/null && return 0; sleep 0.5; done
  echo "app did not start; see $LOG"; tail -40 "$LOG"; exit 1
}

confirm() {
  [[ "$AUTO" == "--yes" ]] && { echo "  (auto-approved: --yes)"; return 0; }
  read -r -p "  $1 [y/N] " a; [[ "$a" == "y" || "$a" == "Y" ]] || { echo "  not approved; stopping."; exit 0; }
}

review() {
  json "
r=d['nextAction']['review']
print('  pay_to          ', r['pay_to'])
print('  payer           ', r['payer'])
print('  token_total_raw ', r['token_total_raw'], '(' + r['token_amount'] + ')')
print('  quote expires   ', r['quote_expires_at'])"
}

[[ -f "$JAR" ]] || ./gradlew -q bootJar
if curl -sf "$BASE/actuator/health" >/dev/null; then echo "Something is already running on $PORT. Stop it first."; exit 1; fi

bold "Livermore — exactly-once agent payments (HSP + HSK Chain)"
step "Start payer + receiver agents"
start_app
curl -s "$BASE/admin/stats" | json "print('  HSP mode:', d['hsp_mode'], '| payer:', d['payer'], '| registry:', d['registry'])"

step "A2A discovery: receiver agent card"
curl -s "$BASE/.well-known/agent-card.json" | json "print('  ', d['name'], '—', d['skills'][0]['description']); print('   pays via:', d['payment']['settlement'], '| merchant:', d['payment']['merchant_name'])"

step "Payer agent asks for terms and opens a payment (Idempotency-Key: $KEY)"
echo "  Chaos armed: the server will be killed right after submit_payment reaches the gateway."
P=$(curl -s -X POST "$BASE/payments" -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" \
      -H 'X-Chaos-Crash-At: AFTER_SUBMIT' -d "{\"task\":\"$TASK\"}")
ID=$(echo "$P" | json "print(d['id'])")
echo "$P" | json "print('  payment', d['id'][:8], '→', d['status'], '| flow_id', d['flowId'], '|', d['amountUsd'], 'USD')"
expect "$P" AWAITING_SIGN_APPROVAL

step "Same request again (client retry) → same payment, no second order"
curl -s -D - -o /dev/null -X POST "$BASE/payments" -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" \
     -d "{\"task\":\"$TASK\"}" | grep -iE "^HTTP|Idempotent-Replayed" | sed 's/^/  /'

step "Human approval 1/2 — sign the EIP-712 authorization?"
echo "$P" | review
confirm "Approve signing?"
RAW=$(echo "$P" | json "print(d['tokenTotalRaw'])")
P=$(curl -s -X POST "$BASE/payments/$ID/approve-sign" -H 'Content-Type: application/json' -d "{\"tokenTotalRaw\":\"$RAW\"}")
expect "$P" AWAITING_SUBMIT_APPROVAL
echo "$P" | json "print('  → signed; finalize_payment returned the mandate →', d['status'])"

step "Human approval 2/2 — submit to the HSP gateway?"
echo "$P" | review
confirm "Approve submission?"
curl -s -m 15 -X POST "$BASE/payments/$ID/approve-submit" -H 'Content-Type: application/json' \
     -d "{\"tokenTotalRaw\":\"$RAW\"}" >/dev/null 2>&1 || true
sleep 1
if curl -sf "$BASE/actuator/health" >/dev/null; then echo "  (server still up — is CHAOS_ENABLED=true in .env?)"; else
  printf '  \033[1;31m💥 server crashed (JVM halted) after the gateway accepted the submission\033[0m\n'
  echo "  DB says: SUBMITTING — we never saw the gateway's answer."
fi

step "Restart"
start_app
grep -E "RECOVERY|RECOVERED" "$LOG" | tail -2 | sed -E 's/^.*(RECOVER)/  \1/'

step "Waiting for the gateway to finalize (query_payment every 15 s, never resubmitting)"
for _ in $(seq 1 40); do
  S=$(curl -s "$BASE/payments/$ID" | json "print(d['status'])")
  printf '  status: %s\n' "$S"
  [[ "$S" == "RECORDED_ONCHAIN" || "$S" == "FAILED" || "$S" == "REJECTED" ]] && break
  if [[ "$S" == "FINALIZED" ]] && curl -s "$BASE/admin/stats" | json "import sys; sys.exit(0 if d['registry'].startswith('enabled') else 1)"; then :; elif [[ "$S" == "FINALIZED" ]]; then break; fi
  sleep 8
done

step "Audit trail"
curl -s "$BASE/payments/$ID" | json "
for e in d['events']: print('  ', (e['from'] or '-').ljust(24), '→', e['to'].ljust(24), e['note'][:96])
print()
print('  submit_payment calls for this payment:', d['submitCalls'])
print('  attribution_verified:', d['attributionVerified'], '| HSP tx:', d['txSignature'] or 'n/a')
if d['registryTxHash']: print('  HSK Chain receipt tx:', d['registryTxHash'])"

step "Exactly-once scoreboard"
curl -s "$BASE/admin/stats" | json "
print('  payments_submitted_more_than_once:', d['payments_submitted_more_than_once'])
g=d.get('gateway_view') or {}
if g: print('  gateway saw submit_payment calls:', g.get('submit_payment_calls'), '| orders with duplicate submit:', g.get('orders_with_duplicate_submit'))"

bold "Done. App still running on $BASE (stop with: pkill -f $JAR)"
