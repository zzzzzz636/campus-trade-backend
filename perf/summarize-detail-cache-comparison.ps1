param([string]$ResultsDir = (Join-Path $PSScriptRoot 'results/2026-11-23'))

$ErrorActionPreference = 'Stop'
$rows = @()
foreach ($mode in @('off', 'v1', 'v2')) {
    $counterPath = Join-Path $ResultsDir "counters-$mode.csv"
    $counters = Import-Csv $counterPath
    foreach ($phase in @('cold', 'hot')) {
        foreach ($vus in @(10, 50)) {
            foreach ($round in 1..3) {
                $name = "detail-$mode-$phase-vus$vus-run$round"
                $data = Get-Content (Join-Path $ResultsDir "$name.json") -Raw | ConvertFrom-Json
                $counter = $counters | Where-Object {
                    $_.Phase -eq $phase -and [int]$_.VUs -eq $vus -and [int]$_.Round -eq $round
                } | Select-Object -First 1
                if ($null -eq $counter) { throw "Missing counters for $name" }
                $rows += [pscustomobject]@{
                    Mode = $mode; Phase = $phase; VUs = $vus; Round = $round
                    Requests = [long]$data.metrics.http_reqs.count
                    Rps = [double]$data.metrics.http_reqs.rate
                    P50Ms = [double]$data.metrics.http_req_duration.med
                    P95Ms = [double]$data.metrics.http_req_duration.'p(95)'
                    P99Ms = [double]$data.metrics.http_req_duration.'p(99)'
                    ErrorPercent = [double]$data.metrics.http_req_failed.value * 100
                    CheckPassPercent = [double]$data.metrics.checks.value * 100
                    MySqlSelects = [long]$counter.MySqlSelectDelta
                    RedisKeyHits = [long]$counter.RedisKeyHitsDelta
                    RedisKeyMisses = [long]$counter.RedisKeyMissesDelta
                    AppCpuSeconds = [double]$counter.AppCpuSecondsDelta
                    AppWorkingSetMb = [double]$counter.AppWorkingSetMb
                }
            }
        }
    }
}
$rows | Export-Csv (Join-Path $ResultsDir 'comparison-runs.csv') -NoTypeInformation
$summary = foreach ($group in ($rows | Group-Object Mode, Phase, VUs)) {
    $items = @($group.Group)
    [pscustomobject]@{
        Mode = $items[0].Mode; Phase = $items[0].Phase; VUs = $items[0].VUs
        Runs = $items.Count
        MeanP50Ms = [math]::Round(($items | Measure-Object P50Ms -Average).Average, 2)
        MeanP95Ms = [math]::Round(($items | Measure-Object P95Ms -Average).Average, 2)
        MeanP99Ms = [math]::Round(($items | Measure-Object P99Ms -Average).Average, 2)
        MeanRps = [math]::Round(($items | Measure-Object Rps -Average).Average, 1)
        MeanErrorPercent = [math]::Round(($items | Measure-Object ErrorPercent -Average).Average, 3)
        MeanCheckPassPercent = [math]::Round(($items | Measure-Object CheckPassPercent -Average).Average, 3)
        MeanMySqlSelects = [math]::Round(($items | Measure-Object MySqlSelects -Average).Average, 1)
        MeanRedisKeyHits = [math]::Round(($items | Measure-Object RedisKeyHits -Average).Average, 1)
        MeanRedisKeyMisses = [math]::Round(($items | Measure-Object RedisKeyMisses -Average).Average, 1)
        MeanAppCpuSeconds = [math]::Round(($items | Measure-Object AppCpuSeconds -Average).Average, 2)
        MeanAppWorkingSetMb = [math]::Round(($items | Measure-Object AppWorkingSetMb -Average).Average, 1)
    }
}
$summary | Sort-Object Mode, Phase, VUs | Export-Csv (Join-Path $ResultsDir 'comparison-summary.csv') -NoTypeInformation
$summary | Sort-Object Mode, Phase, VUs | Format-Table Mode, Phase, VUs, Runs, MeanP50Ms, MeanP95Ms, MeanP99Ms, MeanRps, MeanErrorPercent, MeanMySqlSelects -AutoSize
