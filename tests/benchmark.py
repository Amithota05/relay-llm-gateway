import json, pathlib, subprocess
from common import chat, mapping, mock, setup, sql, tenant, wait_for

setup()
key = tenant("load")
exact = "How do I rotate my API key?"
semantic = "How can I rotate my API key?"
assert chat(exact, key).ok
wait_for(lambda: chat(exact, key).headers["X-Gateway-Cache"] == "L1")
for _ in range(8):
    assert chat(semantic, key).headers["X-Gateway-Cache"] == "L2"
    assert chat(exact, key).headers["X-Gateway-Cache"] == "L1"
mock(mapping(delay=400))
folder = pathlib.Path("results")
folder.mkdir(exist_ok=True)
before = sql("select count(*) from ledger where tenant_id='load'")[0][0]
run = subprocess.run(["k6", "run", "--quiet", "tests/load.js"])
v = json.loads((folder / "load.json").read_text())
wait_for(
    lambda: (
        sql("select count(*) from ledger where tenant_id='load'")[0][0]
        >= before + v["http_reqs"]
    )
)
stats = sql(
    """select cache_tier,count(*),sum(cost_nano),sum(saved_nano)
from (select * from ledger where tenant_id='load' order by created_at desc limit %s) b group by cache_tier""",
    (v["http_reqs"],),
)
v["billed_nano"] = int(sum(row[2] for row in stats))
v["saved_nano"] = int(sum(row[3] for row in stats))
v["counts"] = {row[0]: row[1] for row in stats}
print(v, flush=True)
(folder / "load.json").write_text(json.dumps(v, indent=2))
mock()
run.check_returncode()
assert v["http_reqs"] >= 3000 and len(stats) == 3 and v["saved_nano"] > 0
