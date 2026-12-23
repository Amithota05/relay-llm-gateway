# Relay · OpenAI-compatible LLM gateway

<!-- metrics -->
**Local integration run** · 3,001 requests over 60 seconds · 50 requests/s · local WireMock providers

| Metric | Baseline | Measured | Gate |
|---|---|---|---|
| L1 / L2 p95 | 400 ms mock delay | 2.78 / 8.56 ms | <10 / <50 ms |
| Miss overhead p95 | 400 ms mock delay subtracted | 6.03 ms | <15 ms |
| False positives / recall at τ 0.96 | 120 labeled pairs | 0.00% / 82.5% | ≤1.5% / ≥75% |
| Entity / polarity leaks | 30 / 25 negatives | 0 / 0 | 0 / 0 |
| Estimated savings at 40% hits | $0.0050 | 40.0% ($0.0020) | Ledger verified |
| Recovery after 429 / open circuit | Primary unavailable | 4.84 / 4.60 ms | <500 / <100 ms |
| HTTP 5xx / dropped iterations | 3,001 requests | 0 / 0 | 0 / 0 |
<!-- /metrics -->

Relay accepts text chat requests at `POST /v1/chat/completions`. It enforces tenant budgets, reuses eligible answers, translates a native Anthropic fallback and streams OpenAI SSE. The default stack is a local sandbox. Two WireMock servers return a fixed answer, so no API key purchase, cloud account or inference charge is needed.

The figures above come from the [recorded run](results/). CI regenerates this table and publishes an updated README artifact on successful runs. The load mix is 25% L1, 35% L2 and 40% uncached calls. The savings row uses a separate 100-request experiment with 40 cache hits and constant mock token counts. Measurements depend on hardware. The mock delay is a configured baseline. No live model latency or provider invoice is claimed.

## First run on Windows

1. Extract the ZIP. Open the folder containing `compose.yaml` in PowerShell.
2. Start Docker Desktop in Linux container mode. Use Docker Compose v2 with `--wait` support. Allow roughly 6 GB RAM, several GB of disk space and network access during build. Java, Maven, Python and Redis are supplied by the images.
3. Run the following command. No environment file is needed.

```powershell
docker compose up -d --build --wait --wait-timeout 180
```

Alternatively, run `.\Start.ps1` in PowerShell if local script execution is already allowed. It starts the same stack and sends two demo requests with the default configuration. The Docker command also works on Linux and macOS. Initial downloads may take several minutes. The build downloads pinned ONNX assets from Hugging Face and verifies their SHA-256 checksums. The models run locally after that.

### Verify it

```powershell
$headers = @{Authorization="Bearer sk-local-development-only"}
$body = '{"model":"gpt-4o-mini","temperature":0,"messages":[{"role":"user","content":"How do I rotate my API key?"}]}'
$r = Invoke-WebRequest -UseBasicParsing -Method Post -Uri http://127.0.0.1:8080/v1/chat/completions -ContentType application/json -Headers $headers -Body $body
$r.Headers["X-Gateway-Cache"]
$r.Content
```

The first request in an empty stack returns `MISS` and “Hello from the local mock.” Repeat after a second for `L1`. Replace “How do I” with “How can I” to try `L2`. The response carries `X-Gateway-Provider`, `X-Gateway-Cache` and `X-Request-Id`. A Python 3 alternative is `python tests/smoke.py`, which uses only the standard library.

### Connect the OpenAI SDK

Install the client with `python -m pip install openai==2.8.1`. Existing chat clients that already use a valid gateway virtual key can change only their base URL. A provider secret belongs on the gateway. The client uses a virtual key.

```python
from openai import OpenAI

client = OpenAI(base_url="http://127.0.0.1:8080/v1",
                api_key="sk-local-development-only", max_retries=0)
args = dict(model="gpt-4o-mini", temperature=0,
            messages=[{"role": "user", "content": "How do I rotate my API key?"}])
print(client.chat.completions.create(**args).choices[0].message.content)
for chunk in client.chat.completions.create(**args, stream=True):
    if chunk.choices:
        print(chunk.choices[0].delta.content or "", end="", flush=True)
```

