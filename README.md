# Relay · OpenAI-compatible LLM gateway

<!-- metrics -->
**GitHub Actions** · 3,001 requests over 60 seconds · 50 requests/s · local WireMock providers · Redis on tmpfs (no disk durability)

| Metric | Baseline | Measured | Gate |
|---|---|---|---|
| L1 / L2 p95 | 400 ms mock delay | 2.23 / 6.76 ms | <10 / <50 ms |
| Miss overhead p95 | 400 ms mock delay subtracted | 3.59 ms | <15 ms |
| False positives / recall at τ 0.96 | 120 labeled pairs | 0.00% / 82.5% | ≤1.5% / ≥75% |
| Entity / polarity leaks | 30 / 25 negatives | 0 / 0 | 0 / 0 |
| Estimated savings at 40% hits | $0.0050 | 40.0% ($0.0020) | Ledger verified |
| Recovery after 429 / open circuit | Primary unavailable | 6.09 / 5.46 ms | <500 / <100 ms |
| HTTP 5xx / dropped iterations | 3,001 requests | 0 / 0 | 0 / 0 |
<!-- /metrics -->

Relay puts tenant budgets, exact and semantic caching, and provider failover behind `POST /v1/chat/completions`. Point an OpenAI chat client at the gateway and give it a virtual key. Provider credentials stay on the server.

[Run the demo](docs/demo.md) · [Architecture](docs/architecture.md) · [Operations and SDK examples](docs/operations.md) · [Reliability run](https://github.com/Amithota05/relay-llm-gateway/actions/runs/51381383078) · [Security run](https://github.com/Amithota05/relay-llm-gateway/actions/runs/51382605751)

### Reading the benchmark

The [reference results](docs/benchmarks/35908e2/) come from PR #13 at commit `35908e2`. The [k6 run](docs/benchmarks/35908e2/load.json) recorded 751 exact hits, 1,050 semantic hits and 1,200 misses. Miss overhead includes local networking and mock processing above the injected delay. A [separate ledger experiment](docs/benchmarks/35908e2/savings.json) used 40 hits in 100 calls with constant mock usage. Savings are estimates. Live provider latency, billing and durable storage performance will differ.

## Try it in two minutes after the first build

Start Docker Desktop with Linux containers. From the repository root, use Python 3.10+ and Docker Compose v2 with `--wait`. The first build downloads the model weights and can take several minutes. Reserve ports 8080, 9091, 3000 and 9090.

```powershell
python scripts/demo.py --start
curl.exe http://127.0.0.1:9091/actuator/health
python scripts/demo.py --failover --traffic
```

The demo uses local WireMock providers and a new cache scope each run. Expect **MISS → L1 → L2** for a question, its exact repeat and a paraphrase. It also verifies that changing “five” to “ten” forces a fresh provider call. WireMock returns canned text. The assertions check routing. The optional outage stops and restores only the demo primary.

```powershell
docker compose -p relay-demo --env-file .env.example -f compose.yaml --profile monitor down
```

For Docker alone, see the [Windows quickstart](docs/operations.md#first-run-on-windows). With the demo running and the OpenAI package installed, try streaming from Python.

```python
from openai import OpenAI

client = OpenAI(base_url="http://127.0.0.1:8080/v1",
                api_key="sk-local-development-only", max_retries=0)
for chunk in client.chat.completions.create(
    model="gpt-4o-mini", temperature=0, stream=True,
    messages=[{"role": "user", "content": "How do I rotate my API key?"}],
):
    if chunk.choices:
        print(chunk.choices[0].delta.content or "", end="", flush=True)
```

## Request path

```mermaid
flowchart TD
  A[OpenAI chat client] --> B[Java 21 and Spring Boot 4.1.4]
  B --> C[Authenticate in PostgreSQL and validate]
  C --> D{Redis Lua reservation}
  D -->|Denied| X[Reject before dispatch]
  D -->|Eligible| E{L1 exact match}
  E -->|Miss| F{Local ONNX and scoped HNSW plus guards}
  F -->|Miss| G[Primary or fallback]
  D -->|Cache bypass| G
  E -->|Hit| H[JSON or SSE response]
  F -->|Hit| H
  G --> H
  H -.-> I[Async ledger and settlement]
  I --> J[Metrics, traces and eligible cache writes]
```

## When a cache miss is the right answer

“Explain Redis caching in exactly five simple bullet points” and the same request for ten points can be close in embedding space. A live Gemini test exposed an incorrect five-point replay. [Guard.java](src/main/java/dev/relay/Guard.java) now checks quantity expressions even on the FAQ route. The eight-case manual retest covered five, ten and numeric 7, plus repeats, a paraphrase and original entry integrity.

In the [120-pair sweep](docs/benchmarks/35908e2/sweep.md), lowering the threshold from 0.96 to 0.95 recovered two paraphrases but admitted two false positives. The balanced route chose 0.96. Zero observed false positives on this synthetic calibration set still leaves uncertainty on new prompts. Evaluate a held-out sample from your domain before deployment.

## Observe and test

![Local Grafana dashboard showing request rates, cache hits, latency, time to first token, cost and fallbacks](docs/grafana.webp)

This screenshot captures a separate local session. Open [Grafana](http://127.0.0.1:3000/d/relay) during the demo and select **Last 5 minutes**. Health and Prometheus metrics use port **9091**. Chat uses **8080**.

- [Reproduce CI](docs/operations.md#reproduce-the-tests) with Docker Compose, the official OpenAI SDK, k6, WireMock and Toxiproxy. CI regenerates the table in its README artifact.
- [Inspect fault injection](docs/benchmarks/35908e2/chaos.json) for rate limits, concurrent spending, a stream reset and breaker timing.
- [Review hardening tests](tests/hardening.py) for key lifecycle, tenant separation, delayed settlement, malformed requests and interrupted streams.

## Deployment boundaries

The default stack is a local demonstration with published development credentials. Use private credentials and TLS for real traffic. Redis stores prompt text and answers. Disable caching for sensitive requests. The in-process settlement worker can lose pending work on a crash. Reconcile outstanding holds and add durable job delivery before relying on the ledger for billing. Review [pricing, key rotation and recovery](docs/operations.md#spend-and-resilience) before connecting a live provider.
