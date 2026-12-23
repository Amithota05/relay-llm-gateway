#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
command -v k6 >/dev/null
python -c "import redis, psycopg, openai, requests"
export COMPOSE_PROJECT_NAME=relaytest$$
unset BOOTSTRAP_KEY DB_PASSWORD PUBLIC_MODEL PRIMARY_KEY FALLBACK_KEY PRIMARY_MODEL FALLBACK_MODEL INPUT_NANO OUTPUT_NANO OTLP_TRACES_URL BALANCED_THRESHOLD PG_DSN REDIS_PORT
# Only the disposable PR project uses a RAM-backed Redis data directory.
# Manual and local runs continue to exercise the original disk-backed volume.
files=(-f compose.yaml -f compose.test.yaml)
overlay=""
export RELAY_TEST_STORAGE="Redis on disk"
compose() { docker compose --env-file .env.example "${files[@]}" "$@"; }
cleanup() {
  local status=$?
  if (( status != 0 )); then compose ps --all || true; fi
  compose down -v --remove-orphans || status=1
  if [[ -n "$overlay" ]]; then rm -f "$overlay"; fi
  exit "$status"
}
if [[ "${GITHUB_ACTIONS:-}" == true && "${GITHUB_EVENT_NAME:-}" == pull_request ]]; then
  overlay=$(mktemp "${RUNNER_TEMP:-/tmp}/relay-redis-XXXXXX")
  cat > "$overlay" <<'YAML'
services:
  redis:
    volumes: !override
      - type: tmpfs
        target: /data
        tmpfs:
          size: 268435456
YAML
  files+=(-f "$overlay")
  export RELAY_TEST_STORAGE="Redis on tmpfs (no disk durability)"
fi
trap cleanup EXIT
echo "Test storage: $RELAY_TEST_STORAGE; PostgreSQL on disk" >> "${GITHUB_STEP_SUMMARY:-/dev/stdout}"
mkdir -p results
compose up --build --wait --wait-timeout 120
if [[ -n "$overlay" ]]; then
  compose exec -T redis cat /proc/mounts | grep -E ' /data tmpfs ' >/dev/null
fi
python tests/calibrate.py
python tests/contract.py
python tests/regression.py
python tests/hardening.py --ci
python tests/cost.py
# Send synthetic markers to the mock stack. Never print the captured logs.
export RELAY_LOG_PROBE="relaytest$(python -c 'import secrets; print(secrets.token_hex(12))')"
PYTHONPATH=tests python - <<'PY'
import os
from common import chat
marker = os.environ["RELAY_LOG_PROBE"]
if chat("Privacy check " + marker, cc="no-cache").status_code != 200:
    raise SystemExit("Privacy check request failed")
if chat("Privacy check", key="sk-test-" + marker).status_code != 401:
    raise SystemExit("Privacy check expected HTTP 401")
PY


# Collect only aggregate diagnostics on the disposable Compose services.
# No persistence settings or timing gates are changed.
snapshot() {
  {
    date -u
    echo "$RELAY_TEST_STORAGE"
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
compose logs --no-color gateway embedding 2>&1 | python -c '
import os, sys
needle = os.environ["RELAY_LOG_PROBE"].encode()
total = 0
found = False
for line in sys.stdin.buffer:
    total += len(line)
    found |= needle in line
if not total or found:
    raise SystemExit("Log privacy check failed or logs unavailable")
print("PASS synthetic prompt and authorization markers absent from application logs")
'
unset RELAY_LOG_PROBE
if (( bench != 0 || chaos != 0 )); then exit 1; fi
python ci/report.py
