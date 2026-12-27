# Relay · OpenAI-compatible LLM gateway

[![Release](https://img.shields.io/github/v/release/Amithota05/relay-llm-gateway?color=087c69)](https://github.com/Amithota05/relay-llm-gateway/releases/latest)
[![Gateway reliability](https://github.com/Amithota05/relay-llm-gateway/actions/workflows/reliability.yml/badge.svg?event=pull_request)](https://github.com/Amithota05/relay-llm-gateway/actions/workflows/reliability.yml)
[![Manual security scan](https://github.com/Amithota05/relay-llm-gateway/actions/workflows/security.yml/badge.svg?event=workflow_dispatch)](https://github.com/Amithota05/relay-llm-gateway/actions/workflows/security.yml)

Relay sits between your application and its LLM providers. It reuses answers when the request still means the same thing, enforces a budget for each tenant and switches providers if the first one fails before streaming starts.

Keep your OpenAI Chat Completions client. Set its base URL to `http://127.0.0.1:8080/v1` and supply a Relay virtual key. Provider credentials stay on the gateway.

**[3,001-request benchmark](docs/benchmarks/35908e2/load.json)** · 2.23 ms exact-hit p95 · 6.76 ms semantic-hit p95 · 0 HTTP 5xx responses with mocked providers

[Quickstart](#quickstart) · [Architecture](#request-path) · [Benchmarks](#benchmarks) · [Security](#security-and-recovery) · [Operations](docs/operations.md)

![Four Gemini requests. Five points calls the provider, a repeat hits L1, a paraphrase hits L2, and ten points calls the provider again.](docs/relay-demo.svg)

*Four requests from a live Gemini regression test, illustrated with rounded client timings. The prompt labels are abbreviated.*

## When a cache miss is the right answer

In an early test, Gemini explained Redis caching in five bullet points. When the next request asked for **ten**, Relay returned the cached five-point answer. The response was fast, the HTTP status was 200, and the answer was wrong.

[Relay now compares quantities](src/main/java/dev/relay/Guard.java) before accepting a semantic hit, even on the relaxed FAQ route. All eight manual regression cases passed, including the numeric form `7` and a repeat of the original five-point request after the ten-point answer was cached.

| Request | Decision | Work avoided |
|---|---|---|
| Exact repeat within the same scope | **L1** · Redis key lookup | Embedding and provider call |
| Paraphrase that passes the policy checks | **L2** · Local ONNX embedding and Redis HNSW search | Provider call |
| Changed quantity, conflicting intent or low similarity | **MISS** · Ask a provider | None. Generate a fresh answer. |

## Quickstart

The local demo runs two WireMock providers. **No paid API key is needed.** Start Docker Desktop with Linux containers or Docker Engine with Compose v2. Use Python 3.10+ and free ports `8080`, `9091`, `3000` and `9090`. The first build downloads model weights and Maven dependencies.

From a PowerShell terminal in VS Code, clone the project or skip the first two commands if you already have it open.

```powershell
git clone https://github.com/Amithota05/relay-llm-gateway.git
cd relay-llm-gateway
python scripts/demo.py --start
curl.exe http://127.0.0.1:9091/actuator/health
```

Look for `{"status":"UP"}` and the sequence **MISS → L1 → L2 → MISS → L1 → MISS**. The last three requests ask for five, five and ten points. WireMock returns canned text, so this demo checks routing. The Gemini retest above also checked the answers.

### Stream a response

With the demo still running, install the SDK using `python -m pip install openai==2.8.1` and run this Python example.

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://127.0.0.1:8080/v1",
    api_key="sk-local-development-only",
    max_retries=0,
)
stream = client.chat.completions.create(
    model="gpt-4o-mini",
    messages=[{"role": "user", "content": "How do I rotate my API key?"}],
    temperature=0,
    stream=True,
)
for chunk in stream:
    if chunk.choices:
        print(chunk.choices[0].delta.content or "", end="", flush=True)
```

### Test failover and watch Grafana

```powershell
python scripts/demo.py --failover --traffic
```

This stops the demo primary, checks that the fallback responds, restores the primary and sends 45 more requests. Open [Grafana](http://127.0.0.1:3000/d/relay) and select **Last 5 minutes**. The local defaults are `admin` and `demo-dashboard-only`.

![Grafana panels from a local run showing throughput, cache hit rates, latency, time to first token, costs and errors](docs/grafana.webp)

*Separate local session. [Prometheus](http://127.0.0.1:9090) scrapes [gateway metrics](http://127.0.0.1:9091/actuator/prometheus) every five seconds.*

When finished, stop the demo and keep its data volumes.

```powershell
docker compose -p relay-demo --env-file .env.example -f compose.yaml --profile monitor down
```

[Two-minute walkthrough](docs/demo.md) · [Docker-only setup](docs/operations.md#first-run-on-windows) · [Troubleshooting](docs/operations.md#troubleshooting)

## Request path

```mermaid
flowchart TD
    Client[OpenAI chat client] --> Gateway[Java 21 · Spring Boot]
    Gateway --> Auth[Validate request and authenticate virtual key]
    Auth --> DB[(PostgreSQL · keys and limits)]
    Auth --> Budget{Redis Lua · reserve budget}
    Budget -->|Denied| Reject[Reject before dispatch]
    Budget -->|Cache eligible| Exact{Redis · exact hit?}
    Budget -->|Bypass| Router[Provider router]
    Exact -->|Miss| Vector[Local ONNX · BGE embeddings]
    Vector --> Match{Scoped HNSW search and guards}
    Match -->|Miss| Router
    Router --> Primary[Primary provider]
    Router -->|Pre-output failure| Backup[Fallback provider]
    Exact -->|Hit| Reply[Return JSON or stream SSE]
    Match -->|Hit| Reply
    Primary --> Reply
    Backup --> Reply
    Reply -.-> Worker[Background worker]
    Worker --> Ledger[PostgreSQL ledger and Redis settlement]
    Worker --> Cache[Cache complete answers]
    Worker --> Metrics[Prometheus and OpenTelemetry]
```

**Before dispatch.** One Redis Lua script checks rolling request and token limits and reserves estimated spend for up to two provider attempts. A tenant close to its cap can be refused even when the answer would have been cached.

**During inference.** A Resilience4j circuit breaker tracks each provider. Once the client receives generated text, Relay will surface a stream error instead of joining answers from different models. A truncated stream never enters the cache.

**After the response.** The worker records usage by request ID, reconciles the Redis hold, exports telemetry and stores eligible answers. Writes are asynchronous, so an immediate repeat can race the first write.

[Design diagrams](docs/architecture.md) · [Cache policies and TTLs](docs/operations.md#cache-policy) · [Provider configuration](docs/operations.md#configuration-and-limits)

## Benchmarks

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

The [reference run](https://github.com/Amithota05/relay-llm-gateway/actions/runs/51381383078) used commit `35908e2`. [CI regenerates this table](ci/report.py) in its README artifact. The archived files below preserve that run for comparison.

- **Latency.** [k6 recorded](docs/benchmarks/35908e2/load.json) 751 exact hits, 1,050 semantic hits and 1,200 misses. Overhead includes local networking and mock processing above the injected delay.
- **Cost.** A [separate 100-request test](docs/benchmarks/35908e2/savings.json) used 40 hits and constant token counts. Estimated savings depend on traffic and configured prices. No provider invoice was measured.
- **Failure handling.** The [chaos test](docs/benchmarks/35908e2/chaos.json) measured a 429 response and an already-open circuit separately. Ten earlier calls each waited roughly one second for the primary to time out.

### Why the balanced threshold is 0.96

The [threshold sweep](docs/benchmarks/35908e2/sweep.md) used 40 paraphrases and 80 negative examples. Lowering the threshold to 0.95 recovered two more paraphrases but served two incorrect answers. Raising it to 0.97 lost two valid hits without reducing observed errors.

| Cosine threshold | Correct paraphrases | Incorrect hits |
|---|---:|---:|
| 0.95 | 35 / 40 | 2 / 80 |
| **0.96** | **33 / 40** | **0 / 80** |
| 0.97 | 31 / 40 | 0 / 80 |

The same [synthetic examples](tests/golden.csv) were used to choose and evaluate the threshold. Test on held-out queries from your domain before relying on it.

## Security and recovery

| Control | Behavior |
|---|---|
| Virtual keys | PostgreSQL stores key digests. Authentication checks expiry, enabled state and revocation. [Key rotation](docs/operations.md#rotate-the-demo-bootstrap-key) |
| Tenant isolation | Redis filters candidates by scope before ranking. The scope includes tenant, instructions, model alias and response format. [Isolation tests](tests/tenant_isolation.py) |
| Spend limits | Missing initialized balances block dispatch. The ledger rejects updates and deletions. [Settlement and recovery](docs/operations.md#spend-and-resilience) |
| Container restrictions | The gateway and embedding service run as non-root users with read-only root filesystems, dropped capabilities and no privilege escalation. [Compose configuration](compose.yaml) |
| CI checks | Pull requests run reliability tests and secret scanning. Scheduled and manual security runs also scan dependencies and both runtime images. [Security workflow](.github/workflows/security.yml) |

**Before using live credentials**, replace demo secrets, use HTTPS and configure prices for your providers. Redis stores prompts and answers. Send `Cache-Control: no-cache` for sensitive requests. A hard crash can leave a reservation unsettled because the worker runs in memory. Reconcile outstanding holds and add durable job delivery before relying on this ledger for billing.

[Reproduce the tests](docs/operations.md#reproduce-the-tests) · [Hardening suite](tests/hardening.py) · [Full security run](https://github.com/Amithota05/relay-llm-gateway/actions/runs/51382605751) · [Model sources](docs/operations.md#model-sources)
