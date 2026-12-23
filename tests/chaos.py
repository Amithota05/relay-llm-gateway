"""Use only with local disposable test services."""

import concurrent.futures as futures
import threading, json, pathlib
from common import (
    API,
    MODEL,
    PRIMARY,
    R,
    TOXI,
    chat,
    http,
    mapping,
    mock,
    setup,
    sql,
    tenant,
    time,
    wait_for,
)
from fixtures import event

setup()
key = tenant("chaos")
report = {}


def failover():
    start = time.perf_counter()
    r = chat("fallback check", key, cc="no-cache")
    elapsed = (time.perf_counter() - start) * 1e3
    assert r.status_code == 200 and r.headers["X-Gateway-Provider"] == "fallback", (
        r.text,
        r.headers,
    )
    return round(elapsed, 2)


mock(mapping(status=503))
failover()  # warm the separate fallback connection
mock(mapping(status=429))
report["429_ms"] = failover()
assert report["429_ms"] < 500, report
print("429 and 503 passed", report, flush=True)
mock(mapping(delay=180))
small = tenant("small", 5_000_000)
barrier = threading.Barrier(20)


def attempt(i):
    barrier.wait(timeout=5)
    return chat("budget: " + str(i), small, cc="no-cache", max_tokens=80)


with futures.ThreadPoolExecutor(20) as pool:
    responses = list(pool.map(attempt, range(20)))
accepted = sum(r.ok for r in responses)
assert 0 < accepted < 20
assert all(
    r.ok or (r.status_code == 429 and r.json()["error"]["code"] == "budget_exceeded")
    for r in responses
)
wait_for(
    lambda: sql("select count(*) from ledger where tenant_id='small'")[0][0] == accepted
)
wait_for(lambda: R.hlen("budget:{small}:holds") == 0)
total = sql("select sum(cost_nano) from ledger where tenant_id='small'")[0][0]
assert 0 < total <= 5_000_000 and total == int(R.get("budget:{small}:total"))
report.update(billed_nano=int(total), accepted=accepted, rejected=20 - accepted)
print("concurrent spend passed", report, flush=True)
# Deliver ten complete events, then a long unfinished comment. Trigger a peer reset
# only after the client has observed the ten separate deltas.
toxic = TOXI + "/proxies/primary/toxics"
rule = mapping(
    True,
    body=event("x") * 10
    + ":"
    + " " * 150000
    + "\n\n"
    + event(finish="stop")
    + "data: [DONE]\n\n",
)
rule["response"]["chunkedDribbleDelay"] = {"numberOfChunks": 12, "totalDuration": 2400}
mock(rule)
with http.post(
    API,
    json=dict(
        model=MODEL,
        temperature=0,
        stream=True,
        messages=[
            {"role": "user", "content": "Show usage statistics for my organization"}
        ],
    ),
    headers={"Authorization": "Bearer " + key},
    stream=True,
    timeout=10,
) as r:
    assert r.status_code == 200, r.text
    digest = r.headers["X-Eval-Key"]
    count = 0
    failed = False
    try:
        for line in r.iter_lines(chunk_size=1):
            if not line.startswith(b"data: "):
                continue
            data = json.loads(line[6:])
            if "error" in data:
                failed = data["error"]["code"] == "incomplete_stream"
                break
            count += 1
            if count == 10:
                http.post(
                    toxic,
                    json={
                        "name": "cut",
                        "type": "reset_peer",
                        "stream": "downstream",
                        "attributes": {"timeout": 0},
                    },
                ).raise_for_status()
    finally:
        http.delete(toxic + "/cut")
    assert count == 10 and failed, (count, failed)
    wait_for(
        lambda: (
            sql(
                "select status from ledger where request_id=%s",
                (r.headers["X-Request-Id"],),
            )
            == [(502,)]
        )
    )
    assert R.exists("l1:" + digest, "vec:" + digest) == 0
report["reset_after_chunks"] = count
print("reset passed", flush=True)

mock()
for _ in range(10):
    assert (
        chat("healthy", key, cc="no-cache").headers["X-Gateway-Provider"] == "primary"
    )
http.delete(PRIMARY + "/__admin/requests").raise_for_status()
mock(mapping(delay=3000))
times = [failover() for _ in range(10)]
assert all(900 <= ms < 2200 for ms in times), times
report["timeouts_ms"] = times
report["open_ms"] = failover()
assert report["open_ms"] < 100, report
requests_seen = http.get(PRIMARY + "/__admin/requests").json()["meta"]["total"]
assert requests_seen == 10, requests_seen
mock()
print("breaker passed", report)
pathlib.Path("results").mkdir(exist_ok=True)
pathlib.Path("results/chaos.json").write_text(json.dumps(report, indent=2))
