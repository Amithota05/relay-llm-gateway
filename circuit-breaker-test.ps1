$ErrorActionPreference = "Stop"

$url = "http://localhost:8080/v1/chat/completions"

$headers = @{
    Authorization = "Bearer sk-local-development-only"
    "Cache-Control" = "no-cache"
}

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

$results = @()

function Invoke-CircuitTest {

    param(
        [int]$Number,
        [string]$Expected
    )

    $body = @{
        model = "gpt-4o-mini"
        temperature = 0.8
        stream = $false
        messages = @(
            @{
                role = "user"
                content = "Circuit breaker test request $Number"
            }
        )
    } | ConvertTo-Json -Depth 10

    $timer = [System.Diagnostics.Stopwatch]::StartNew()

    $response = Invoke-WebRequest `
        -UseBasicParsing `
        -Uri $url `
        -Method Post `
        -Headers $headers `
        -ContentType "application/json" `
        -Body $body `
        -TimeoutSec 20

    $timer.Stop()

    $provider = [string]$response.Headers["X-Gateway-Provider"]
    $latency = $timer.ElapsedMilliseconds

    $passed = (
        $provider -eq $Expected -and
        $response.StatusCode -eq 200
    )

    $color = if ($passed) { "Green" } else { "Red" }

    Write-Host "Request $Number | Expected: $Expected | Actual: $provider | $latency ms" `
        -ForegroundColor $color

    return [PSCustomObject]@{
        Request   = $Number
        Expected  = $Expected
        Actual    = $provider
        LatencyMs = $latency
        Status    = $response.StatusCode
        Passed    = $passed
        RequestID = [string]$response.Headers["X-Request-Id"]
    }
}

Write-Host "`nPHASE 1: Verify normal operation" -ForegroundColor Cyan

$baseline = Invoke-CircuitTest -Number 0 -Expected "primary"

if (-not $baseline.Passed) {
    throw "Primary is unavailable. Wait 35 seconds and retry."
}

try {

    Write-Host "`nPHASE 2: Stopping primary provider" `
        -ForegroundColor Yellow

    docker compose stop primary-llm

    if ($LASTEXITCODE -ne 0) {
        throw "Unable to stop primary provider."
    }

    Start-Sleep -Seconds 2

    Write-Host "`nPHASE 3: Triggering 10 failures" `
        -ForegroundColor Cyan

    for ($i = 1; $i -le 10; $i++) {

        $result = Invoke-CircuitTest `
            -Number $i `
            -Expected "fallback"

        $results += $result
    }

    Write-Host "`nPHASE 4: Testing OPEN circuit" `
        -ForegroundColor Magenta

    $results += Invoke-CircuitTest `
        -Number 11 `
        -Expected "fallback"

    $openedAt = Get-Date

}
finally {

    Write-Host "`nRestoring primary provider..." `
        -ForegroundColor Yellow

    docker compose up -d --no-deps --wait primary-llm

    if ($LASTEXITCODE -ne 0) {
        throw "Primary restoration failed."
    }
}

Write-Host "`nPHASE 5: Primary restored, circuit still OPEN" `
    -ForegroundColor Magenta

if (((Get-Date) - $openedAt).TotalSeconds -lt 28) {

    $results += Invoke-CircuitTest `
        -Number 12 `
        -Expected "fallback"

}
else {
    Write-Host "Recovery window elapsed. Skipping request 12." `
        -ForegroundColor Yellow
}

Write-Host "`nPHASE 6: Waiting for HALF_OPEN state" `
    -ForegroundColor Cyan

for ($i = 32; $i -gt 0; $i--) {

    Write-Progress `
        -Activity "Waiting for circuit breaker recovery" `
        -Status "$i seconds remaining" `
        -PercentComplete ((32 - $i) / 32 * 100)

    Start-Sleep -Seconds 1
}

Write-Progress `
    -Activity "Waiting for circuit breaker recovery" `
    -Completed

Write-Host "`nPHASE 7: Testing recovery probe" `
    -ForegroundColor Cyan

$results += Invoke-CircuitTest `
    -Number 13 `
    -Expected "primary"

Write-Host "`nPHASE 8: Testing CLOSED circuit" `
    -ForegroundColor Cyan

$results += Invoke-CircuitTest `
    -Number 14 `
    -Expected "primary"

Write-Host "`n========== FINAL RESULTS ==========" `
    -ForegroundColor Magenta

$results | Format-Table `
    Request, Expected, Actual, LatencyMs, Status, Passed `
    -AutoSize

$failed = @($results | Where-Object {
    -not $_.Passed
}).Count

$openRequest = $results | Where-Object {
    $_.Request -eq 11
}

Write-Host "Failed routing checks: $failed"
Write-Host "Request 11 latency: $($openRequest.LatencyMs) ms"

if ($openRequest.LatencyMs -lt 100) {
    Write-Host "Latency target PASSED" -ForegroundColor Green
}
else {
    Write-Host "Latency target exceeded" -ForegroundColor Yellow
}

if ($failed -eq 0 -and $results.Count -eq 14) {
    Write-Host "ALL ROUTING CHECKS PASSED" -ForegroundColor Green
}
else {
    Write-Host "Review failed or skipped checks" `
        -ForegroundColor Yellow
}

$results | Export-Csv `
    -Path ".\circuit-breaker-results.csv" `
    -NoTypeInformation