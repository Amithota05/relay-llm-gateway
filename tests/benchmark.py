"""Warm the three routes, then reconcile k6 timings with the same ledger window."""
import json
import os
import pathlib
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor

from common import R, chat, mapping, mock, setup, sql, tenant, wait_for

folder = pathlib.Path("results")
folder.mkdir(exist_ok=True)
report = folder / "load.json"
report.unlink(missing_ok=True)
exact = "How do I rotate my API key?"
semantic = "How can I rotate my API key?"


def warm(i):
    tier = "L1" if i % 20 < 5 else "L2" if i % 20 < 12 else "MISS"
    prompt = {"L1": exact, "L2": semantic, "MISS": f"Warm invoice {i}"}[tier]
    # Each thread gets its own HTTP session.
    import requests
    from common import API, MODEL
    with requests.Session() as client:
        client.trust_env = False
        response = client.post(
            API, timeout=5,
            headers={"Authorization": "Bearer " + key, "Cache-Control": "only-lookup"},
            json={"model": MODEL, "messages": [{"role": "user", "content": prompt}],
                  "temperature": 0.7 if tier == "MISS" else 0},
        )
        assert response.status_code == 200, (i, response.status_code)
        assert response.headers["X-Gateway-Cache"] == tier, (i, tier)


def settled():
    return R.hlen("budget:{load}:holds") == 0


def summarize(v):
    metrics = [
        ("L1", "exact_ms", 10),
        ("L2", "semantic_ms", 50),
        ("MISS overhead", "overhead_ms", 15),
    ]
    lines = ["### Relay load test", "", "| p95 | k6 | Limit | Result |",
             "|---|---:|---:|---|"]
    for title, field, limit in metrics:
        ms = v.get(field)
        if ms is not None:
            result = "PASS" if ms < limit else "FAIL"
            lines.append(f"| {title} | {ms:.2f} ms | <{limit} ms | {result} |")
    lines.extend(["", f"Requests: {v['http_reqs']}. Unexpected: {v['unexpected_response']}. "
                  f"5xx: {v['server_errors']}. Dropped: {v['dropped_iterations']}.", ""])
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf8") as f:
            print("\n".join(lines), file=f)
    print("\n".join(lines))


setup()
key = tenant("load")
seed = chat(exact, key)
seed.raise_for_status()
digest = seed.headers["X-Eval-Key"]
wait_for(lambda: R.exists("l1:" + digest, "vec:" + digest) == 2)
mock(mapping(delay=400))
try:
    with ThreadPoolExecutor(max_workers=24) as pool:
        pending = []
        start = time.monotonic()
        for i in range(200):
            time.sleep(max(0, start + i / 50 - time.monotonic()))
            pending.append(pool.submit(warm, i))
        for task in pending:
            task.result()
    wait_for(settled)
    # Use the database clock on both sides of the boundary.
    boundary = sql("SELECT clock_timestamp()")[0][0]
    run = subprocess.run(["k6", "run", "--quiet", "tests/load.js"])
    if not report.exists():
        run.check_returncode()
        raise RuntimeError("Missing k6 summary")
    v = json.loads(report.read_text())
    summarize(v)
    wait_for(settled, timeout=15)
    stats = sql("""
        SELECT cache_tier, count(*), sum(cost_nano), sum(saved_nano),
               percentile_cont(0.50) WITHIN GROUP (ORDER BY latency_ms),
               percentile_cont(0.95) WITHIN GROUP (ORDER BY latency_ms),
               percentile_cont(0.99) WITHIN GROUP (ORDER BY latency_ms)
        FROM ledger WHERE tenant_id='load' AND created_at > %s
        GROUP BY cache_tier ORDER BY cache_tier
    """, (boundary,))
    v["billed_nano"] = int(sum(row[2] for row in stats))
    v["saved_nano"] = int(sum(row[3] for row in stats))
    v["counts"] = {row[0]: row[1] for row in stats}
    v["gateway_ms_including_mock_delay"] = {
        row[0]: dict(zip(("p50", "p95", "p99"), row[4:])) for row in stats
    }
    report.write_text(json.dumps(v, indent=2))
    print(v, flush=True)
    run.check_returncode()
    assert sum(v["counts"].values()) == v["http_reqs"], "Ledger count mismatch"
    assert v["http_reqs"] >= 3000 and len(stats) == 3 and v["saved_nano"] > 0
finally:
    mock()
