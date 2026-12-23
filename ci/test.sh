#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
command -v k6 >/dev/null
python -c "import redis, psycopg, openai, requests"
export COMPOSE_PROJECT_NAME=relaytest$$
unset BOOTSTRAP_KEY DB_PASSWORD PUBLIC_MODEL PRIMARY_KEY FALLBACK_KEY PRIMARY_MODEL FALLBACK_MODEL INPUT_NANO OUTPUT_NANO OTLP_TRACES_URL BALANCED_THRESHOLD PG_DSN REDIS_PORT
compose() { docker compose --env-file .env.example -f compose.yaml -f compose.test.yaml "$@"; }
cleanup() {
  if [ "$?" -ne 0 ]; then compose logs --tail 100 gateway embedding redis || true; fi
  compose down -v --remove-orphans
}
trap cleanup EXIT
mkdir -p results
compose up --build --wait --wait-timeout 120
python tests/calibrate.py
python tests/contract.py
python tests/regression.py
python tests/cost.py
python tests/benchmark.py
# The circuit stays open for 30 seconds, so run chaos last.
python tests/chaos.py
python ci/report.py
