import httpx
import openai
from common import BASE, MODEL, http, setup, sql, tenant, time, wait_for

setup()
key = tenant("contract")
sdk = openai.OpenAI(
    http_client=httpx.Client(trust_env=False),
    api_key=key,
    base_url=BASE,
    max_retries=0,
    timeout=5,
)
messages = [dict(role="user", content="How can I view my billing history?")]
answer = "Hello from the local mock."
for stream in (True, False, True):
    result = sdk.chat.completions.create(
        model=MODEL,
        messages=messages,
        temperature=0,
        stream=stream,
        **({"stream_options": {"include_usage": True}} if stream else {}),
    )
    if stream:
        chunks = list(result)
        assert (
            "".join(c.choices[0].delta.content or "" for c in chunks if c.choices)
            == answer
        )
        assert chunks[-2].choices[0].finish_reason == "stop"
        assert chunks[-1].usage.total_tokens == 40
        wait_for(
            lambda: len(sql("select 1 from ledger where tenant_id='contract'")) > 0
        )
        time.sleep(0.08)
    else:
        assert (
            result.choices[0].message.content == answer
            and result.usage.total_tokens == 40
        )

rows = lambda: sql(
    "select tenant_id,cache_tier,tokens_in,tokens_out,cost_nano from ledger where tenant_id='contract' order by created_at"
)
wait_for(lambda: len(rows()) == 3)
assert rows() == [
    ("contract", "MISS", 30, 10, 50000),
    ("contract", "L1", 30, 10, 0),
    ("contract", "L1", 30, 10, 0),
], rows()


def metrics_ok():
    lines = http.get("http://127.0.0.1:9091/actuator/prometheus").text.splitlines()
    for metric, expected in [
        ("requests", 3),
        ("tokens_in", 90),
        ("tokens_out", 30),
        ("cost_usd", 0.00005),
    ]:
        samples = [
            float(x.split()[-1])
            for x in lines
            if x.startswith("relay_" + metric + "_total{")
            and 'tenant_id="contract"' in x
            and "cache_tier=" in x
        ]
        if len(samples) != 2 or abs(sum(samples) - expected) > 1e-9:
            return False
    return True


wait_for(metrics_ok)
print("Official OpenAI SDK stream, JSON, cached SSE, PostgreSQL and Prometheus passed")