For curl on Linux/macOS use the following request.

```bash
curl -iN http://127.0.0.1:8080/v1/chat/completions \
  -H 'Authorization: Bearer sk-local-development-only' \
  -H 'Content-Type: application/json' \
  -d '{"model":"gpt-4o-mini","temperature":0,"stream":true,"messages":[{"role":"user","content":"Explain webhooks"}]}'
```

### Health and operations

```bash
docker compose ps
docker compose logs --tail 100 gateway embedding redis
docker compose exec db psql -U relay -d relay -c "SELECT tenant_id, cache_tier, provider, tokens_in, tokens_out, cost_nano, saved_nano, estimated FROM ledger ORDER BY created_at DESC LIMIT 10"
docker compose down
```

Stopping preserves the database and Redis volumes. Start again with `docker compose up -d --wait`. Keep the two volumes together. Deleting both permanently erases keys, usage, balances and answers. Never reset either side of a live installation independently.

## What runs

| Component | Role |
|---|---|
| Spring Boot 3 / Java 21 | Virtual-thread HTTP handlers, bounded requests, OkHttp streaming, per-provider Resilience4j circuit breakers |
| PostgreSQL | Hashed virtual keys, tenant limits and an append-only ledger with per-request usage, latency and cost |
| Redis Stack | Atomic Lua reservations, 60-second sliding windows, exact entries, scoped HNSW vector search and outstanding holds |
| Internal Python sidecar | CPU ONNX Runtime, quantized BGE-small-en-v1.5, 384-dimensional normalized CLS vectors and a strict Quora cross-encoder |
| Control worker | After flush, commit ledger, settle Redis idempotently, export telemetry and cache completed responses |
| Optional monitoring | Prometheus, Grafana and an OTLP HTTP collector with a debug exporter |

```mermaid
flowchart TD
  A[Chat request] --> B[Authenticate and validate]
  B --> C[Reserve in Redis]
  C --> D{Eligible for cache?}
  D -->|Yes| E{Exact hit?}
  E -->|Miss| F{Scoped vector hit and guard pass?}
  D -->|No| G[Primary or fallback]
  F -->|No| G
  E -->|Yes| H[Respond]
  F -->|Yes| H
  G --> H
  H --> I[Async ledger and Redis settlement]
  I --> J[Telemetry and eligible cache writes]
```

### Cache policy

| Model alias | Threshold | Guard | TTL |
|---|---:|---|---:|
| `gpt-4o-mini` | 0.96 | Entity and polarity | 600 s |
| `gpt-4o-mini-strict` | 0.97 | Both guards plus cross-encoder score ≥0.90 | 60 s |
| `gpt-4o-mini-faq` | 0.89 | Polarity only, for public, low-risk FAQs | 3,600 s |

The aliases follow `PUBLIC_MODEL`. All three map to the configured provider models. The [threshold sweep](results/sweep.md) tests the balanced route. It seeds 40 prompts, then probes 40 paraphrases, 30 entity changes, 25 polarity changes and 25 unrelated questions. For each threshold, the evaluator reuses each endpoint's top candidate, score and guard result against the frozen index. It also checks the actual returned tier and candidate identity. `Cache-Control: only-lookup` is a gateway testing extension that permits reads while suppressing writes. The default is the lowest tested threshold with ≤1.5% FPR, zero entity and polarity leaks and no wrong-source hits. Each false positive counts as 20 misses in the report. These are synthetic calibration results, with no independent holdout. Recalibrate with your own domain examples.

