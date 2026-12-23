#!/usr/bin/env bash
# Runs one scenario on a fresh database, then checks every ledger rule.
# Usage: load/run.sh races | traffic | ramp | kill-db | kill-app
# SECONDS_PER_STEP=600 load/run.sh traffic    runs for ten minutes.
set -euo pipefail
cd "$(dirname "$0")/.."

# A separate project, so this never touches the data of your own "docker compose up".
export COMPOSE_PROJECT_NAME=event-store-load
export MSYS_NO_PATHCONV=1 # Git Bash would rewrite container paths
export LEDGER_RATE_LIMIT=0 # one key sends 1,000 payments at once here
export LEDGER_RISK=false # it would block those as card testing, and results must stay comparable
NAME=${1:?races, traffic, ramp, kill-db or kill-app}
KEY=${LEDGER_OPERATOR_KEY:-local-operator-key}
CONFIRMED=docs/results/confirmed.log
DC="docker compose --profile monitoring --profile load"
trap 'rm -f "$CONFIRMED"' EXIT

k6() { # script, then -e settings
  local script=$1; shift
  $DC run --rm -T -e "NAME=$NAME" "$@" k6 run --quiet --log-format raw \
    --console-output "/$([[ $NAME == kill-* ]] && echo results/confirmed.log || echo dev/null)" "/load/$script"
}

wait_for_api() {
  for port in 8081 8082; do
    # 401 means the API is up and asking for a key.
    timeout 90 bash -c "until [[ \$(curl -s -o /dev/null -w '%{http_code}' localhost:$port/v1/integrity) == 401 ]]; do sleep 0.5; done" \
      || { echo "API on port $port did not start"; $DC logs --tail 30; exit 1; }
  done
}

$DC down -v --remove-orphans >/dev/null 2>&1
$DC up -d --build db api1 api2 prometheus grafana >/dev/null 2>&1 || { $DC up -d db api1 api2; exit 1; }
mkdir -p docs/results
wait_for_api

status=0
T=${SECONDS_PER_STEP:-}
case $NAME in
  races)   k6 races.js || status=1 ;;
  traffic) k6 traffic.js -e "SECONDS=${T:-60}" || status=1 ;;
  ramp)    k6 traffic.js -e RATES=250,500,750,1000,1500 -e "SECONDS=${T:-10}" -e ALLOW_RETRIES=1 || status=1 ;;
  kill-*)
    victim=$([[ $NAME == kill-db ]] && echo db || echo api2)
    k6 traffic.js -e "SECONDS=${T:-40}" -e ALLOW_RETRIES=1 -e LOG_CONFIRMED=1 &
    load=$!
    # Wait for real payments, not for the setup.
    timeout 180 bash -c "until [[ -s $CONFIRMED ]]; do sleep 0.5; done"
    sleep 10
    $DC kill "$victim" >/dev/null 2>&1
    echo "Killed $victim after $(wc -l < "$CONFIRMED") confirmed payments"
    sleep 2
    curl -s -m 20 -o /dev/null -w 'Request to api1 during the outage: HTTP %{http_code} in %{time_total}s\n' \
      localhost:8081/v1/integrity -H "Authorization: Bearer $KEY" || true
    sleep 5
    $DC start "$victim" >/dev/null 2>&1
    echo "Restarted $victim"
    wait $load || status=1
    wait_for_api ;;
  *) echo "Unknown scenario: $NAME"; exit 2 ;;
esac

echo "--- Ledger rules ---"
report=$(curl -sf localhost:8081/v1/integrity -H "Authorization: Bearer $KEY")
echo "Integrity: ${report:0:500}"
[[ $report == '{"ok":true'* ]] || status=1

# One row of numbers that must all be zero.
broken=$({
  echo 'CREATE TEMP TABLE confirmed (id uuid); COPY confirmed FROM stdin;'
  [[ $NAME == kill-* ]] && cat "$CONFIRMED"
  echo '\.'
  echo "CREATE TEMP TABLE saved AS SELECT (response::json ->> 'transactionId')::uuid AS id FROM idempotency_keys;
    SELECT (SELECT count(*) FROM confirmed WHERE id NOT IN (SELECT id FROM transactions)),
           (SELECT count(*) - count(DISTINCT id) FROM confirmed),
           (SELECT count(*) FROM transactions t WHERE NOT EXISTS (SELECT FROM saved s WHERE s.id = t.id)),
           (SELECT count(id) - count(DISTINCT id) FROM saved);"
} | $DC exec -T db psql -U ledger_owner -d ledger -qAt -v ON_ERROR_STOP=1 -F ' ')
read -r lost twice nokey shared <<< "$broken"
[[ $NAME == kill-* ]] && echo "Confirmed payments: $(wc -l < "$CONFIRMED"), lost: $lost, confirmed twice: $twice"
echo "Transactions without an idempotency key: $nokey, shared by two keys: $shared"
[[ $broken == "0 0 0 0" ]] || status=1

[[ $status == 0 ]] && echo "PASSED: $NAME" || echo "FAILED: $NAME"
echo "Dashboard: http://localhost:3000 (stop everything: docker compose -p event-store-load --profile monitoring down -v)"
exit $status
