#!/usr/bin/env bash
# One command local run: ./scripts/local.sh DOUBLE_DISCOUNT
set -euo pipefail
cd "$(dirname "$0")/.."
export FAULT="${1:-DOUBLE_DISCOUNT}" UID_GID="$(id -u):$(id -g)"
docker compose down -v --remove-orphans
rm -rf reports && mkdir -p reports
docker compose up -d --build
for port in 8081 8082; do
  for i in $(seq 60); do curl -fs "http://127.0.0.1:$port/health" >/dev/null && break; sleep 2; done
  curl -fs "http://127.0.0.1:$port/health" >/dev/null || { echo "port $port not healthy"; docker compose logs stable canary; exit 1; }
done
python3 scripts/loadgen.py --local
for _ in $(seq 90); do [ -f reports/verdict.json ] && break; sleep 2; done
[ -f reports/verdict.json ] || { echo "no verdict"; docker compose logs evaluator; exit 1; }
python3 -c 'import json; r=json.load(open("reports/verdict.json")); print(r["verdict"], r["reason"], "violations:", len(r["violations"]))'
# final reconciliation after traffic has drained (reuses the evaluator once more)
docker compose run --rm -e VERDICT_FILE=/reports/final.json -e MIN_SAMPLE=1 -e MIN_COUPON=0 -e GRACE_SECONDS=0 evaluator
if grep -q '"verdict":"FAILED"' reports/verdict.json; then FAILED=reports/verdict.json; else FAILED=; fi
python3 scripts/bench.py reports/traffic.jsonl reports/final.json $FAILED --release local-canary
