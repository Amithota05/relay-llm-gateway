import os, time, hashlib
import requests, psycopg, redis
from fixtures import MODEL, mapping

BASE = "http://127.0.0.1:8080/v1"
API = BASE + "/chat/completions"
KEY = "sk-local-development-only"
DB = os.getenv("PG_DSN", "postgresql://relay:local-db-only@127.0.0.1:55432/relay")
R = redis.Redis(host="127.0.0.1", port=56379, decode_responses=False)
TOXI = "http://127.0.0.1:8474"
PRIMARY = "http://127.0.0.1:18081"
FALLBACK = "http://127.0.0.1:18082"
http = requests.Session()
http.trust_env = False


def wait_for(fn, timeout=8):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if fn():
            return
        time.sleep(0.025)
    raise AssertionError("timed out waiting for " + str(fn))


def chat(text, key=KEY, cc="", system="", **params):
    messages = [{"role": "system", "content": system}] if system else []
    messages.append({"role": "user", "content": text})
    body = dict(model=MODEL, temperature=0, messages=messages)
    body.update(params)
    return http.post(
        API,
        json=body,
        headers={"Authorization": "Bearer " + key, "Cache-Control": cc},
        timeout=10,
    )


def sql(query, params=()):
    with psycopg.connect(DB, autocommit=True) as db:
        cursor = db.execute(query, params)
        return cursor.fetchall() if cursor.description else []


def tenant(name, cap=100_000_000_000, rpm=10000, tpm=50000000):
    key = "sk-test-only-" + name
    sql(
        "insert into tenants(id,cap_nano,rpm,tpm) values(%s,%s,%s,%s)",
        (name, cap, rpm, tpm),
    )
    sql(
        "insert into virtual_keys(digest,tenant_id) values(%s,%s)",
        (hashlib.sha256(key.encode()).hexdigest(), name),
    )
    return key


def mock(*rules, host=PRIMARY):
    http.delete(host + "/__admin/mappings").raise_for_status()
    for rule in rules or (mapping(), mapping(True)):
        http.post(host + "/__admin/mappings", json=rule).raise_for_status()


def setup():
    if http.get(TOXI + "/proxies/primary").status_code == 404:
        http.post(
            TOXI + "/proxies",
            json={
                "name": "primary",
                "listen": "0.0.0.0:18666",
                "upstream": os.getenv("TOXI_UPSTREAM", "primary-llm:8080"),
            },
        ).raise_for_status()
    mock()
    mock(host=FALLBACK)
    for i in range(3):
        r = chat("warmup", cc="no-cache")
        assert r.ok, r.text
    assert r.headers["X-Gateway-Provider"] == "primary"