The scope digest includes the tenant, system or developer message, alias, format/schema, other generation settings, provider routes and cache version. The pre-filter is applied inside Redis Search before KNN, and the returned scope is checked again. The L1 digest adds normalized user text. Whitespace inside multiline and quoted prompts gets conservative handling. Streams and JSON can reuse the same completed answer. The source prompt and answer are stored in Redis. Use separate tenants or set a stable, opaque `user` value to isolate end users. Disable caching for confidential or changing information.

Only a standalone user message with at most one preceding system/developer message is eligible. Explicitly set temperature ≤0.3. An omitted temperature, tool definitions, common follow-ups, log probabilities, multi-turn histories and `Cache-Control: no-cache` or `no-store` bypass caching. Short prompts under 10 characters use L1 only. Embeddings above the 512-token model limit are skipped. Inference failures degrade to a provider call. The budget check still runs.

### Spend and resilience

- The database checks the SHA-256 digest of each bearer key. The demo tenant starts with a lifetime cap of 100 USD, 10,000 RPM and 50 million TPM. One USD equals 1,000,000,000 nano-USD. Change demo limits with SQL, for example `UPDATE tenants SET cap_nano=5000000 WHERE id='demo';` for 0.005 USD.
- Configure integer nano-USD per token with `INPUT_NANO` and `OUTPUT_NANO`. Defaults are illustrative rates of 1 and 2 USD per million tokens. The estimator uses serialized UTF-8 size plus message overhead and an enforced output limit. The Lua script reserves for up to two attempts before any lookup, so even an otherwise free cache hit can be rejected near a cap. Rate limits account for one logical request and its token usage. Cached answers cost zero and carry estimated avoided cost based on stored usage.
- A single configured price pair applies across providers. Use conservative upper rates. This is a gateway spending policy, not a guarantee about external invoices. Correct bounds require matching prices, provider usage reporting and output limits. Ambiguous timeouts and missing usage are charged conservatively and flagged as estimated. HTTP rejections are treated as unbilled. Charges for tools, audio, images and special pricing tiers are outside this model.
- The SQL ledger insert is idempotent by request UUID. Its trigger blocks updates, deletes and truncation. Redis holds are released only after the insert. The worker retries settlement five times. In-process background work can be lost on a hard crash. Inspect `docker compose exec redis redis-cli HGETALL 'budget:{demo}:holds'` against ledger UUIDs and provider usage before repairing abandoned holds. A missing initialized balance fails closed. For deployment, use a durable reconciliation queue, backups and separate database roles. Do not hand production credentials to this demo stack.
- A 429, 408, 5xx, connection failure or deadline before output triggers at most one alternate dispatch. HTTP rejections fail over immediately. Transport retries use a jittered initial backoff of 5–10 ms. There is no retry loop on the same provider. Breakers open after ten consecutive failures, wait 30 seconds and permit one half-open probe. Connect, read-idle and total call limits are 2, 20 and 120 seconds. `FIRST_TOKEN_MS` defaults to 5,000 and covers the complete JSON response or first meaningful SSE delta. CI uses 1,000.
- SSE is parsed one event at a time and flushed immediately. A role-only prelude can wait for the first content delta. A partial stream returns an SSE error with no provider switch. Only a plain text response with a stop reason and complete terminal event is reusable. Cached SSE replays a content chunk, finish chunk, optional usage and `[DONE]`. It does not reproduce original token boundaries.

## Configuration and limits

Use `.env.example` as the template for an optional local `.env`. Leave it untouched for the free demo. The API binds to loopback on port 8080. Metrics and health use 9091. The default stack exposes no database, model, mock or Redis port to the host. The integration overlay exposes extra loopback ports to run tests.

