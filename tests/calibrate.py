from common import R, chat, os, setup, tenant, wait_for
import csv, collections, pathlib

rows = list(csv.DictReader(open("tests/golden.csv", encoding="utf8"), delimiter="|"))
classes = ["paraphrase", "entity", "polarity", "unrelated"]
assert len(set(r["anchor"] for r in rows)) == 40
assert [sum(bool(r[k]) for r in rows) for k in classes] == [40, 30, 25, 25]
setup()
key = tenant("eval")
seeds = []
for row in rows:
    # only-lookup on probes keeps the same 40-candidate index throughout the sweep.
    r = chat(row["anchor"], key)
    assert r.ok and r.headers["X-Gateway-Cache"] == "MISS", (row, r.text, r.headers)
    seeds.append(r.headers["X-Eval-Key"])
wait_for(lambda: all(R.exists("vec:" + s) for s in seeds))
cases = []
for k in classes:
    for row, source in zip(rows, seeds):
        if not row[k]:
            continue
        r = chat(row[k], key, cc="only-lookup")
        assert r.ok and r.headers.get("X-Eval-Source") in seeds, (r.headers, r.text)
        h = r.headers
        cases.append(
            (
                k,
                float(h["X-Eval-Score"]),
                h["X-Eval-Guard"] == "true",
                source == h["X-Eval-Source"],
                h["X-Gateway-Cache"] == "L2",
            )
        )


def measure(t=None):
    counts = collections.Counter()
    for k, score, guard, correct, hit in cases:
        if hit if t is None else score >= t and guard:
            counts[k if k != "paraphrase" or correct else "wrong_source"] += 1
    fp = sum(counts[k] for k in classes[1:])
    return counts, fp, counts["paraphrase"]


table = [
    "## BGE-small-en-v1.5 · Redis HNSW · 120 pairs",
    "",
    "| τ | FPR / 80 | Recall / 40 | Entity / 30 | Polarity / 25 | 20 FP + FN |",
    "|---:|---:|---:|---:|---:|---:|",
]
best = None
for i in range(80, 99):
    c, fp, tp = measure(i / 100)
    table.append(
        f"| {i / 100:.2f} | {fp / 80:.2%} | {tp / 40:.2%} | {c['entity']} | {c['polarity']} | {fp * 20 + 40 - tp} |"
    )
    if (
        best is None
        and fp <= 1
        and not (c["entity"] or c["polarity"] or c["wrong_source"])
    ):
        best = i / 100
c, fp, tp = measure()
table += [
    "",
    f"Lowest safe τ = {best}. Live route returned {tp}/40 correct hits, {fp}/80 false positives. Wrong-source hits = {c['wrong_source']}.",
]
report = "\n".join(table) + "\n"
print(report)
pathlib.Path("results").mkdir(exist_ok=True)
pathlib.Path("results/sweep.md").write_text(report, encoding="utf8")
if os.getenv("GITHUB_STEP_SUMMARY"):
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf8") as f:
        f.write(report)
assert fp <= 1 and tp >= 30 and not (c["entity"] or c["polarity"] or c["wrong_source"])
assert best is not None and best == float(os.getenv("BALANCED_THRESHOLD", "0.96")), best
