param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('off', 'v1', 'v2')]
    [string]$Mode,
    [string]$RedisContainer = 'campus-cache-perf-redis-20261123',
    [string]$MySqlContainer = 'campus-perf-20261122-mysql-1',
    [string]$BaseUrl = 'http://host.docker.internal:18080',
    [int[]]$VirtualUsers = @(10, 50),
    [int]$Rounds = 3,
    [string]$HotDuration = '20s',
    [string]$RequestTimeout = '5s',
    [string]$ResultTag = (Get-Date -Format 'yyyy-MM-dd-HHmmss')
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path $PSScriptRoot -Parent
$resultDir = Join-Path $PSScriptRoot "results/$ResultTag"
New-Item -ItemType Directory -Force -Path $resultDir | Out-Null
$productIds = (1001..1300) -join ','
$scriptMount = $PSScriptRoot + ':/scripts:ro'
$resultMount = $resultDir + ':/results'
$counterFile = Join-Path $resultDir "counters-$Mode.csv"
if (Test-Path $counterFile) { throw "结果已存在：$counterFile，请换用新 ResultTag" }

function Get-MySqlSelectCount {
    $lines = & docker exec $MySqlContainer sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u"$MYSQL_USER" "$MYSQL_DATABASE" -N -e "SHOW GLOBAL STATUS"'
    if ($LASTEXITCODE -ne 0) { throw 'Cannot read isolated MySQL status.' }
    $line = $lines | Where-Object { $_ -match '^Com_select\s+' } | Select-Object -First 1
    if (-not $line) { throw 'Com_select not found in MySQL status.' }
    return [long](($line -split '\s+')[1])
}

function Get-RedisStats {
    $raw = (& docker exec $RedisContainer redis-cli INFO stats) -join "`n"
    if ($LASTEXITCODE -ne 0) { throw 'Cannot read isolated Redis status.' }
    $hits = [regex]::Match($raw, '(?m)^keyspace_hits:(\d+)')
    $misses = [regex]::Match($raw, '(?m)^keyspace_misses:(\d+)')
    if (-not $hits.Success -or -not $misses.Success) { throw 'Redis keyspace counters not found.' }
    return @{ Hits = [long]$hits.Groups[1].Value; Misses = [long]$misses.Groups[1].Value }
}

function Get-AppStats {
    $listener = Get-NetTCPConnection -LocalPort 18080 -State Listen -ErrorAction Stop | Select-Object -First 1
    $app = Get-Process -Id $listener.OwningProcess
    return @{ Cpu = [double]$app.CPU; WorkingSetMb = [math]::Round($app.WorkingSet64 / 1MB, 1) }
}

function Warm-AllDetails {
    $hostUrl = $BaseUrl.Replace('host.docker.internal', '127.0.0.1')
    foreach ($id in 1001..1300) {
        $response = Invoke-WebRequest -Uri "$hostUrl/api/products/$id" -TimeoutSec 15
        if ($response.StatusCode -ne 200) { throw "Prewarm failed for product $id" }
    }
    if ($Mode -eq 'off') { return }
    $prefix = if ($Mode -eq 'v1') { 'v1' } else { 'v2' }
    $keys = & docker exec $RedisContainer redis-cli --scan --pattern "campus:product:detail:${prefix}:*"
    if ($LASTEXITCODE -ne 0) { throw 'Cannot verify warmed Redis keys.' }
    $count = @($keys | Where-Object { $_ -match "^campus:product:detail:${prefix}:\d+$" }).Count
    if ($count -ne 300) { throw "Prewarm incomplete: $count/300 detail keys" }
}

function Invoke-K6([string]$phase, [int]$vus, [int]$round) {
    $name = "detail-$Mode-$phase-vus$vus-run$round"
    $log = Join-Path $resultDir "$name.txt"
    $dockerArguments = @(
        'run', '--rm',
        '-e', "BASE_URL=$BaseUrl",
        '-e', "PRODUCT_IDS=$productIds",
        '-e', "CACHE_STATE=$phase",
        '-e', 'PREWARM=false',
        '-e', "VUS=$vus",
        '-e', "DURATION=$(if ($phase -eq 'cold') { '2m' } else { $HotDuration })",
        '-e', "REQUEST_TIMEOUT=$RequestTimeout",
        '-v', $scriptMount,
        '-v', $resultMount,
        'grafana/k6:1.8.3', 'run',
        "--summary-export=/results/$name.json",
        '/scripts/k6-product-detail-cache.js'
    )
    & docker @dockerArguments *> $log
    if ($LASTEXITCODE -ne 0) {
        Get-Content $log -Tail 25
        throw "k6 failed: $name"
    }
    Write-Output "$name complete"
}

foreach ($vus in $VirtualUsers) {
    foreach ($round in 1..$Rounds) {
        # This container exists only for the isolated performance run; do not use a business Redis here.
        & docker exec $RedisContainer redis-cli FLUSHDB | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Cannot reset isolated performance Redis.' }
        foreach ($phase in @('cold', 'hot')) {
            $beforeSql = Get-MySqlSelectCount
            $beforeRedis = Get-RedisStats
            $beforeApp = Get-AppStats
            Invoke-K6 $phase $vus $round
            $afterSql = Get-MySqlSelectCount
            $afterRedis = Get-RedisStats
            $afterApp = Get-AppStats
            [pscustomobject]@{
                Mode = $Mode
                Phase = $phase
                VUs = $vus
                Round = $round
                MySqlSelectDelta = $afterSql - $beforeSql
                RedisKeyHitsDelta = $afterRedis.Hits - $beforeRedis.Hits
                RedisKeyMissesDelta = $afterRedis.Misses - $beforeRedis.Misses
                AppCpuSecondsDelta = [math]::Round($afterApp.Cpu - $beforeApp.Cpu, 2)
                AppWorkingSetMb = $afterApp.WorkingSetMb
            } | Export-Csv -Path $counterFile -NoTypeInformation -Append
            if ($phase -eq 'cold') { Warm-AllDetails }
        }
    }
}
