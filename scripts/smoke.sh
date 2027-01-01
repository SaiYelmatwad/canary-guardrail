#!/usr/bin/env bash
# End-to-end check without Docker or Maven Central (the Spring layer is NOT covered).
#   DB_URL=jdbc:postgresql://127.0.0.1:5432/guard_smoke DB_USER=postgres PGJDBC=/path/postgresql.jar ./scripts/smoke.sh
# The database must be disposable: its order tables are dropped. Needs JDK 21, python3, psql.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${DB_URL:?}" "${DB_USER:?}" "${PGJDBC:?path to the PostgreSQL JDBC jar}"
export DB_URL DB_USER PGPASSWORD="${DB_PASSWORD:-guard}"
OUT=build/smoke; rm -rf "$OUT"; mkdir -p "$OUT/classes" reports
javac -cp "$PGJDBC" -d "$OUT/classes" core/src/main/java/guard/core/*.java app/src/main/java/guard/app/OrderService.java tests/SmokeServer.java
cp app/src/main/resources/schema.sql "$OUT/classes/"
CP="$OUT/classes:$PGJDBC"
SERVER=; EVAL=
trap 'kill $SERVER $EVAL 2>/dev/null || true' EXIT
FAILURES=0
for FAULT in ${@:-DOUBLE_DISCOUNT PAYMENT_MISMATCH DUPLICATE_ORDER PARTIAL_FAILURE NONE}; do
  case $FAULT in
    DOUBLE_DISCOUNT) WANT=INV_TOTAL_MISMATCH;; PAYMENT_MISMATCH) WANT=INV_PAYMENT_MISMATCH;;
    DUPLICATE_ORDER) WANT=INV_DUPLICATE_ORDER;; PARTIAL_FAILURE) WANT=INV_MISSING_PAYMENT;; NONE) WANT=OK;;
    *) echo "unknown fault $FAULT"; exit 2;;
  esac
  psql -q "${DB_URL#jdbc:}" -U "$DB_USER" -c 'SET client_min_messages=warning; DROP TABLE IF EXISTS payments, order_lines, orders'
  rm -f reports/*.json reports/*.jsonl
  java -cp "$CP" SmokeServer "$FAULT" >"$OUT/server.log" 2>&1 & SERVER=$!
  for i in $(seq 30); do (exec 3<>/dev/tcp/127.0.0.1/8082) 2>/dev/null && break; sleep 1; done
  kill -0 $SERVER || { cat "$OUT/server.log"; exit 1; }
  timeout 150 java -cp "$CP" guard.core.LocalEvaluator >"$OUT/eval.log" 2>&1 & EVAL=$!
  python3 scripts/loadgen.py --local >"$OUT/load.log"
  wait $EVAL || true
  if grep -q "\"reason\":\"$WANT\"" reports/verdict.json && grep -q 'errors=0 ' "$OUT/load.log"; then
    echo "PASS $FAULT -> $WANT"
  else
    echo "FAIL $FAULT (wanted $WANT)"; tail -3 "$OUT/eval.log"; cat "$OUT/load.log"; FAILURES=1
  fi
  kill $SERVER; wait $SERVER 2>/dev/null || true
done
exit $FAILURES
