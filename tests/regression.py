"""Additional correctness and isolation tests for the project's own disposable fixture."""

import json

from common import (
    API,
    MODEL,
    R,
    chat,
    http,
    mapping,
    mock,
    psycopg,
    setup,
    sql,
    tenant,
    time,
    wait_for,
)
from fixtures import COMPLETION, event

setup()
a, b = tenant("alice"), tenant("bob")
prompt = "How do I rotate my API key?"
assert chat(prompt, key="incorrect").status_code == 401
assert chat(prompt, key=a, temperature=2.1).status_code == 400
assert chat(prompt, key=a, n=2).status_code == 400
assert chat(prompt, key=a, model="unknown").status_code == 404
assert chat("x" * 262144, key=a).status_code == 413
for raw in [
    "{}",
    "{",
    "null",
    "[]",
    '{"model":"m","model":"m"}',
    '{"temperature":1e400}',
]:
    r = http.post(
        API,
        data=raw,
        headers={"Authorization": "Bearer " + a, "Content-Type": "application/json"},
    )
    assert r.status_code == 400, (raw, r.text)


def require_miss(*args, **kwargs):
    r = chat(*args, **kwargs)
    assert r.ok and r.headers["X-Gateway-Cache"] == "MISS", (kwargs, r.text, r.headers)
    return r.headers["X-Eval-Key"]


def quantity_regression():
    # Separate tenant so these vectors never affect the calibration dataset.
    key = tenant("quantity")
    five = "Explain Redis caching in exactly five simple bullet points."
    ten = five.replace("five", "ten")
    seven = five.replace("five", "7")
    paraphrase = "Can you explain Redis caching in exactly five simple bullet points?"
    cases = [
        (five, "MISS", 5),
        (five, "L1", 5),
        (paraphrase, "L2", 5),
        (ten, "MISS", 10),
        (ten, "L1", 10),
        (five, "L1", 5),
        (seven, "MISS", 7),
        (seven, "L1", 7),
    ]

    def answer(count):
        return "\n".join(f"- Redis item {i}" for i in range(1, count + 1))

    # One distinct fixture per count. Keep the previous fixture active on hits
    # so a stale answer or accidental upstream call fails the checks.
    try:
        for step, (question, tier, count) in enumerate(cases, start=1):
            if tier == "MISS":
                choice = dict(COMPLETION["choices"][0])
                choice["message"] = dict(role="assistant", content=answer(count))
                mock(mapping(body=json.dumps(dict(COMPLETION, choices=[choice]))))
            response = chat(question, key, temperature=0.1, max_tokens=1024)
            actual = response.headers.get("X-Gateway-Cache")
            provider = response.headers.get("X-Gateway-Provider")
            expected = "primary" if tier == "MISS" else "cache"
            details = (step, question, response.status_code, tier, actual, provider)
            assert response.status_code == 200, details
            assert (actual, provider) == (tier, expected), details
            content = response.json()["choices"][0]["message"]["content"]
            assert content == answer(count), (details, content)
            if tier == "MISS":
                digest = response.headers["X-Eval-Key"]
                wait_for(lambda d=digest: R.exists("l1:" + d, "vec:" + d) == 2)
    finally:
        mock()
    print("Quantity regression passed all 8 requests")


quantity_regression()
first = require_miss(prompt, a)
wait_for(lambda: R.exists("l1:" + first, "vec:" + first) == 2)
assert chat(prompt, a).headers["X-Gateway-Cache"] == "L1"
require_miss(prompt, b)
require_miss(prompt, a, system="Use YAML")
require_miss(prompt, a, user="different-user")
require_miss(prompt, a, response_format={"type": "json_object"})
require_miss(prompt, a, cc="no-cache")
require_miss(prompt, a, cc="no-store")
require_miss(prompt, a, temperature=0.31)
require_miss(prompt, a, tools=[{"type": "function", "function": {"name": "test"}}])
require_miss(
    prompt,
    a,
    messages=[
        {"role": "user", "content": "earlier"},
        {"role": "assistant", "content": "answer"},
        {"role": "user", "content": prompt},
    ],
)
strict = require_miss(prompt, a, model=MODEL + "-strict")
wait_for(lambda: R.exists("vec:" + strict))
r = chat("How can I rotate my API key?", a, model=MODEL + "-strict")
assert r.headers["X-Gateway-Cache"] == "L2", r.headers
assert 0 < R.ttl("vec:" + strict) <= 60
sql("update virtual_keys set enabled=false where tenant_id='bob'")
assert chat(prompt, b).status_code == 401
small = tenant("tiny", 1000)
assert chat(prompt, small).json()["error"]["code"] == "budget_exceeded"
rpm = tenant("rpm", rpm=1)
assert (
    chat(prompt, rpm).ok and chat(prompt, rpm).json()["error"]["code"] == "rpm_exceeded"
)
wait_for(lambda: R.hlen("budget:{rpm}:holds") == 0)
member = R.zrange("budget:{rpm}:time", 0, 0)[0]
R.zadd("budget:{rpm}:time", {member: 1})
assert chat(prompt, rpm).ok
tpm = tenant("tpm", tpm=50)
assert chat(prompt, tpm).json()["error"]["code"] == "tpm_exceeded"
state = tenant("state")
assert chat(prompt, state).ok
wait_for(lambda: R.hlen("budget:{state}:holds") == 0)
R.delete("budget:{state}:total")
assert chat(prompt, state).status_code == 503
try:
    sql("update ledger set status=201 where tenant_id='alice'")
    raise AssertionError("ledger mutated")
except psycopg.errors.RaiseException:
    pass
# A stop without DONE, length and truncated streams must not be reused.
for i, (suffix, failed) in enumerate(
    [
        (event(finish="stop"), True),
        ("data: [DONE]\n\n", True),
        (event(finish="length") + "data: [DONE]\n\n", False),
        ("data: {\n\n", True),
    ]
):
    mock(mapping(True, body=event("partial") + suffix))
    r = chat("What is the limit for invoice " + str(i) + "?", a, stream=True)
    assert r.ok and ('"incomplete_stream"' in r.text) == failed, r.text
    digest = r.headers["X-Eval-Key"]
    wait_for(
        lambda: sql(
            "select 1 from ledger where request_id=%s", (r.headers["X-Request-Id"],)
        )
    )
    time.sleep(0.05)
    assert not R.exists("l1:" + digest, "vec:" + digest)
mock(mapping(body='{"choices":[]}'))
r = chat("Malformed response", a, cc="no-cache")
assert r.ok and r.headers["X-Gateway-Provider"] == "fallback"
mock(mapping(body='{"error":{"message":"private provider detail"}}', status=400))
r = chat("Bad client request", a, cc="no-cache")
assert r.status_code == 400 and "private provider detail" not in r.text
mock()
print(
    "Validation, tenant/schema isolation, strict ONNX, key revocation, limits, fail-closed state, ledger, truncation passed"
)
