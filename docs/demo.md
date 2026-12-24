# Two-minute Relay walkthrough

Use a clean local checkout with Docker Desktop and Python 3.10+. No Python packages or provider keys are needed. Allow time for the first build before recording.

## Prepare in VS Code

Open PowerShell in the repository root. Check which projects are active with `docker compose ls`. Free ports 8080, 9091, 3000 and 9090. Only stop a local project you intend to pause. For example, if your local Gemini gateway is using port 8080, run the following.

```powershell
docker compose -p relay-gemini --env-file .env.gemini stop gateway
```

If the default monitoring project owns the other ports, pause its running services with `docker compose --profile monitor stop grafana prometheus`. If the default gateway owns 8080, use `docker compose stop gateway`.

```powershell
python scripts/demo.py --start
curl.exe http://127.0.0.1:9091/actuator/health
```

The script uses project `relay-demo`, pins both provider URLs to WireMock, checks the running gateway configuration and creates a fresh system prompt per run. It leaves existing volumes intact. Open [Grafana](http://127.0.0.1:3000/d/relay) with the local defaults `admin` and `demo-dashboard-only`. Select **Last 5 minutes** and refresh every five seconds. Keep [the benchmark](../README.md) open in a second tab.

## Record

```powershell
python scripts/demo.py --failover --traffic
```

| Time | What to show | What to say |
|---|---|---|
| 0–20 s | Terminal, first three rows | “The first request goes upstream. Redis serves the identical repeat. The paraphrase hits the vector index after a scope and guard check.” |
| 20–40 s | Five, five, ten | “The second five is an exact hit. Ten must miss because it changes the requested output. This reproduces the routing part of a bug I found with Gemini.” |
| 40–60 s | Fallback, then primary | “I stopped the local primary. The gateway used the fallback and returned to the primary after recovery. Both requests bypassed the cache.” |
| 60–95 s | Dashboard during 45 paced calls | “These panels separate exact hits, semantic hits and misses. The cost panel uses configured prices and mock usage.” |
| 95–120 s | Ledger and reference benchmark | “Here is the recorded provider and charge per request. The p95 numbers come from a separate controlled 50 requests per second run.” |

```powershell
docker compose -p relay-demo --env-file .env.example -f compose.yaml exec -T db psql -U relay -d relay -c "SELECT provider, cache_tier, fallback, status, cost_nano, saved_nano FROM ledger ORDER BY created_at DESC LIMIT 53;"
```

The full run issues 53 calls. Allow a few seconds for settlement. The script exits on unexpected headers. If a repeat misses, check embedding health and worker logs before rerunning. The demo pauses one second for writes. Grafana rates need multiple scrapes. Empty error panels can be normal.

## Finish

```powershell
docker compose -p relay-demo --env-file .env.example -f compose.yaml --profile monitor down
```

Restore only the services you paused. For Gemini use `docker compose -p relay-gemini --env-file .env.gemini start gateway`. For default monitoring use `docker compose --profile monitor start grafana prometheus`. For the default gateway use `docker compose start gateway`. Only one gateway can bind port 8080. Verify health again after startup. If the terminal closed during the outage, running the demo with `--start` brings the demo primary back.
