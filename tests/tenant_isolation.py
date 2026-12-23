"""Run only inside Relay's disposable Compose test suite, before cost.py."""

import json
import os
from uuid import uuid4

from common import MODEL, R, chat, mapping, mock, setup, sql, tenant, wait_for
from fixtures import COMPLETION

PROMPT = "How do I rotate my API key?"
PARA = "How can I rotate my API key?"


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def fixture(text):
    choice = dict(COMPLETION["choices"][0], message=dict(role="assistant", content=text))
    return mapping(body=json.dumps(dict(COMPLETION, choices=[choice])))


def schema(field):
    return {
        "type": "json_schema",
        "json_schema": {
            "name": "answer",
            "strict": True,
            "schema": {
                "type": "object",
                "properties": {field: {"type": "string"}},
                "required": [field],
                "additionalProperties": False,
            },
        },
    }


def run():
    suffix = uuid4().hex[:12]
    a, b = "iso_a_" + suffix, "iso_b_" + suffix
    keys = {name: tenant(name) for name in (a, b)}
    expected = {}

    def request(name, tier, answer, question=PROMPT, **params):
        if tier == "MISS":
            mock(fixture(answer))
        r = chat(question, keys[name], **params)
        label = f"{name} expected {tier}"
        check(r.status_code == 200, f"{label}: HTTP {r.status_code}")
        check(r.headers.get("X-Gateway-Cache") == tier, f"{label}: cache tier mismatch")
        provider = "primary" if tier == "MISS" else "cache"
        check(r.headers.get("X-Gateway-Provider") == provider, f"{label}: provider mismatch")
        check(r.json()["choices"][0]["message"]["content"] == answer, f"{label}: wrong payload")
        rid = r.headers["X-Request-Id"]
        check(rid not in expected, "Duplicate request ID")
        amounts = (50000, 0) if tier == "MISS" else (0, 50000)
        expected[rid] = (name, tier, provider, *amounts)
        if tier == "MISS":
            key = r.headers["X-Eval-Key"]
            wait_for(lambda: R.exists("l1:" + key, "vec:" + key) == 2)

    def rejected(name, status, code):
        r = chat(PROMPT, keys[name])
        check(r.status_code == status, f"Expected {status}, received {r.status_code}")
        check(r.json()["error"]["code"] == code, f"Expected {code}")

    request(a, "MISS", "alpha")
    request(a, "L1", "alpha")
    request(a, "L2", "alpha", PARA)
    request(b, "MISS", "beta")
    request(b, "L1", "beta")
    request(a, "L1", "alpha")
    request(b, "L2", "beta", PARA)
    # B has no vector in this scope when the paraphrase arrives.
    scope = "Use a concise technical style."
    request(a, "MISS", "alpha scoped", system=scope)
    request(a, "L2", "alpha scoped", PARA, system=scope)
    request(b, "MISS", "beta scoped", PARA, system=scope)
    request(a, "MISS", "strict route", model=MODEL + "-strict")
    for field in ("summary", "detail"):
        request(a, "MISS", json.dumps({field: "ok"}), response_format=schema(field))
    print("PASS tenant, L1, L2, system, model and schema separation")

    sql("update tenants set cap_nano=0 where id=%s", (a,))
    rejected(a, 429, "budget_exceeded")
    request(b, "MISS", "beta independent", system="Use plain language.")
    sql("update tenants set cap_nano=100000000000 where id=%s", (a,))
    sql("update virtual_keys set expires_at=now() where tenant_id=%s", (a,))
    rejected(a, 401, "invalid_api_key")
    sql("update virtual_keys set expires_at=null, enabled=false where tenant_id=%s", (a,))
    rejected(a, 401, "invalid_api_key")
    check(sql("select revoked_at is not null from virtual_keys where tenant_id=%s", (a,))
          == [(True,)], "Missing revocation timestamp")
    request(b, "L1", "beta")
    print("PASS budget, expiry, revocation and continued access for B")

    def ledger():
        return dict((str(row[0]), tuple(row[1:])) for row in sql(
            "select request_id,tenant_id,cache_tier,provider,cost_nano,saved_nano "
            "from ledger where tenant_id in (%s,%s)", (a, b)))

    wait_for(lambda: len(ledger()) >= len(expected))
    check(ledger() == expected, "Ledger ownership, tier, provider or cost mismatch")
    for name in (a, b):
        total = sum(row[3] for row in expected.values() if row[0] == name)
        prefix = "budget:{" + name + "}:"
        wait_for(lambda p=prefix: R.hlen(p + "holds") == 0)
        check(R.get(prefix + "total") == str(total).encode(), "Redis spend mismatch")
    print(f"PASS {len(expected)} ledger entries, Redis totals and zero outstanding holds")


if __name__ == "__main__":
    if os.getenv("PG_DSN") or os.getenv("REDIS_PORT") or os.getenv("TOXI_UPSTREAM"):
        raise SystemExit("Use disposable Compose test defaults without endpoint overrides")
    setup()
    try:
        run()
    finally:
        mock()
