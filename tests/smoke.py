"""Zero-dependency demo run on Windows, Linux or macOS. Requires the mock profile."""

import json, time, urllib.request, os

url = "http://127.0.0.1:8080/v1/chat/completions"
key = os.getenv("BOOTSTRAP_KEY", "sk-local-development-only")


def call(prompt, stream=False):
    data = json.dumps(
        {
            "model": "gpt-4o-mini",
            "temperature": 0,
            "stream": stream,
            "messages": [{"role": "user", "content": prompt}],
        }
    ).encode()
    req = urllib.request.Request(
        url,
        data,
        {"Authorization": "Bearer " + key, "Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=15) as response:
        tier = response.headers["X-Gateway-Cache"]
        print(
            tier,
            response.headers["X-Gateway-Provider"],
            response.headers["X-Request-Id"],
        )
        if stream:
            result = response.read().decode()
            assert "data: [DONE]" in result and '"error"' not in result
        else:
            print(json.load(response)["choices"][0]["message"]["content"])
        return tier


p = "How do I rotate my API key?"
call(p)
time.sleep(0.5)
assert call(p) == "L1"
assert call("How can I rotate my API key?", True) in ("L2", "L1")
print("Smoke checks passed")
