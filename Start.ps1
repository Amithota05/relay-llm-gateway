$ErrorActionPreference = "Stop"
Set-Location -LiteralPath $PSScriptRoot
docker compose version
if ($LASTEXITCODE -ne 0) { throw "Install Docker Desktop with Compose v2." }
docker info --format '{{.OSType}}'
if ($LASTEXITCODE -ne 0) { throw "Start Docker Desktop in Linux container mode." }
docker compose up -d --build --wait --wait-timeout 180
if ($LASTEXITCODE -ne 0) {
    docker compose logs --tail 50 gateway embedding redis
    throw "Startup failed. See the troubleshooting section of README.md."
}
Write-Host "Relay is ready at http://127.0.0.1:8080/v1"
if (Test-Path .env) { Write-Host "Custom .env detected. Skipping the demo request."; exit 0 }
if ($env:PRIMARY_KEY -or $env:FALLBACK_KEY -or $env:PRIMARY_URL -or $env:FALLBACK_URL) { exit 0 }
$headers = @{Authorization="Bearer sk-local-development-only"}
$payload = @{model="gpt-4o-mini"; temperature=0; messages=@(@{role="user"; content="How do I rotate my API key?"})} | ConvertTo-Json -Depth 5
foreach ($i in 1..2) {
    $reply=Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:8080/v1/chat/completions" -Method Post -Headers $headers -ContentType "application/json" -Body $payload
    Write-Host "Request $i" $reply.Headers["X-Gateway-Cache"] ($reply.Content | ConvertFrom-Json).choices[0].message.content
    Start-Sleep -Milliseconds 600
}
