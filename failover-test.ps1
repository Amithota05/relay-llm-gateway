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
    throw "Local mock providers are required."
}

function Test-RelayProvider {

    $body = @{
        model = "gpt-4o-mini"
        temperature = 0.8
        stream = $false
        messages = @(
            @{
                role = "user"
                content = "Explain distributed systems."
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

    Write-Host "HTTP Status :" $response.StatusCode
    Write-Host "Provider    :" $provider
    Write-Host "Cache       :" $response.Headers["X-Gateway-Cache"]
    Write-Host "Latency     :" $timer.ElapsedMilliseconds "ms"
    Write-Host "Request ID  :" $response.Headers["X-Request-Id"]

    return $provider
}

Write-Host "`nTEST 1: Normal operation" -ForegroundColor Cyan

$normal = Test-RelayProvider

if ($normal -ne "primary") {
    throw "Primary provider was not selected."
}

try {

    Write-Host "`nStopping primary provider..." -ForegroundColor Yellow

    docker compose stop primary-llm

    if ($LASTEXITCODE -ne 0) {
        throw "Unable to stop primary provider."
    }

    Start-Sleep -Seconds 3

    Write-Host "`nTEST 2: Automatic failover" -ForegroundColor Cyan

    $fallback = Test-RelayProvider

    if ($fallback -eq "fallback") {
        Write-Host "FAILOVER PASSED" -ForegroundColor Green
    }
    else {
        throw "Failover failed."
    }

}
finally {

    Write-Host "`nRestoring primary provider..." -ForegroundColor Yellow

    docker compose up -d --no-deps --wait primary-llm

    if ($LASTEXITCODE -ne 0) {
        throw "Primary provider could not be restored."
    }
}

Write-Host "`nTEST 3: Recovery" -ForegroundColor Cyan

$recovered = Test-RelayProvider

if ($recovered -eq "primary") {
    Write-Host "RECOVERY PASSED" -ForegroundColor Green
}
else {
    Write-Host "Primary has not recovered yet." -ForegroundColor Yellow
}