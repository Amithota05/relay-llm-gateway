"""Relay phases 3.2-3.6. Use only the isolated mock stack from compose.test.yaml."""
import json
import os
from pathlib import Path
from uuid import uuid4

from common import (API, DB, FALLBACK, MODEL, PRIMARY, R, chat, http, mapping,
                    mock, psycopg, setup, sql, tenant, wait_for)
from fixtures import event
import tenant_isolation

ROOT = Path(__file__).resolve().parents[1]
RUN = uuid4().hex[:12]
Q = "How do I rotate my API key?"


def check(value, detail):
    if not value:
        raise AssertionError(detail)


def ok(r, tier="MISS"):
    check(r.status_code == 200, f"HTTP {r.status_code}, expected 200")
    check(r.headers.get("X-Gateway-Cache") == tier, f"Expected {tier}")
    expected = "primary" if tier == "MISS" else "cache"
    check(r.headers.get("X-Gateway-Provider") == expected, f"Expected {expected}")
    return r.headers["X-Request-Id"]


def denied(r, status, code):
    check(r.status_code == status, f"Expected {status}, got {r.status_code}")
    check(r.json()["error"]["code"] == code, f"Expected {code}")


def prefix(name):
    return "budget:{" + name + "}:"


def settled(name, expected):
    def rows():
        return sql("SELECT request_id::text,status,cost_nano,saved_nano FROM ledger "
                   "WHERE tenant_id=%s", (name,))
    wait_for(lambda: len(rows()) >= len(expected))
    wait_for(lambda: R.hlen(prefix(name) + "holds") == 0)
    result = {rid: (status, cost, saved) for rid, status, cost, saved in rows()}
    check({rid: v[0] for rid, v in result.items()} == expected, "Unexpected ledger IDs/status")
    total = sum(v[1] for v in result.values())
    check(R.get(prefix(name) + "total") == str(total).encode(), "Spend mismatch")
    return result


def budget():
    name = "recon_" + RUN
    key = tenant(name)
    # Let authentication and reads proceed while the test transaction delays INSERT.
    # The context exits and releases the lock even on a failed assertion.
    with psycopg.connect(DB) as c:
        c.execute("SET LOCAL lock_timeout='2s'")
        c.execute("SET LOCAL idle_in_transaction_session_timeout='20s'")
        c.execute("LOCK TABLE ledger IN SHARE MODE")
        r = chat(Q, key, cc="no-cache")
        rid = ok(r)
        check(R.hexists(prefix(name) + "holds", rid), "Reservation missing before commit")
        check(not c.execute("SELECT 1 FROM ledger WHERE request_id=%s", (rid,)).fetchall(),
              "Ledger insert was expected to wait")
    first = settled(name, {rid: 200})
    check(first[rid] == (200, 50000, 0), "Unexpected mock billing")
    keys = [prefix(name) + k for k in ("total", "time", "tokens", "sum", "holds")]
    script = (ROOT / "src/main/resources/settle.lua").read_text(encoding="utf-8")
    snapshot = [R.dump(k) for k in keys]
    check(R.eval(script, 5, *keys, rid, 50000, 40) == 0, "Duplicate settlement accepted")
    check(snapshot == [R.dump(k) for k in keys], "Replay changed accounting")
    # Recreate only this synthetic tenant's missing total, with no concurrent writers.
    # Never reconstruct real balances this way.
    before = R.get(keys[0])
    check(before == b"50000", "Unexpected fixture total")
    R.delete(keys[0])
    try:
        denied(chat(Q, key, cc="no-cache"), 503, "state_missing")
        check(not R.exists(keys[0]), "Missing budget silently reset")
    finally:
        check(R.set(keys[0], before, nx=True), "Synthetic total already changed")
    again = ok(chat(Q, key, cc="no-cache"))
    settled(name, {rid: 200, again: 200})
    print("PASS 3.4 delayed ledger, holds, replay, fail-closed balance and recovery", flush=True)


def invalid_cases():
    msg = {"role": "user", "content": "hello"}
    base = dict(model=MODEL, messages=[msg])
    for change in [
        {"temperature": -0.1}, {"temperature": 2.1}, {"temperature": "0"},
        {"max_tokens": 0}, {"max_tokens": 16385}, {"max_tokens": 1.5},
        {"max_tokens": 1, "max_completion_tokens": 1}, {"n": 2},
        {"messages": []}, {"messages": [msg] * 129}, {"messages": [dict(msg, role="other")]},
        {"messages": [dict(msg, content="  ")]}, {"stream": "false"},
        {"stream_options": {"include_usage": True}}, {"tools": {}},
        {"response_format": "json"}, {"unknown_field": 1},
    ]:
        yield json.dumps({**base, **change}).encode(), 400
    for raw in [b"{", b"null", b'{"model":"m","model":"m"}', b"{} {}"]:
        yield raw, 400
    yield json.dumps(dict(base, model="unknown")).encode(), 404
    yield b" " * 262144 + b"{", 413


