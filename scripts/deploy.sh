#!/usr/bin/env bash
# ./scripts/deploy.sh <releaseId> [FAULT]     first time: ./scripts/deploy.sh baseline
set -euo pipefail
cd "$(dirname "$0")/.."
REL="${1:?releaseId}"; FAULT="${2:-NONE}"
[ "$REL" != baseline ] || [ "$FAULT" = NONE ] || { echo "baseline skips the hook, so it cannot carry a fault"; exit 1; }
: "${ALLOWED_CIDR:?export ALLOWED_CIDR=<your-public-ip>/32}"
BUCKET=$(aws cloudformation describe-stacks --stack-name CanaryGuardrail \
  --query "Stacks[0].Outputs[?OutputKey=='Bucket'].OutputValue" --output text 2>/dev/null || true)
if [ -n "$BUCKET" ] && [ "$REL" != baseline ]; then
  N=$(aws s3api list-objects-v2 --bucket "$BUCKET" --prefix "reports/$REL/FAILED-" --no-paginate --max-keys 1 --query 'KeyCount' --output text)
  [ "$N" = 0 ] || { echo "release $REL already failed; use a new releaseId"; exit 1; }
fi
docker build --target jar --output build .
cd infra && npm install && npx cdk deploy --require-approval broadening \
  -c releaseId="$REL" -c fault="$FAULT" -c allowedCidr="$ALLOWED_CIDR"
