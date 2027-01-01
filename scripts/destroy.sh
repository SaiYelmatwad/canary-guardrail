#!/usr/bin/env bash
# Deletes the whole demo stack, including the database and incident reports.
set -euo pipefail
cd "$(dirname "$0")/../infra"
mkdir -p ../build && touch ../build/evaluator.jar   # synth needs the file to exist
npm install && npx cdk destroy CanaryGuardrail -c allowedCidr="${ALLOWED_CIDR:-127.0.0.1/32}"