def calls():
    result = []
    for host in [PRIMARY, FALLBACK]:
        response = http.post(host + "/__admin/requests/count", json={"method": "POST", "urlPath": "/v1/chat/completions"}, timeout=5)
        response.raise_for_status()
        result.append(response.json()["count"])
    return result


def limits():
    name = "limits_" + RUN
    key = tenant(name)
    headers = {"Authorization": "Bearer " + key, "Content-Type": "application/json"}
    before = calls()
    count = 0
    for count, (body, expected) in enumerate(invalid_cases(), 1):
        r = http.post(API, headers=headers, data=body, timeout=10)
        check(r.status_code == expected, f"Case {count}: expected {expected}, got {r.status_code}")
        check("code" in r.json()["error"], f"Case {count}: missing error code")
    check(calls() == before, "Invalid request reached a provider")
    check(not R.exists(prefix(name) + "total"), "Invalid input reserved budget")
    valid = json.dumps(dict(model=MODEL, messages=[dict(role="user", content=Q)],
                            max_tokens=16384, temperature=2)).encode()
    boundary = http.post(API, headers=headers, data=valid.ljust(262144), timeout=10)
    rid = ok(boundary)
    other = ok(chat(Q, key, temperature=0, max_tokens=1, cc="no-store"))
    settled(name, {rid: 200, other: 200})
    print(f"PASS 3.5 {count} rejected inputs, zero provider calls for them, two valid boundaries",
          flush=True)


def frames(r):
    check(r.headers["Content-Type"].startswith("text/event-stream"), "Expected SSE")
    return [line[5:].strip() for line in r.text.splitlines() if line.startswith("data:")]


def valid_stream(r):
    items = frames(r)
    check(items and items[-1] == "[DONE]" and items.count("[DONE]") == 1, "Bad DONE")
    chunks = [json.loads(line) for line in items[:-1]]
    choices = [c for x in chunks for c in x["choices"]]
    check("".join(c["delta"].get("content", "") for c in choices) == "Hello from the local mock.",
          "Stream content mismatch")
    check([c["finish_reason"] for c in choices if c.get("finish_reason")] == ["stop"], "Bad stop")
    check(chunks[-1]["usage"]["total_tokens"] == 40, "Usage missing")


def streams():
    name = "stream_" + RUN
    key = tenant(name)
    kwargs = dict(stream=True, stream_options={"include_usage": True})
    first = chat(Q, key, **kwargs)
    records = {ok(first): 200}
    valid_stream(first)
    digest = first.headers["X-Eval-Key"]
    wait_for(lambda: R.exists("l1:" + digest, "vec:" + digest) == 2)
    cached = chat(Q, key, **kwargs)
    records[ok(cached, "L1")] = 200
    valid_stream(cached)
    done = "data: [DONE]\n\n"
    rejected = []
    for i, (suffix, status) in enumerate([
        (event(finish="stop"), 502), (done, 502), ("data: {\n\n", 502),
        (event(finish="stop") + event("extra") + done, 502),
        (event(finish="length") + done, 200),
        (event(finish="content_filter") + done, 200),
    ]):
        mock(mapping(True, body=event("partial") + suffix))
        # Independent scopes prevent previous cache entries masking the fault.
        r = chat(Q, key, stream=True, system=f"Stream fixture {i}")
        records[ok(r)] = status
        items = frames(r)
        check(items and "partial" in items[0], f"Missing initial delta {i}")
        if status == 502:
            check("[DONE]" not in items and json.loads(items[-1])["error"]["code"]
                  == "incomplete_stream", f"Bad stream error {i}")
        else:
            check(items[-1] == "[DONE]", f"Missing terminal marker {i}")
        rejected.append(r.headers["X-Eval-Key"])
    settled(name, records)
    for digest in rejected:
        check(not R.exists("l1:" + digest, "vec:" + digest), "Unsafe stream was cached")
    disconnect(name, key, records)
    print("PASS 3.6 complete and cached SSE, four broken streams, two non-stop endings", flush=True)


def main():
    if not __debug__ or any(os.getenv(k) for k in ("PG_DSN", "REDIS_PORT", "TOXI_UPSTREAM")):
        raise SystemExit("Use normal Python with isolated test defaults")
    for host in (PRIMARY, FALLBACK):
        http.get(host + "/__admin/mappings", timeout=5).raise_for_status()
    setup()
    try:
        probe = chat("fixture check", cc="no-cache")
        ok(probe)
        check("X-Eval-Key" in probe.headers and
              probe.json()["choices"][0]["message"]["content"] == "Hello from the local mock.",
              "Expected the test gateway and WireMock")
        with psycopg.connect(DB, autocommit=True) as c:
            c.execute((ROOT / "tests/key-lifecycle.sql").read_text(encoding="utf-8-sig"))
        print("PASS 3.2 key lifecycle rollback", flush=True)
        tenant_isolation.run()
        print("PASS 3.3 tenant isolation", flush=True)
        mock()
        budget()
        limits()
        streams()
        print("PASS combined hardening suite", flush=True)
    finally:
        mock()