For a real provider, stop the demo and use a fresh Compose project such as `docker compose -p relayprivate up -d --build --wait`. Keep that project name for subsequent commands. Replace the bootstrap key with a high-entropy secret, set a unique DB password, configure the full HTTPS `PRIMARY_URL` including the completion path, `PRIMARY_MODEL`, `PRIMARY_KEY`, pricing and caps. Set `FALLBACK_URL=` explicitly to disable fallback or configure another HTTPS endpoint, key and model. The gateway refuses paid credentials alongside the bundled demo key or HTTP provider URLs. Keep the current BOOTSTRAP_KEY during the first upgrade. Startup registers the matching legacy key without changing other credentials. Existing rows have an unknown creation time. New keys record creation time automatically. Authentication checks enabled, revoked_at and expires_at on each request. Disabling a key permanently revokes it. Last use is sampled after settlement at most once per minute and may lag or be missing.

#### Rotate the demo bootstrap key

Plan a short maintenance window. Stop all gateway replicas after upgrading them to this version. Protect the database backup and keep both credentials in a secret manager until verification. Do not change PRIMARY_KEY during this procedure. Do not use the bundled development key with a paid provider.

1. Generate a fresh high-entropy gateway key, for example a random 32-byte value encoded as hex. Stage it securely. Keys must contain 20 to 513 printable ASCII characters without spaces.
2. From an authorized admin process, call the following with a PostgreSQL driver. Supply the **new** and then the **current** key as local variables from your secret manager. Only the lowercase SHA-256 digests go to PostgreSQL. The example assumes a fresh psycopg connection named conn.

```python
import hashlib

def digest(key):
    return hashlib.sha256(key.encode("utf-8")).hexdigest()

with conn.transaction():
    ok = conn.execute(
        "SELECT relay_bootstrap(%s, %s)",
        (digest(new_key), digest(current_key)),
    ).fetchone()[0]
    if not ok:
        raise RuntimeError("Rotation refused")
```

3. After commit, set BOOTSTRAP_KEY to the staged new value for every gateway replica, recreate the containers and update clients. Verify the new key works and the old key returns HTTP 401. A failed transaction leaves the previous key unchanged. If startup fails after commit, check the new configuration before retrying. The old key cannot be reactivated by restarting. Never delete the volume to fix a configuration mismatch.

Rotation requires an enabled bootstrap row. Rotate before disabling it. Changing the environment alone after migration causes a startup failure for an unrecognized key. Independent tenant keys are unaffected. All replicas must enforce the updated schema before using expiry or rotation. The database owner is still a privileged administrator.

- The OpenAI adapter forwards a supported subset of text chat fields including tools, stop, structured response formats, max tokens and streaming. One choice, up to 128 messages, a 256 KiB request and 16,384 requested completion tokens are supported. Omitted output limits become 512. Single JSON responses and accumulated text are bounded, and oversized or malformed output is rejected. The gateway does not implement Responses, image input, audio, batch, embeddings for clients or model discovery.
- For a native Anthropic Messages endpoint set `FALLBACK_FORMAT=anthropic`, a full Messages URL and a suitable model. The adapter translates supported system, user and assistant text, stop sequences, token limits and deltas. It rejects unsupported tool/schema settings instead of silently discarding them. The native adapter has fixture tests. No live API was called.
- Configuration uses environment variables. Keep secrets out of Git and logs. Protect Redis, PostgreSQL and telemetry inside a trusted network. Use TLS, secret management, least-privilege database access, data retention limits and a domain-specific privacy review before public deployment. Never expose the test overlay or enable `EVAL_MODE` publicly.

### Monitoring

