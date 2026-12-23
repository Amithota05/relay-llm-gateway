"""Independent sample for the 40% hit-rate cost comparison."""

from common import R, chat, setup, sql, tenant, wait_for
from pathlib import Path
import json

setup()
key = tenant("savings")
q = "How do I rotate my API key?"
seed = chat(q, key)
assert seed.headers["X-Gateway-Cache"] == "MISS"
wait_for(lambda: R.exists("vec:" + seed.headers["X-Eval-Key"]))
for _ in range(20):
    assert chat(q, key).headers["X-Gateway-Cache"] == "L1"
    assert chat("How can I rotate my API key?", key).headers["X-Gateway-Cache"] == "L2"
for i in range(59):
    assert (
        chat("invoice " + str(i), key, temperature=0.8).headers["X-Gateway-Cache"]
        == "MISS"
    )
wait_for(
    lambda: sql("select count(*) from ledger where tenant_id='savings'")[0][0] == 100
)
billed, saved = sql(
    "select sum(cost_nano),sum(saved_nano) from ledger where tenant_id='savings'"
)[0]
assert billed == 3000000 and saved == 2000000
Path("results").mkdir(exist_ok=True)
Path("results/savings.json").write_text(
    json.dumps(
        dict(requests=100, hits=40, billed_nano=int(billed), saved_nano=int(saved)),
        indent=2,
    )
)
print("100 requests with 40 cache hits verified against the ledger")
