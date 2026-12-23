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

# Collect only aggregate diagnostics on the disposable Compose services.
# No persistence settings or timing gates are changed.
snapshot() {
  {
    date -u
    compose exec -T redis redis-cli CONFIG GET appendfsync
    compose exec -T redis redis-cli INFO persistence
    compose exec -T redis redis-cli LATENCY LATEST
    compose exec -T redis redis-cli LATENCY HISTORY aof-fsync-always
    compose exec -T db psql -U relay -d relay -c \
      "SELECT numbackends,xact_commit,blks_read,blks_hit,temp_bytes FROM pg_stat_database WHERE datname='relay';"
    cat /proc/pressure/{cpu,io,memory} 2>/dev/null || true
    local ids
    ids=$(compose ps -q)
    if [[ -n "$ids" ]]; then docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}} {{.BlockIO}}' $ids; fi
  } >"results/$1.txt" 2>&1 || true
}
compose exec -T redis redis-cli CONFIG SET latency-monitor-threshold 1 || true