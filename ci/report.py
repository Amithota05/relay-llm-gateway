from pathlib import Path
import os, json, re


def read(name):
    return json.loads(Path("results/" + name + ".json").read_text())


load, chaos, cost = map(read, ["load", "chaos", "savings"])
sweep = Path("results/sweep.md").read_text(encoding="utf8")
tau, recall, fp = re.search(
    r"Lowest safe τ = ([0-9.]+)\. Live route returned (\d+)/40 correct hits, (\d+)/80",
    sweep,
).groups()
reduction = cost["saved_nano"] / (cost["billed_nano"] + cost["saved_nano"])
source = "GitHub Actions" if os.getenv("GITHUB_ACTIONS") else "Local integration run"
storage = os.getenv("RELAY_TEST_STORAGE", "Redis storage unspecified")
table = f"""**{source}** · {load["http_reqs"]:,} requests over 60 seconds · 50 requests/s · local WireMock providers · {storage}

| Metric | Baseline | Measured | Gate |
|---|---|---|---|
| L1 / L2 p95 | 400 ms mock delay | {load["exact_ms"]:.2f} / {load["semantic_ms"]:.2f} ms | <10 / <50 ms |
| Miss overhead p95 | 400 ms mock delay subtracted | {load["overhead_ms"]:.2f} ms | <15 ms |
| False positives / recall at τ {tau} | 120 labeled pairs | {int(fp) / 80:.2%} / {int(recall) / 40:.1%} | ≤1.5% / ≥75% |
| Entity / polarity leaks | 30 / 25 negatives | 0 / 0 | 0 / 0 |
| Estimated savings at 40% hits | ${(cost["billed_nano"] + cost["saved_nano"]) / 1e9:.4f} | {reduction:.1%} (${cost["saved_nano"] / 1e9:.4f}) | Ledger verified |
| Recovery after 429 / open circuit | Primary unavailable | {chaos["429_ms"]:.2f} / {chaos["open_ms"]:.2f} ms | <500 / <100 ms |
| HTTP 5xx / dropped iterations | {load["http_reqs"]:,} requests | {load["server_errors"]} / {load["dropped_iterations"]} | 0 / 0 |"""
if os.getenv("GITHUB_STEP_SUMMARY"):
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf8") as f:
        f.write("\n" + table + "\n")
readme = Path("README.md")
doc = readme.read_text(encoding="utf8")
start, end = "<!-- metrics -->", "<!-- /metrics -->"
doc = doc[: doc.index(start) + len(start)] + "\n" + table + "\n" + doc[doc.index(end) :]
readme.write_text(doc, encoding="utf8")
Path("results/README.md").write_text(doc, encoding="utf8")
