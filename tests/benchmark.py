"""Warm the three routes, then reconcile k6 timings with the same ledger window."""
import json
import os
import pathlib
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor

from common import R, chat, mapping, mock, setup, sql, tenant, wait_for

folder = pathlib.Path("results")
folder.mkdir(exist_ok=True)
report = folder / "load.json"
report.unlink(missing_ok=True)
exact = "How do I rotate my API key?"
semantic = "How can I rotate my API key?"
key = os.environ.get("API_KEY", "test-key")


def warm(i):
    tier = "L1" if i % 20 < 5 else "L2" if i % 20 < 12 else "MISS"
    prompt = {"L1": exact, "L2": semantic, "MISS": f"Warm invoice {i}"}[tier]
    # Each thread gets its own HTTP session.
    import requests
    from common import API, MODEL
    with requests.Session() as client:
        client.trust_env = False
        response = client.post(
            API, timeout=5,
            headers={"Authorization": "Bearer " + key, "Cache-Control": "only-lookup"},
            json={"model": MODEL, "messages": [{"role": "user", "content": prompt}],
                  "temperature": 0.7 if tier == "MISS" else 0},
        )
        assert response.status_code == 200, (i, response.status_code)
        assert response.headers["X-Gateway-Cache"] == tier, (i, tier)


def settled():
    return R.hlen("budget:{load}:holds") == 0