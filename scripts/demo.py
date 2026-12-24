"""Run the Relay demo against a dedicated local WireMock stack."""
import argparse
import http.client
import json
import os
from pathlib import Path
import subprocess
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
COMPOSE = ["docker", "compose", "-p", "relay-demo", "--env-file", ".env.example",
           "-f", "compose.yaml", "--profile", "monitor"]
PATH = "/v1/chat/completions"
MOCK = {
    "PRIMARY_URL": "http://primary-llm:8080" + PATH,
    "FALLBACK_URL": "http://fallback-llm:8080" + PATH,
    "PRIMARY_KEY": "", "FALLBACK_KEY": "", "FALLBACK_FORMAT": "openai",
    "BOOTSTRAP_KEY": "sk-local-development-only", "PUBLIC_MODEL": "gpt-4o-mini",
    "PRIMARY_MODEL": "gpt-4o-mini", "FALLBACK_MODEL": "gpt-4o-mini",
    "BALANCED_THRESHOLD": "0.96", "OTLP_TRACES_URL": "",
    "DB_PASSWORD": "local-db-only", "FIRST_TOKEN_MS": "5000",
}
QUESTION = "How do I rotate my API key?"
VARIANT = "How can I rotate my API key?"


def compose(*args, capture=False):
    result = subprocess.run(COMPOSE + list(args), cwd=ROOT, check=True,
                            env={**os.environ, **MOCK}, text=True,
                            stdout=subprocess.PIPE if capture else None)
    return result.stdout.strip() if capture else None


def verify():
    if compose("port", "gateway", "8080", capture=True) != "127.0.0.1:8080":
        raise RuntimeError("Start relay-demo with --start and free port 8080.")
    cid = compose("ps", "-q", "gateway", capture=True)
    data = subprocess.check_output(["docker", "inspect", "--format",
                                    "{{json .Config.Env}}", cid], text=True)
    env = dict(item.split("=", 1) for item in json.loads(data))
    for key in ("PRIMARY_URL", "FALLBACK_URL", "PRIMARY_KEY", "FALLBACK_KEY",
                "BOOTSTRAP_KEY", "PUBLIC_MODEL", "BALANCED_THRESHOLD"):
        if env.get(key) != MOCK[key]:
            raise RuntimeError(f"Unexpected {key}. Refusing to send a demo request.")


def chat(scope, question, tier, provider, bypass=False, quiet=False):
    payload = {"model": MOCK["PUBLIC_MODEL"], "temperature": 0,
               "messages": [{"role": "system", "content": scope},
                            {"role": "user", "content": question}]}
    headers = {"Content-Type": "application/json",
               "Authorization": "Bearer " + MOCK["BOOTSTRAP_KEY"]}
    if bypass:
        headers["Cache-Control"] = "no-cache"
    conn = http.client.HTTPConnection("127.0.0.1", 8080, timeout=20)
    try:
        start = time.perf_counter()
        conn.request("POST", PATH, json.dumps(payload), headers)
        response = conn.getresponse()
        body = response.read()
        ms = 1000 * (time.perf_counter() - start)
        actual = (response.status, response.getheader("X-Gateway-Cache"),
                  response.getheader("X-Gateway-Provider"))
        if actual != (200, tier, provider):
            raise RuntimeError(f"{question} expected 200 {tier} {provider}, got {actual}")
        if not json.loads(body)["choices"][0]["message"]["content"]:
            raise RuntimeError("Empty completion")
        if not quiet:
            print(f"{tier:5} {provider:9} {ms:8.1f} ms   {question}", flush=True)
    finally:
        conn.close()


def outage(scope):
    try:
        compose("stop", "primary-llm")
        chat(scope, QUESTION, "MISS", "fallback", bypass=True)
    finally:
        compose("up", "-d", "--no-deps", "--wait", "--wait-timeout", "90", "primary-llm")
    chat(scope, QUESTION, "MISS", "primary", bypass=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--start", action="store_true", help="Build and start relay-demo")
    parser.add_argument("--failover", action="store_true", help="Stop and restore the mock primary")
    parser.add_argument("--traffic", action="store_true", help="Generate 45 seconds of dashboard traffic")
    args = parser.parse_args()
    if args.start:
        compose("up", "-d", "--build", "--wait", "--wait-timeout", "180")
    verify()
    scope = "Relay demo " + uuid.uuid4().hex
    print(scope, flush=True)
    chat(scope, QUESTION, "MISS", "primary")
    time.sleep(1)
    chat(scope, QUESTION, "L1", "cache")
    chat(scope, VARIANT, "L2", "cache")
    fmt = "Explain Redis caching in exactly {} simple bullet points."
    chat(scope, fmt.format("five"), "MISS", "primary")
    time.sleep(1)
    chat(scope, fmt.format("five"), "L1", "cache")
    chat(scope, fmt.format("ten"), "MISS", "primary")
    if args.failover:
        outage(scope)
    if args.traffic:
        print("Open http://127.0.0.1:3000/d/relay and select Last 5 minutes.")
        for _ in range(15):
            for q, tier, provider in [(QUESTION, "L1", "cache"), (VARIANT, "L2", "cache"),
                                      (QUESTION, "MISS", "primary")]:
                chat(scope, q, tier, provider, bypass=tier == "MISS", quiet=True)
                time.sleep(1)
    print("PASS - all selected routing checks matched.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, subprocess.CalledProcessError, RuntimeError, ValueError,
            KeyError, IndexError, http.client.HTTPException) as exc:
        raise SystemExit(f"Demo failed. {exc}") from None