def disconnect(name, key, records):
    # A valid but paced upstream gives the caller time to close after the first event.
    body = event("first") + event("x" * 4096) * 48 + event(finish="stop") + "data: [DONE]\n\n"
    rule = mapping(True, body=body)
    rule["response"]["chunkedDribbleDelay"] = {"numberOfChunks": 24, "totalDuration": 2400}
    mock(rule)
    with http.post(API, json=dict(model=MODEL, stream=True, temperature=0,
                   messages=[dict(role="user", content="Show the disconnect test report.")]),
                   headers={"Authorization": "Bearer " + key}, stream=True, timeout=10) as r:
        records[ok(r)] = 502
        digest = r.headers["X-Eval-Key"]
        line = next(r.iter_lines(chunk_size=1))
        check(b"first" in line, "Expected initial live SSE delta")
    settled(name, records)
    check(not R.exists("l1:" + digest, "vec:" + digest), "Disconnected client populated cache")
    print("PASS 3.6 live client disconnect recorded and settled", flush=True)


def local():
    import subprocess
    import sys

    for path in ("tests/key-lifecycle.sql", "tests/chaos.py", "compose.test.yaml", ".env.example"):
        check((ROOT / path).is_file(), "Missing " + path)
    env = os.environ.copy()
    for k in ("PG_DSN", "REDIS_PORT", "TOXI_UPSTREAM", "COMPOSE_PROFILES",
              "COMPOSE_FILE", "COMPOSE_ENV_FILES", "OTLP_TRACES_URL"):
        env.pop(k, None)
    env.update(BOOTSTRAP_KEY="sk-local-development-only", DB_PASSWORD="local-db-only",
               PRIMARY_KEY="", FALLBACK_KEY="", PUBLIC_MODEL=MODEL, PRIMARY_MODEL=MODEL,
               FALLBACK_MODEL=MODEL, INPUT_NANO="1000", OUTPUT_NANO="2000",
               BALANCED_THRESHOLD="0.96", OTLP_TRACES_URL="")
    project = "relay-check-" + RUN
    dc = ["docker", "compose", "-p", project, "--env-file", ".env.example",
          "-f", "compose.yaml", "-f", "compose.test.yaml"]

    def command(args, capture=False):
        return subprocess.run(args, cwd=ROOT, env=env, check=True,
                              stdout=subprocess.PIPE if capture else None, text=True).stdout

    command(dc + ["config", "--quiet"])
    raw = command(dc + ["config", "--format", "json"], True)
    service = json.loads(raw)["services"]["gateway"]["environment"]
    check(service["PRIMARY_URL"] == "http://toxiproxy:18666/v1/chat/completions" and
          service["FALLBACK_URL"] == "http://fallback-llm:8080/v1/chat/completions" and
          not service.get("PRIMARY_KEY") and not service.get("FALLBACK_KEY") and
          str(service.get("EVAL_MODE")).lower() == "true", "Expected mock-only Compose settings")
    running = command(["docker", "ps", "-q", "--filter", "label=com.docker.compose.project=relay-gemini",
                       "--filter", "label=com.docker.compose.service=gateway"], True).split()
    check(len(running) <= 1, "Multiple Gemini gateways running")
    print("Disposable project:", project, flush=True)
    try:
        if running:
            command(["docker", "stop", running[0]])
        command(dc + ["up", "-d", "--build", "--wait", "--wait-timeout", "180"])
        command([sys.executable, "-u", "tests/hardening.py", "--ci"])
        # The existing suite intentionally opens the primary circuit. Keep it last.
        command([sys.executable, "-u", "tests/chaos.py"])
    finally:
        try:
            command(dc + ["down", "-v"])
        finally:
            if running:
                command(["docker", "start", running[0]])
                wait_for(lambda: command(["docker", "inspect", "-f",
                         "{{.State.Health.Status}}", running[0]], True).strip() == "healthy", timeout=90)
                print("Gemini gateway healthy again", flush=True)
    print("PASS local hardening and chaos suites")


if __name__ == "__main__":
    import sys

    if sys.argv[1:] == ["--local"]:
        local()
    elif sys.argv[1:] == ["--ci"]:
        main()
    else:
        raise SystemExit("Use --local for a fresh disposable test stack or --ci inside ci/test.sh")
