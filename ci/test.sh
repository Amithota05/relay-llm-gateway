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
python tests/hardening.py --ci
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
snapshot before
bench=0
echo "::group::k6 latency and routing"
python -u tests/benchmark.py 2>&1 | tee results/benchmark.log || bench=$?
echo "::endgroup::"
snapshot after
if (( bench != 0 )); then
  echo "::error::Benchmark failed (exit $bench). See load.json and benchmark.log."
fi

# Keep chaos last. Its final test leaves the primary circuit open.
chaos=0
echo "::group::Chaos and recovery"
python -u tests/chaos.py 2>&1 | tee results/chaos.log || chaos=$?
echo "::endgroup::"
if (( chaos != 0 )); then
  echo "::error::Chaos tests failed (exit $chaos). See chaos.log."
fi
printf 'Benchmark exit: %s. Chaos exit: %s. Zero means passed.\n' "$bench" "$chaos" \
  >> "${GITHUB_STEP_SUMMARY:-/dev/stdout}"
if (( bench != 0 || chaos != 0 )); then exit 1; fi
python ci/report.py
