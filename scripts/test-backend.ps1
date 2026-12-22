# Run from any directory. The only containers stopped are those created here.
param([switch]$Load, [switch]$Soak, [switch]$Race)
$ErrorActionPreference = 'Stop'
$original = @{}
foreach ($key in 'EGG_TEST_DSN','EGG_TEST_REDIS','EGG_LOAD','EGG_SOAK','CGO_ENABLED') {
    $original[$key] = [Environment]::GetEnvironmentVariable($key)
}
function Invoke-EggGo {
    & go @args
    if ($LASTEXITCODE -ne 0) { throw 'Go check failed' }
}
Push-Location (Join-Path $PSScriptRoot '../emotion_database')
$pg = $null
$redis = $null
try {
    $secret = [guid]::NewGuid().ToString('N')
    $pg = docker run --rm -d -p 127.0.0.1::5432 -e "POSTGRES_PASSWORD=$secret" postgres:16-alpine
    if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL failed to start' }
    $redis = docker run --rm -d -p 127.0.0.1::6379 redis:7.0-alpine
    if ($LASTEXITCODE -ne 0) { throw 'Redis failed to start' }
    $port = (docker port $pg 5432).Split(':')[-1]
    $env:EGG_TEST_DSN = "host=127.0.0.1 port=$port user=postgres password=$secret dbname=postgres sslmode=disable"
    $env:EGG_TEST_REDIS = docker port $redis 6379
    if (!$env:EGG_TEST_REDIS) { throw 'Missing Redis endpoint' }
    $env:EGG_LOAD = '0'
    $env:EGG_SOAK = '0'
    for ($i = 0; $i -lt 40; $i++) {
        docker exec $pg pg_isready -h 127.0.0.1 -U postgres -q
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Milliseconds 500
    }
    if ($i -eq 40) { throw 'PostgreSQL did not become ready' }
    Invoke-EggGo vet ./...
    Invoke-EggGo build ./...
    Invoke-EggGo test -count=1 ./...
    if ($Race) {
        $env:CGO_ENABLED = '1'
        Invoke-EggGo test -race -count=1 ./realtime ./router ./service
    }
    if ($Load -or $Soak) {
        $env:EGG_LOAD = '1'
        if ($Soak) { $env:EGG_SOAK = '1' }
        Invoke-EggGo test -timeout 6m -count=1 -v -run '^TestSocketLoad$' ./router
        Invoke-EggGo test -run '^$' -bench BenchmarkRecognition -benchtime=20x ./service
    }
} finally {
    foreach ($id in @($redis, $pg)) {
        if ($id -match '^[a-f0-9]{64}$') { docker stop $id | Out-Null }
    }
    foreach ($key in $original.Keys) {
        [Environment]::SetEnvironmentVariable($key, $original[$key])
    }
    Pop-Location
}
