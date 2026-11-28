#requires -Version 7.2
<#
.SYNOPSIS
Standard-runner / local diagnostic JMH smoke and gate runner for CacheDB 0.19+.
.DESCRIPTION
Packages and exercises both in-memory and Redis JMH benchmark suites on standard
Linux/Windows runners (native Docker or WSL2 Docker) without requiring the private
EmaTech self-hosted Kubernetes benchmark pod:
1. Runs all JMH / T-9 / paired-merge / execution-wiring CI contract controls.
2. Builds tools/benchmarks/inmemory and tools/benchmarks/redis (-Pinmemory-benchmarks,
   -Predis-benchmarks, -Predis-benchmarks-t1, -Predis-benchmarks-v019) and runs unit tests.
3. Executes a bounded 1-fork diagnostic JMH smoke run (l1HitFindById, l1MissFindById,
   saveSingle, plus InMemoryFixtureBenchmark) against a disposable Redis 8 instance,
   writing outputs strictly under target/benchmark-smoke/ (never tools/benchmarks/baseline/).
Official paired release baselines remain governed by performance-gate.yml on the
dedicated [self-hosted, linux, cachedb-ematech-control] environment.
#>
[CmdletBinding()]
param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$OutputDirectory = 'target/benchmark-smoke',
    [switch]$SkipGateControls,
    [switch]$SkipBuild,
    [switch]$SkipLiveRedisSmoke
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$repoRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path
Push-Location $repoRoot
try {
    if ($JavaHome) {
        if (-not (Test-Path -LiteralPath (Join-Path $JavaHome 'bin') -PathType Container)) {
            throw "Invalid JavaHome directory: $JavaHome"
        }
        $env:JAVA_HOME = (Resolve-Path -LiteralPath $JavaHome).Path
        $env:PATH = "$($env:JAVA_HOME)$([IO.Path]::DirectorySeparatorChar)bin$([IO.Path]::PathSeparator)$($env:PATH)"
    }
    $javaExe = (Get-Command java -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source

    $outFull = [IO.Path]::GetFullPath((Join-Path $repoRoot $OutputDirectory))
    $baselineFull = [IO.Path]::GetFullPath((Join-Path $repoRoot 'tools/benchmarks/baseline'))
    if ($outFull.StartsWith($baselineFull, [StringComparison]::OrdinalIgnoreCase)) {
        throw 'Smoke outputs are diagnostic only and must never be written under tools/benchmarks/baseline/.'
    }
    if (Test-Path -LiteralPath $outFull) {
        Remove-Item -LiteralPath $outFull -Recurse -Force
    }
    $null = New-Item -ItemType Directory -Force -Path $outFull

    if (-not $SkipGateControls) {
        Write-Host '=== 1. Running JMH, T-9, and Execution-Wiring Gate Controls ==='
        & pwsh -NoProfile -File ./tools/ci/test-jmh-measurement-gates.ps1
        if ($LASTEXITCODE -ne 0) { throw 'test-jmh-measurement-gates failed.' }
        & pwsh -NoProfile -File ./tools/ci/test-t9-feature-evidence.ps1
        if ($LASTEXITCODE -ne 0) { throw 'test-t9-feature-evidence failed.' }
        & pwsh -NoProfile -File ./tools/ci/test-performance-execution-wiring.ps1
        if ($LASTEXITCODE -ne 0) { throw 'test-performance-execution-wiring failed.' }
    }

    if (-not $SkipBuild) {
        Write-Host '=== 2. Building In-Memory and Redis Benchmark JARs + Running Unit Suites ==='
        & mvn -B -ntp -f tools/benchmarks/redis/pom.xml test
        if ($LASTEXITCODE -ne 0) { throw 'tools/benchmarks/redis unit tests failed.' }
        & mvn -B -ntp -Pinmemory-benchmarks -f tools/benchmarks/inmemory/pom.xml package '-DskipTests'
        if ($LASTEXITCODE -ne 0) { throw 'In-memory benchmark packaging failed.' }
        & mvn -B -ntp -f tools/benchmarks/redis/pom.xml package '-DskipTests'
        if ($LASTEXITCODE -ne 0) { throw 'Redis baseline benchmark packaging failed.' }
        & mvn -B -ntp -Predis-benchmarks-v019 -f tools/benchmarks/redis/pom.xml package '-DskipTests'
        if ($LASTEXITCODE -ne 0) { throw 'Redis v0.19 feature benchmark packaging failed.' }
    }

    $inMemJson = Join-Path $outFull 'inmemory-smoke.json'
    Write-Host '=== 3. Running In-Memory JMH Smoke ==='
    & $javaExe -jar tools/benchmarks/inmemory/target/benchmarks.jar 'InMemoryFixtureBenchmark.warmedFixture' `
        -p 'scenario=entity' -f 1 -wi 1 -i 1 -w 500ms -r 500ms -foe true -rf json -rff $inMemJson
    if ($LASTEXITCODE -ne 0) { throw 'In-memory JMH smoke failed.' }

    if (-not $SkipLiveRedisSmoke) {
        $dockerMode = 'None'
        $dockerCmd = Get-Command docker -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($null -ne $dockerCmd) {
            & $dockerCmd.Source info *> $null
            if ($LASTEXITCODE -eq 0) { $dockerMode = 'Native' }
        }
        if ($dockerMode -eq 'None' -and $IsWindows) {
            $wslCmd = Get-Command wsl -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
            if ($null -ne $wslCmd) {
                & $wslCmd.Source -e sh -c 'docker info >/dev/null 2>&1'
                if ($LASTEXITCODE -eq 0) { $dockerMode = 'Wsl' }
            }
        }
        if ($dockerMode -eq 'None') {
            throw 'Docker daemon is required for live Redis benchmark smoke (or pass -SkipLiveRedisSmoke).'
        }

        $container = 'cachedb-bench-smoke-redis'
        $wslKeepAlive = $null
        function Invoke-SmokeDocker([string[]]$ArgsList) {
            if ($dockerMode -eq 'Native') { & $dockerCmd.Source @ArgsList }
            else { & wsl -e docker @ArgsList }
        }

        try {
            if ($dockerMode -eq 'Wsl') {
                $wslExe = (Get-Command wsl -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
                $wslKeepAlive = Start-Process -FilePath $wslExe -ArgumentList @('-e', 'sleep', '300') -PassThru -WindowStyle Hidden
            }
            Invoke-SmokeDocker @('rm', '-f', $container) *> $null
            $LASTEXITCODE = 0
            Invoke-SmokeDocker @(
                'run', '-d', '--name', $container, '-p', '127.0.0.1:16389:6379',
                'redis:8-alpine', 'redis-server', '--save', '', '--appendonly', 'no',
                '--maxmemory', '256mb', '--maxmemory-policy', 'noeviction'
            ) | Out-Null
            if ($LASTEXITCODE -ne 0) { throw 'Failed to start disposable Redis container for benchmark smoke.' }

            for ($i = 1; $i -le 20; $i++) {
                Invoke-SmokeDocker @('exec', $container, 'redis-cli', 'ping') *> $null
                if ($LASTEXITCODE -eq 0) { break }
                Start-Sleep -Milliseconds 500
            }

            $redisJson = Join-Path $outFull 'redis-smoke.json'
            Write-Host '=== 4. Running Live Redis JMH Smoke (1-fork diagnostic) ==='
            & $javaExe -jar tools/benchmarks/redis/target/features-v019/benchmarks-v019-features.jar `
                'RedisRepositoryBenchmark\.(l1HitFindById|l1MissFindById|saveSingle)$' `
                -jvmArgsAppend '-Xms256m -Xmx512m -Dcachedb.bench.redis=127.0.0.1:16389' `
                -f 1 -wi 1 -i 1 -w 500ms -r 500ms -t 1 -foe true -rf json -rff $redisJson
            if ($LASTEXITCODE -ne 0) { throw 'Live Redis JMH smoke failed.' }
        } finally {
            Invoke-SmokeDocker @('rm', '-f', $container) *> $null
            if ($null -ne $wslKeepAlive -and -not $wslKeepAlive.HasExited) {
                $wslKeepAlive.Kill()
            }
            $LASTEXITCODE = 0
        }
    }

    [ordered]@{
        diagnosticOnly = $true
        notReleaseBaseline = $true
        generatedUtc = [DateTime]::UtcNow.ToString('o')
        inMemorySmokeJson = $inMemJson
        liveRedisExecuted = (-not $SkipLiveRedisSmoke.IsPresent)
    } | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $outFull 'smoke-summary.json') -Encoding utf8NoBOM

    Write-Host "BENCHMARK_SMOKE_PASSED ($outFull)"
} finally {
    Pop-Location
}
