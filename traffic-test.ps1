$ErrorActionPreference = "Stop"

$url = "http://localhost:8080/v1/chat/completions"

$headers = @{
    Authorization = "Bearer sk-local-development-only"
}

# Verify that both providers are local mocks
$container = docker compose ps -q gateway | Select-Object -First 1

if (-not $container) {
    throw "Gateway container is not running."
}

$config = docker inspect $container | ConvertFrom-Json
$settings = $config[0].Config.Env

if (
    $settings -notcontains "PRIMARY_URL=http://primary-llm:8080/v1/chat/completions" -or
    $settings -notcontains "FALLBACK_URL=http://fallback-llm:8080/v1/chat/completions"
) {
    throw "This traffic generator requires local mock providers."
}

$questions = @(
    "How do I rotate my API key?",
    "How do I reset my password?",
    "How do I configure a custom domain?",
    "How do I verify an email address?"
)

$paraphrases = @(
    "How can I rotate my API key?",
    "How can I reset my password?",
    "How can I configure a custom domain?",
    "How can I verify an email address?"
)

$runId = [guid]::NewGuid().ToString()

$total = 200
$l1 = 0
$l2 = 0
$miss = 0
$errors = 0

function Invoke-RelayTrafficRequest {
    param(
        [string]$Prompt,
        [double]$Temperature
    )

    $body = @{
        model = "gpt-4o-mini"
        temperature = $Temperature
        stream = $false
        user = $runId
        messages = @(
            @{
                role = "user"
                content = $Prompt
            }
        )
    } | ConvertTo-Json -Depth 10

    Invoke-WebRequest `
        -UseBasicParsing `
        -Uri $url `
        -Method Post `
        -Headers $headers `
        -ContentType "application/json" `
        -Body $body `
        -TimeoutSec 15
}

Write-Host "Warming up cache..." -ForegroundColor Cyan

foreach ($question in $questions) {
    $null = Invoke-RelayTrafficRequest $question 0
}

Start-Sleep -Seconds 2

Write-Host "Starting synthetic traffic..." -ForegroundColor Cyan

for ($i = 1; $i -le $total; $i++) {

    $index = Get-Random -Minimum 0 -Maximum 4
    $type = Get-Random -Minimum 1 -Maximum 101

    if ($type -le 30) {
        $prompt = $questions[$index]
        $temperature = 0
    }
    elseif ($type -le 65) {
        $prompt = $paraphrases[$index]
        $temperature = 0
    }
    else {
        $prompt = "Explain transaction number $i"
        $temperature = 0.8
    }

    try {
        $timer = [System.Diagnostics.Stopwatch]::StartNew()

        $response = Invoke-RelayTrafficRequest $prompt $temperature

        $timer.Stop()

        $cache = [string]$response.Headers["X-Gateway-Cache"]
        $provider = [string]$response.Headers["X-Gateway-Provider"]
        $latency = $timer.ElapsedMilliseconds

        switch ($cache) {
            "L1" {
                $l1++
                $color = "Green"
            }
            "L2" {
                $l2++
                $color = "Cyan"
            }
            "MISS" {
                $miss++
                $color = "Yellow"
            }
            default {
                $errors++
                $color = "Red"
            }
        }

        Write-Host "[$i/$total] $cache | $provider | $latency ms" `
            -ForegroundColor $color
    }
    catch {
        $errors++
        Write-Host "Request $i failed: $_" -ForegroundColor Red
    }

    Start-Sleep -Milliseconds 500
}

$hitRate = [math]::Round((($l1 + $l2) / $total) * 100, 2)

Write-Host ""
Write-Host "========== RESULTS ==========" -ForegroundColor Magenta
Write-Host "Total Requests : $total"
Write-Host "L1 Hits        : $l1" -ForegroundColor Green
Write-Host "L2 Hits        : $l2" -ForegroundColor Cyan
Write-Host "Cache Misses   : $miss" -ForegroundColor Yellow
Write-Host "Errors         : $errors" -ForegroundColor Red
Write-Host "Cache Hit Rate : $hitRate%"
Write-Host "=============================" -ForegroundColor Magenta