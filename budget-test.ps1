$ErrorActionPreference = "Stop"

$container = docker compose ps -q gateway |
    Select-Object -First 1

if (-not $container) {
    throw "Gateway is not running."
}

$config = docker inspect $container | ConvertFrom-Json
$settings = $config[0].Config.Env

if (
    $settings -notcontains "PRIMARY_URL=http://primary-llm:8080/v1/chat/completions" -or
    $settings -notcontains "FALLBACK_URL=http://fallback-llm:8080/v1/chat/completions"
) {
    throw "This test requires local mock providers."
}

$tenant = "budget_" + [guid]::NewGuid().ToString("N").Substring(0, 10)
$key = "sk-test-" + [guid]::NewGuid().ToString("N")

$sha = [System.Security.Cryptography.SHA256]::Create()

$hash = $sha.ComputeHash(
    [System.Text.Encoding]::UTF8.GetBytes($key)
)

$digest = [BitConverter]::ToString($hash).Replace("-", "").ToLower()
$sha.Dispose()

Write-Host "Creating isolated test tenant..." -ForegroundColor Cyan
Write-Host "Tenant: $tenant"
Write-Host "Budget: USD 0.005"
Write-Host "Concurrent requests: 20"

$sql = @"
BEGIN;

INSERT INTO tenants (
    id,
    cap_nano,
    rpm,
    tpm
)
VALUES (
    '$tenant',
    5000000,
    10000,
    50000000
);

INSERT INTO virtual_keys (
    digest,
    tenant_id
)
VALUES (
    '$digest',
    '$tenant'
);

COMMIT;
"@

docker compose exec -T db psql `
    -U relay -d relay `
    -v ON_ERROR_STOP=1 `
    -c $sql

if ($LASTEXITCODE -ne 0) {
    throw "Test tenant creation failed."
}

Write-Host "`nLaunching concurrent requests..." `
    -ForegroundColor Yellow

$python = @"
import json
import threading
import concurrent.futures
import urllib.request
import urllib.error

url = "http://gateway:8080/v1/chat/completions"
key = "$key"

barrier = threading.Barrier(20)

def send_request(i):

    body = {
        "model": "gpt-4o-mini",
        "temperature": 0.8,
        "max_tokens": 80,
        "messages": [
            {
                "role": "user",
                "content": "Budget test request " + str(i)
            }
        ]
    }

    req = urllib.request.Request(
        url,
        data=json.dumps(body).encode(),
        headers={
            "Authorization": "Bearer " + key,
            "Content-Type": "application/json",
            "Cache-Control": "no-cache"
        }
    )

    try:
        barrier.wait(timeout=10)

        with urllib.request.urlopen(req, timeout=20) as response:
            response.read()
            return (i, response.status, "success")

    except urllib.error.HTTPError as e:
        data = json.loads(e.read().decode())
        code = data.get("error", {}).get("code", "unknown")
        return (i, e.code, code)

    except Exception as e:
        return (i, 0, str(e))


with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
    results = list(pool.map(send_request, range(1, 21)))


accepted = 0
rejected = 0
unexpected = 0

for i, status, message in results:

    print(f"Request {i:02d} | HTTP {status} | {message}")

    if status == 200:
        accepted += 1

    elif status == 429 and message == "budget_exceeded":
        rejected += 1

    else:
        unexpected += 1

print()
print("========== CONCURRENCY RESULTS ==========")
print("Total requests :", len(results))
print("Accepted       :", accepted)
print("Rejected       :", rejected)
print("Unexpected     :", unexpected)

if accepted > 0 and rejected > 0 and unexpected == 0:
    print("REQUEST ADMISSION TEST PASSED")
else:
    print("REQUEST ADMISSION TEST FAILED")
    raise SystemExit(1)
"@

$python | docker compose exec -T embedding python -

$admissionPassed = ($LASTEXITCODE -eq 0)

Write-Host "`nWaiting for cost reconciliation..." `
    -ForegroundColor Cyan

Start-Sleep -Seconds 3

$checkSql = @"
SELECT
    t.id,
    COUNT(l.request_id) AS processed_requests,
    t.cap_nano AS budget_nano,
    COALESCE(SUM(l.cost_nano), 0) AS spent_nano,
    ROUND(t.cap_nano / 1000000000.0, 8) AS budget_usd,
    ROUND(
        COALESCE(SUM(l.cost_nano), 0) / 1000000000.0,
        8
    ) AS spent_usd,
    CASE
        WHEN COUNT(l.request_id) = 0
            THEN 'NO LEDGER ENTRIES'
        WHEN SUM(l.cost_nano) > t.cap_nano
            THEN 'FAILED - OVERSPENDING'
        ELSE 'WITHIN BUDGET'
    END AS result
FROM tenants t
LEFT JOIN ledger l
    ON t.id = l.tenant_id
WHERE t.id = '$tenant'
GROUP BY t.id, t.cap_nano;
"@

docker compose exec -T db psql `
    -U relay -d relay `
    -v ON_ERROR_STOP=1 `
    -c $checkSql

if ($LASTEXITCODE -ne 0) {
    throw "Ledger verification failed."
}

$redisKey = "budget:{" + $tenant + "}:total"
$holdsKey = "budget:{" + $tenant + "}:holds"

$redisSpend = docker compose exec -T redis `
    redis-cli --raw GET $redisKey

if ($LASTEXITCODE -ne 0 -or
    [string]::IsNullOrWhiteSpace($redisSpend)) {
    throw "Redis balance was unavailable."
}

$holds = docker compose exec -T redis `
    redis-cli --raw HLEN $holdsKey

if ($LASTEXITCODE -ne 0) {
    throw "Unable to check reservations."
}

$ledgerSpend = docker compose exec -T db psql `
    -U relay -d relay -At `
    -c "SELECT COALESCE(SUM(cost_nano),0) FROM ledger WHERE tenant_id='$tenant';"

if ($LASTEXITCODE -ne 0) {
    throw "Unable to read ledger balance."
}

Write-Host "`n========== FINAL VALIDATION =========="

Write-Host "Redis spending    : $redisSpend nano-USD"
Write-Host "Ledger spending   : $ledgerSpend nano-USD"
Write-Host "Outstanding holds : $holds"

if (
    $admissionPassed -and
    [long]$redisSpend -eq [long]$ledgerSpend -and
    [long]$ledgerSpend -gt 0 -and
    [long]$ledgerSpend -le 5000000 -and
    [int]$holds -eq 0
) {
    Write-Host "BUDGET PROTECTION PASSED" -ForegroundColor Green
}
else {
    Write-Host "BUDGET PROTECTION NEEDS REVIEW" `
        -ForegroundColor Red
}

docker compose exec -T db psql `
    -U relay -d relay `
    -c "UPDATE virtual_keys SET enabled=false WHERE tenant_id='$tenant';"