Set `OTLP_TRACES_URL=http://collector:4318/v1/traces` in `.env` and run `docker compose --profile monitor up -d --build --wait`. Send some requests and open [Grafana](http://127.0.0.1:3000/d/relay). The local credentials are `admin` and `demo-dashboard-only` unless you configure `GRAFANA_PASSWORD`. [Prometheus](http://127.0.0.1:9090) scrapes [gateway metrics](http://127.0.0.1:9091/actuator/prometheus) every five seconds. View exported spans with `docker compose --profile monitor logs collector`. Shut down with `docker compose --profile monitor down`.

Metrics include latency, first token time, cache tier, input and output tokens, fallback, cost and estimated savings. Request IDs are kept out of metric labels. Spans include `tenant_id`, `request_id`, `cache.tier`, `cache.similarity`, `provider.used`, `fallback.triggered`, `ttft.ms`, `cost.usd`, `tokens_in` and `tokens_out`. Rejected requests before reservation increment error counters and do not create ledger rows.

## Reproduce the tests

The regular Docker build runs Java tests. For a native unit run, use JDK 21 and Maven 3.9 with `mvn test`. The deterministic guard generator creates 10,000 scenarios with five assertions each, covering paired amounts, versions, account names, opposite actions and equivalent phrasing. Additional tests cover eligibility, JSON parsing, response validation and translation.

To run all integration checks, stop the demo first to free ports 8080 and 9091. Use Bash on Linux, macOS or WSL with Docker Compose v2, Python 3.12 and k6 1.3.0 on PATH.

```bash
python -m venv .venv
source .venv/bin/activate
python -m pip install -r tests/requirements.txt
bash ci/test.sh
```

The script creates a disposable Compose project and removes its volumes on exit. It must run from a clean local environment. It replaces mock mappings and creates temporary tenants. The GitHub Actions workflow runs on pull requests and manual dispatch. Cold downloads and shared-runner performance vary. The sub-three-minute target is unverified on GitHub. Performance gates can fail on a constrained machine. Preserve the raw results when comparing runs.

| Gate | Checks and evidence |
|---|---|
| Calibration | 40 seeds and 120 probes, thresholds 0.80–0.98, [sweep](results/sweep.md) and GitHub summary |
| Chaos | 429 with Retry-After 5, 503, ten 3-second stalls against a 1-second deadline, direct fallback on request 11, 20 concurrent budget requests and Toxiproxy peer reset after ten SSE deltas. [Results](results/chaos.json) |
| Load | k6 constant arrival rate, actual returned tier and provider checked for every request. Miss overhead includes local networking and provider processing above the injected 400 ms delay. [Results](results/load.json) |
| Contract | Official OpenAI Python client against uncached SSE, cached JSON and cached SSE, all three correlated with ledger values and Prometheus totals. Extra isolation, validation, fail-closed, TTL, corruption and [cost](results/savings.json) checks |

The last local run used the compiled Java 21 application, PostgreSQL 17, Redis Stack 7.4.0-v8 binaries, real quantized ONNX models, WireMock 3.13.1, Toxiproxy 2.12.0 and k6 1.3.0. The services ran as local processes. Compose configuration was validated separately. Docker container startup, Grafana rendering, collector delivery and GitHub-hosted execution still need verification. Passing tests cannot establish that all bugs or vulnerabilities are gone.

### Troubleshooting

| Symptom | Action |
|---|---|
| Docker daemon unavailable | Start Docker Desktop, select Linux containers and check `docker info`. |
| Port already allocated | Stop the process or other Compose project using the listed port. The test overlay also uses 55432, 56379, 18081, 18082 and 8474. |
| Model or Maven download fails | Check access to Docker Hub, Maven Central, PyPI, Hugging Face and its download hosts. Run `docker compose --progress=plain build` again. Never disable checksum checks. |
| 401 or model not found | Use the virtual key from the current project and the configured public model alias. |
| All requests miss | Set temperature to 0, use one standalone question, allow async writes to finish, then check `docker compose logs embedding gateway`. |
| 429 or missing state | Check `error.code`, the tenant limits, in-flight reservations and both volumes. A lost balance requires operator reconciliation. |
| Database authentication fails after editing the password | Existing PostgreSQL volumes keep their initial credentials. Restore the original setting or provision a separate project. |

### Model sources

The [embedding model](https://huggingface.co/Xenova/bge-small-en-v1.5) and [cross-encoder](https://huggingface.co/cross-encoder/quora-distilroberta-base) are fetched by exact revision in `embedding/fetch.py`. Their weights are excluded from the source ZIP. Consult each upstream model card and license for distribution and deployment conditions.
