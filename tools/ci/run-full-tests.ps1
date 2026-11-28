#requires -Version 7.2
<#
.SYNOPSIS
Deterministic single-command local test runner for CacheDB 0.19+.
.DESCRIPTION
Executes repository CI contract guards and Maven test suites cleanly across
both HotSpot (Temurin/GraalVM) and OpenJ9 (Semeru) Java 21 distributions, and
supports both native Docker Desktop and WSL2 Docker Engine on Windows:
- UnitOnly: Runs CI contract guards, all non-Docker Maven modules, benchmark
  unit tests, and all 3 standalone sample contract suites (default, encrypted, purge).
- RedisPostgres: Starts disposable Redis + 3-shard Redis Cluster + PostgreSQL,
  applies V019..V019_7 SQL migrations, runs Cluster gate + all Redis/PostgreSQL
  reactor suites (including cachedb-integration-tests, cachedb-production-tests,
  and PostgreSQL initial/bootstrap JFR suites) + OTel observation + all 8 PostgreSQL
  sample external integration tests, and checks JFR carrier pinning.
- Full: Starts Redis + 3-shard Redis Cluster + PostgreSQL + SQL Server + Oracle,
  applies V019..V019_7 across all 3 SQL providers, runs the full multi-provider
  reactor, check-full-environment-tests.ps1 (0 skips), OTel observation, sample
  external integration tests, and JFR carrier pinning verification.
- Auto (default): Selects RedisPostgres if Docker (native or WSL2) is running,
  or fails closed with an actionable message.
#>
[CmdletBinding()]
param(
    [ValidateSet('Auto', 'UnitOnly', 'RedisPostgres', 'Full')]
    [string]$Mode = 'Auto',
    [string]$JavaHome = '',
    [switch]$SkipCiContracts,
    [switch]$SkipClusterPhase,
    [switch]$SkipPhase4a,
    [switch]$SkipPhase4b,
    [string]$ResumeFromModule = '',
    [switch]$KeepContainers
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$repoRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path
Push-Location $repoRoot
$wslKeepAlive = $null
try {
    if ($JavaHome) {
        if (-not (Test-Path -LiteralPath (Join-Path $JavaHome 'bin') -PathType Container)) {
            throw "Invalid JavaHome directory: $JavaHome"
        }
        $env:JAVA_HOME = (Resolve-Path -LiteralPath $JavaHome).Path
        $env:PATH = "$($env:JAVA_HOME)$([IO.Path]::DirectorySeparatorChar)bin$([IO.Path]::PathSeparator)$($env:PATH)"
    }

    $script:DockerBackend = 'None'
    function Resolve-DockerBackend {
        $docker = Get-Command docker -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($null -ne $docker) {
            & $docker.Source info *> $null
            if ($LASTEXITCODE -eq 0) { return 'Native' }
        }
        if ($IsWindows) {
            $wsl = Get-Command wsl -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
            if ($null -ne $wsl) {
                & $wsl.Source -e sh -c 'docker info >/dev/null 2>&1'
                if ($LASTEXITCODE -eq 0) { return 'Wsl' }
            }
        }
        return 'None'
    }

    function Invoke-DockerCommand([string[]]$Arguments, [string]$StandardInput = $null) {
        if ($script:DockerBackend -eq 'Native') {
            $dockerExe = (Get-Command docker -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
            if ($null -ne $StandardInput) {
                $StandardInput | & $dockerExe @Arguments
            } else {
                & $dockerExe @Arguments
            }
        } elseif ($script:DockerBackend -eq 'Wsl') {
            $wslExe = (Get-Command wsl -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
            if ($null -ne $StandardInput) {
                $StandardInput | & $wslExe -e docker @Arguments
            } else {
                & $wslExe -e docker @Arguments
            }
        } else {
            throw 'No active Docker backend available.'
        }
    }

    function Test-JdkHasJfr {
        $java = Get-Command java -CommandType Application -ErrorAction Stop | Select-Object -First 1
        $mods = (& $java.Source --list-modules 2>&1) -join "`n"
        return ($mods -match '(?m)^jdk\.jfr@')
    }

    function Assert-ZeroJfrPinning([string]$StageName) {
        if (-not $hasJfr) { return }
        $recordings = @(Get-ChildItem -Path . -Recurse -File -Filter 'virtual-threads-*.jfr' -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -notmatch 'pinning-controls' })
        if ($recordings.Count -eq 0) {
            throw "Expected virtual-thread JFR recordings were not generated in $StageName."
        }
        Write-Host "=== Verifying Zero CacheDB Virtual-Thread Pinning ($StageName`: $($recordings.Count) JFR files) ==="
        $paths = [string[]]@($recordings | Select-Object -First 32 -ExpandProperty FullName)
        & (Join-Path $PSScriptRoot 'check-virtual-thread-pinning.ps1') -RecordingPath $paths -JavaHome $env:JAVA_HOME
        if ($LASTEXITCODE -ne 0) { throw "Virtual-thread pinning detected in $StageName." }
    }

    $script:DockerBackend = Resolve-DockerBackend
    if ($Mode -eq 'Auto') {
        if ($script:DockerBackend -ne 'None') {
            $Mode = 'RedisPostgres'
        } else {
            throw 'Docker daemon is not running (checked native Docker and WSL2). Start Docker or pass -Mode UnitOnly.'
        }
    }

    if ($script:DockerBackend -eq 'Wsl' -and $Mode -ne 'UnitOnly') {
        $wslExe = (Get-Command wsl -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
        # Prevent Windows WSL2 vmIdleTimeout from suspending background containers between commands.
        $wslKeepAlive = Start-Process -FilePath $wslExe -ArgumentList @('-e', 'sleep', '7200') -PassThru -WindowStyle Hidden
    }

    $hasJfr = Test-JdkHasJfr
    Write-Host "CacheDB Test Runner | Mode=$Mode | DockerBackend=$($script:DockerBackend) | JFR=$hasJfr"

    if (-not $SkipCiContracts) {
        Write-Host '=== Phase 1: Repository CI & Documentation Contract Guards ==='
        & pwsh -NoProfile -File ./tools/ci/validate-framework-readiness.ps1
        if ($LASTEXITCODE -ne 0) { throw 'validate-framework-readiness failed.' }
        & pwsh -NoProfile -File ./tools/ci/check-framework-principles.ps1
        if ($LASTEXITCODE -ne 0) { throw 'check-framework-principles failed.' }
        & pwsh -NoProfile -File ./tools/ci/check-tr-docs.ps1
        if ($LASTEXITCODE -ne 0) { throw 'check-tr-docs failed.' }
        & pwsh -NoProfile -File ./tools/ci/check-markdown-links.ps1
        if ($LASTEXITCODE -ne 0) { throw 'check-markdown-links failed.' }
        & pwsh -NoProfile -File ./tools/ci/check-sample-provider-parity.ps1
        if ($LASTEXITCODE -ne 0) { throw 'check-sample-provider-parity failed.' }
        & node ./tools/ci/test-v019-sample-matrix.mjs
        if ($LASTEXITCODE -ne 0) { throw 'test-v019-sample-matrix failed.' }
        & node ./tools/ci/check-v019-audit-scenarios.mjs
        if ($LASTEXITCODE -ne 0) { throw 'check-v019-audit-scenarios failed.' }
        & node ./tools/ci/check-v019-encryption-scenarios.mjs
        if ($LASTEXITCODE -ne 0) { throw 'check-v019-encryption-scenarios failed.' }
        & pwsh -NoProfile -File ./tools/ci/test-v019-postman-contract.ps1
        if ($LASTEXITCODE -ne 0) { throw 'test-v019-postman-contract failed.' }
        & pwsh -NoProfile -File ./tools/ci/test-full-environment-gate.ps1
        if ($LASTEXITCODE -ne 0) { throw 'test-full-environment-gate failed.' }
        & pwsh -NoProfile -File ./tools/ci/test-jmh-measurement-gates.ps1
        if ($LASTEXITCODE -ne 0) { throw 'test-jmh-measurement-gates failed.' }
        & pwsh -NoProfile -File ./tools/ci/test-t9-feature-evidence.ps1
        if ($LASTEXITCODE -ne 0) { throw 'test-t9-feature-evidence failed.' }
    }

    function Invoke-StandaloneSampleUnitSuites {
        Write-Host '=== Installing Local CacheDB Reactor Artifacts for Standalone Samples & Benchmarks ==='
        & mvn -B -ntp -DskipTests install
        if ($LASTEXITCODE -ne 0) { throw 'Local reactor mvn install failed.' }

        Write-Host '=== Running Redis Benchmark Tool Unit Tests ==='
        & mvn -B -ntp -f tools/benchmarks/redis/pom.xml test
        if ($LASTEXITCODE -ne 0) { throw 'Redis benchmark tool unit tests failed.' }

        foreach ($sample in @('sample-cache-database-postgresql', 'sample-cache-database-mssql', 'sample-cache-database-oracle')) {
            Write-Host "=== Running $sample Unit, Encryption, and Tenant-Purge Contract Suites ==="
            & mvn -B -ntp -f "$sample/pom.xml" clean test
            if ($LASTEXITCODE -ne 0) { throw "$sample default unit suite failed." }
            & mvn -B -ntp -f "$sample/pom.xml" -Pencrypted-demo clean test '-Dtest=EncryptedNoteContractTest'
            if ($LASTEXITCODE -ne 0) { throw "$sample encrypted-demo contract suite failed." }
            & mvn -B -ntp -f "$sample/pom.xml" -Ptenant-purge-demo clean test '-Dtest=TenantPurgeOptInTest,TenantPurgeContractTest'
            if ($LASTEXITCODE -ne 0) { throw "$sample tenant-purge-demo contract suite failed." }
        }
    }

    function Invoke-SampleExternalSuites([string]$SampleDir, [string]$MainJdbcUrl, [string]$PurgeJdbcUrl, [string]$JdbcUser, [string]$JdbcPassword, [string]$PurgeUser = '') {
        $savedNs = $env:CACHEDB_TEST_NAMESPACE
        $savedAllow = $env:CACHEDB_ALLOW_LOCAL_DISPOSABLE_FIXTURES
        $savedUrl = $env:CACHEDB_TEST_DATASOURCE_URL
        $savedUser = $env:CACHEDB_TEST_DATASOURCE_USERNAME
        $savedPass = $env:CACHEDB_TEST_DATASOURCE_PASSWORD
        $savedRedis = $env:CACHEDB_TEST_REDIS_URI
        try {
            $env:CACHEDB_TEST_NAMESPACE = 'cachedb-local-disposable'
            $env:CACHEDB_ALLOW_LOCAL_DISPOSABLE_FIXTURES = 'true'
            $env:CACHEDB_TEST_DATASOURCE_USERNAME = $JdbcUser
            $env:CACHEDB_TEST_DATASOURCE_PASSWORD = $JdbcPassword
            $env:CACHEDB_TEST_REDIS_URI = 'redis://127.0.0.1:16383/0'

            $env:CACHEDB_TEST_DATASOURCE_URL = $MainJdbcUrl
            Write-Host "=== Running $SampleDir Default Live External ITs (6 ITs + MethodCacheTtlRedisTest) ==="
            & mvn -B -ntp -f "$SampleDir/pom.xml" -Pprovider-integration `
                '-Dtest=MethodCacheTtlRedisTest' `
                '-Dit.test=AuditExternalIT,CacheApiExternalIT,PubsubSoftRefreshExternalIT,StockDashboardExternalIT,DerivedDeleteRangeExternalIT,RangeDataExternalIT' verify
            if ($LASTEXITCODE -ne 0) { throw "$SampleDir default external ITs failed." }

            Write-Host "=== Running $SampleDir EncryptedNoteExternalIT ==="
            & mvn -B -ntp -f "$SampleDir/pom.xml" '-Pencrypted-demo,provider-integration' `
                '-Dtest=EncryptedNoteContractTest' `
                '-Dit.test=EncryptedNoteExternalIT' verify
            if ($LASTEXITCODE -ne 0) { throw "$SampleDir EncryptedNoteExternalIT failed." }

            $env:CACHEDB_TEST_DATASOURCE_URL = $PurgeJdbcUrl
            if ($PurgeUser) { $env:CACHEDB_TEST_DATASOURCE_USERNAME = $PurgeUser }
            Write-Host "=== Running $SampleDir TenantPurgeExternalIT ==="
            & mvn -B -ntp -f "$SampleDir/pom.xml" '-Ptenant-purge-demo,provider-integration' `
                '-Dtest=TenantPurgeOptInTest' `
                '-Dit.test=TenantPurgeExternalIT' verify
            if ($LASTEXITCODE -ne 0) { throw "$SampleDir TenantPurgeExternalIT failed." }
        } finally {
            $env:CACHEDB_TEST_NAMESPACE = $savedNs
            $env:CACHEDB_ALLOW_LOCAL_DISPOSABLE_FIXTURES = $savedAllow
            $env:CACHEDB_TEST_DATASOURCE_URL = $savedUrl
            $env:CACHEDB_TEST_DATASOURCE_USERNAME = $savedUser
            $env:CACHEDB_TEST_DATASOURCE_PASSWORD = $savedPass
            $env:CACHEDB_TEST_REDIS_URI = $savedRedis
        }
    }

    if ($Mode -eq 'UnitOnly') {
        Write-Host '=== Phase 2: All Non-Container Maven Module Tests ==='
        & mvn -B -ntp test -pl '!cachedb-integration-tests,!cachedb-production-tests'
        if ($LASTEXITCODE -ne 0) { throw 'Unit/module Maven tests failed.' }
        Invoke-StandaloneSampleUnitSuites
        Write-Host 'UNIT_AND_CONTRACT_TESTS_PASSED'
        exit 0
    }

    if ($script:DockerBackend -eq 'None') {
        throw "Mode '$Mode' requires a running Docker daemon."
    }

    $jfrArgs = if ($hasJfr) { @('-Pvirtual-thread-readiness', '-Dcachedb.jfr.required=true') } else { @() }
    $containers = @('cachedb-runner-redis', 'cachedb-runner-postgres', 'cachedb-runner-c1', 'cachedb-runner-c2', 'cachedb-runner-c3', 'cachedb-runner-mssql', 'cachedb-runner-oracle')
    $sqlFiles = @(
        'V019__tenant_protection.sql',
        'V019_1__purge_facade.sql',
        'V019_2__purge_list_scan_kind.sql',
        'V019_3__source_owner_onboarding.sql',
        'V019_4__initial_source_bootstrap.sql',
        'V019_5__namespace_bootstrap_once.sql',
        'V019_6__empty_tenant_activation.sql',
        'V019_7__fresh_identity_allocator.sql'
    )

    try {
        foreach ($c in $containers) {
            Invoke-DockerCommand @('rm', '-f', $c) *> $null
        }
        $LASTEXITCODE = 0
        Get-ChildItem -Path . -Recurse -File -Filter 'virtual-threads-*.jfr' -ErrorAction SilentlyContinue | Remove-Item -Force
        Get-ChildItem -Path . -Recurse -Directory -Include 'surefire-reports', 'failsafe-reports' -ErrorAction SilentlyContinue | Remove-Item -Recurse -Force

        Write-Host "=== Phase 2: Starting Disposable Containers ($Mode) ==="
        Invoke-DockerCommand @(
            'run', '-d', '--name', 'cachedb-runner-redis',
            '-p', '127.0.0.1:16383:6379', '-p', '127.0.0.1:6379:6379',
            'redis:8-alpine', 'redis-server',
            '--save', '', '--appendonly', 'no', '--maxmemory', '512mb', '--maxmemory-policy', 'noeviction'
        )
        if ($LASTEXITCODE -ne 0) { throw 'Failed to start Redis container.' }

        foreach ($port in @(17001, 17002, 17003)) {
            $idx = $port - 17000
            Invoke-DockerCommand @(
                'run', '-d', '--name', "cachedb-runner-c$idx", '--network', 'host',
                'redis:8-alpine', 'redis-server',
                '--bind', '127.0.0.1',
                '--port', "$port",
                '--cluster-enabled', 'yes',
                '--cluster-config-file', "nodes-$port.conf",
                '--cluster-node-timeout', '2000',
                '--protected-mode', 'no',
                '--cluster-bus-port-protected-mode', 'no'
            )
            if ($LASTEXITCODE -ne 0) { throw "Failed to start Redis Cluster node $port." }
        }

        Invoke-DockerCommand @(
            'run', '-d', '--name', 'cachedb-runner-postgres',
            '-e', 'POSTGRES_PASSWORD=LocalFixture_7p92_test',
            '-p', '127.0.0.1:15435:5432',
            'postgres:16-alpine'
        )
        if ($LASTEXITCODE -ne 0) { throw 'Failed to start PostgreSQL container.' }

        if ($Mode -eq 'Full') {
            Invoke-DockerCommand @(
                'run', '-d', '--name', 'cachedb-runner-mssql', '--memory', '3g',
                '-e', 'ACCEPT_EULA=Y',
                '-e', 'MSSQL_SA_PASSWORD=CacheDbSnapshot123',
                '-e', 'MSSQL_PID=Developer',
                '-p', '127.0.0.1:14331:1433',
                'mcr.microsoft.com/mssql/server:2022-CU18-ubuntu-22.04'
            )
            if ($LASTEXITCODE -ne 0) { throw 'Failed to start SQL Server container.' }

            Invoke-DockerCommand @(
                'run', '-d', '--name', 'cachedb-runner-oracle', '--memory', '3g',
                '-e', 'ORACLE_PASSWORD=CacheDbOracle123',
                '-e', 'APP_USER=cachedb',
                '-e', 'APP_USER_PASSWORD=CacheDbOracle123',
                '-p', '127.0.0.1:15211:1521',
                'gvenzl/oracle-free:23.9-slim@sha256:202889b03adeb66f0b87713f5cf01a06af2cfeb0c25e9ba31a74f5cd24172e31'
            )
            if ($LASTEXITCODE -ne 0) { throw 'Failed to start Oracle Free container.' }
        }

        for ($i = 1; $i -le 30; $i++) {
            Invoke-DockerCommand @('exec', 'cachedb-runner-c1', 'redis-cli', '-p', '17001', 'ping') *> $null
            if ($LASTEXITCODE -eq 0) { break }
            Start-Sleep -Seconds 1
        }
        Invoke-DockerCommand @(
            'exec', 'cachedb-runner-c1', 'redis-cli', '-p', '17001',
            '--cluster', 'create', '127.0.0.1:17001', '127.0.0.1:17002', '127.0.0.1:17003',
            '--cluster-replicas', '0', '--cluster-yes'
        )
        if ($LASTEXITCODE -ne 0) { throw 'Failed to initialize 3-shard Redis Cluster.' }

        for ($i = 1; $i -le 30; $i++) {
            Invoke-DockerCommand @('exec', 'cachedb-runner-postgres', 'pg_isready', '-U', 'postgres') *> $null
            if ($LASTEXITCODE -eq 0) { break }
            Start-Sleep -Seconds 1
        }

        Invoke-DockerCommand @('exec', 'cachedb-runner-postgres', 'psql', '-U', 'postgres', '-c', 'CREATE DATABASE cachedb_sample_it;')
        if ($LASTEXITCODE -ne 0) { throw 'Failed to create cachedb_sample_it database.' }
        Invoke-DockerCommand @('exec', 'cachedb-runner-postgres', 'psql', '-U', 'postgres', '-c', 'CREATE DATABASE cachedb_sample_purge_it;')
        if ($LASTEXITCODE -ne 0) { throw 'Failed to create cachedb_sample_purge_it database.' }

        $migrationsRoot = 'cachedb-storage-jdbc/src/main/resources/com/reactor/cachedb/jdbc/migrations'
        $pgBatch = "BEGIN;`n" + (($sqlFiles | ForEach-Object { Get-Content -LiteralPath (Join-Path "$migrationsRoot/postgres" $_) -Raw }) -join "`n") + "`nCOMMIT;`n"
        Invoke-DockerCommand @('exec', '-i', 'cachedb-runner-postgres', 'psql', '-U', 'postgres', '-d', 'postgres', '-v', 'ON_ERROR_STOP=1') $pgBatch
        if ($LASTEXITCODE -ne 0) { throw 'Failed to apply PostgreSQL V019..V019_7 migrations.' }

        $env:CACHEDB_SNAPSHOT_POSTGRES_URL = 'jdbc:postgresql://127.0.0.1:15435/postgres'
        $env:CACHEDB_SNAPSHOT_POSTGRES_USER = 'postgres'
        $env:CACHEDB_SNAPSHOT_POSTGRES_PASSWORD = 'LocalFixture_7p92_test'
        $env:CACHEDB_IT_POSTGRES_URL = 'jdbc:postgresql://127.0.0.1:15435/postgres'
        $env:CACHEDB_IT_POSTGRES_USER = 'postgres'
        $env:CACHEDB_IT_POSTGRES_PASSWORD = 'LocalFixture_7p92_test'
        $env:CACHEDB_IT_REDIS_URI = 'redis://127.0.0.1:16383/10'

        if ($Mode -eq 'Full') {
            Write-Host 'Waiting for SQL Server and Oracle containers to become healthy...'
            $mssqlReady = $false
            for ($i = 1; $i -le 90; $i++) {
                Invoke-DockerCommand @('exec', 'cachedb-runner-mssql', '/opt/mssql-tools18/bin/sqlcmd', '-S', 'localhost', '-U', 'sa', '-P', 'CacheDbSnapshot123', '-C', '-Q', 'SELECT 1', '-b') *> $null
                if ($LASTEXITCODE -eq 0) { $mssqlReady = $true; break }
                Start-Sleep -Seconds 2
            }
            if (-not $mssqlReady) { throw 'SQL Server container did not become ready in time.' }

            $oracleReady = $false
            for ($i = 1; $i -le 120; $i++) {
                Invoke-DockerCommand @('exec', 'cachedb-runner-oracle', 'healthcheck.sh') *> $null
                if ($LASTEXITCODE -eq 0) { $oracleReady = $true; break }
                Start-Sleep -Seconds 2
            }
            if (-not $oracleReady) { throw 'Oracle Free container did not become ready in time.' }

            Invoke-DockerCommand @('exec', 'cachedb-runner-mssql', '/opt/mssql-tools18/bin/sqlcmd', '-S', 'localhost', '-U', 'sa', '-P', 'CacheDbSnapshot123', '-C', '-b', '-Q', 'CREATE DATABASE cachedb_snapshot; ALTER DATABASE cachedb_snapshot SET ALLOW_SNAPSHOT_ISOLATION ON; CREATE DATABASE cachedb_sample_it; ALTER DATABASE cachedb_sample_it SET ALLOW_SNAPSHOT_ISOLATION ON; CREATE DATABASE cachedb_sample_purge_it; ALTER DATABASE cachedb_sample_purge_it SET ALLOW_SNAPSHOT_ISOLATION ON;')
            if ($LASTEXITCODE -ne 0) { throw 'Failed to create SQL Server fixture databases.' }

            $mssqlBatch = "SET XACT_ABORT ON;`nBEGIN TRANSACTION;`n" + (($sqlFiles | ForEach-Object { Get-Content -LiteralPath (Join-Path "$migrationsRoot/mssql" $_) -Raw }) -join "`n") + "`nCOMMIT;`nGO`n"
            Invoke-DockerCommand @('exec', '-i', 'cachedb-runner-mssql', '/opt/mssql-tools18/bin/sqlcmd', '-S', 'localhost', '-U', 'sa', '-P', 'CacheDbSnapshot123', '-d', 'cachedb_snapshot', '-C', '-b') $mssqlBatch
            if ($LASTEXITCODE -ne 0) { throw 'Failed to apply SQL Server V019..V019_7 migrations.' }

            $oracleBatch = "WHENEVER SQLERROR EXIT FAILURE`nSET DEFINE OFF`nSET SQLBLANKLINES ON`n" + (($sqlFiles | ForEach-Object { Get-Content -LiteralPath (Join-Path "$migrationsRoot/oracle" $_) -Raw }) -join "`n") + "`nEXIT SUCCESS;`n"
            Invoke-DockerCommand @('exec', '-i', 'cachedb-runner-oracle', 'sqlplus', '-S', 'cachedb/CacheDbOracle123@//localhost:1521/FREEPDB1') $oracleBatch
            if ($LASTEXITCODE -ne 0) { throw 'Failed to apply Oracle V019..V019_7 migrations.' }

            $oracleSampleSetup = @"
WHENEVER SQLERROR EXIT FAILURE
CREATE USER sample_it IDENTIFIED BY CacheDbOracle123 QUOTA UNLIMITED ON USERS;
GRANT CONNECT, RESOURCE, CREATE SESSION, CREATE TABLE, CREATE SEQUENCE TO sample_it;
CREATE USER sample_purge_it IDENTIFIED BY CacheDbOracle123 QUOTA UNLIMITED ON USERS;
GRANT CONNECT, RESOURCE, CREATE SESSION, CREATE TABLE, CREATE SEQUENCE TO sample_purge_it;
EXIT SUCCESS;
"@
            Invoke-DockerCommand @('exec', '-i', 'cachedb-runner-oracle', 'sqlplus', '-S', 'system/CacheDbOracle123@//localhost:1521/FREEPDB1') $oracleSampleSetup
            if ($LASTEXITCODE -ne 0) { throw 'Failed to create Oracle sample users.' }

            $env:CACHEDB_SNAPSHOT_MSSQL_URL = 'jdbc:sqlserver://127.0.0.1:14331;databaseName=cachedb_snapshot;encrypt=false;trustServerCertificate=true'
            $env:CACHEDB_SNAPSHOT_MSSQL_USER = 'sa'
            $env:CACHEDB_SNAPSHOT_MSSQL_PASSWORD = 'CacheDbSnapshot123'
            $env:CACHEDB_SNAPSHOT_ORACLE_URL = 'jdbc:oracle:thin:@//127.0.0.1:15211/FREEPDB1'
            $env:CACHEDB_SNAPSHOT_ORACLE_USER = 'cachedb'
            $env:CACHEDB_SNAPSHOT_ORACLE_PASSWORD = 'CacheDbOracle123'
            $env:CACHEDB_INITIAL_ORACLE_ADMIN_USER = 'system'
            $env:CACHEDB_IT_MSSQL_URL = 'jdbc:sqlserver://127.0.0.1:14331;databaseName=cachedb_snapshot;encrypt=false;trustServerCertificate=true'
            $env:CACHEDB_IT_MSSQL_USER = 'sa'
            $env:CACHEDB_IT_MSSQL_PASSWORD = 'CacheDbSnapshot123'
            $env:CACHEDB_IT_ORACLE_URL = 'jdbc:oracle:thin:@//127.0.0.1:15211/FREEPDB1'
            $env:CACHEDB_IT_ORACLE_USER = 'cachedb'
            $env:CACHEDB_IT_ORACLE_PASSWORD = 'CacheDbOracle123'
        }

        if (-not $SkipClusterPhase) {
            Write-Host '=== Phase 3: Running Live 3-Shard Redis Cluster Suite & Gate ==='
            & mvn -B -ntp @jfrArgs -pl cachedb-spring-boot-starter,cachedb-processor -am test `
                '-Dtest=RedisClusterOperationsTest,RedisCausalReadsTest,RedisReadCoalescingClusterTest,RedisReadPhysicalCapacityClusterTest,RedisServerTrackingClusterTest,NearCacheTrackingClusterWiringTest,RedisT4IndexBatchClusterTest,RedisStandaloneCountFacetPipelineRedisTest,RedisCompositeRangeClusterTest,RedisCompositeLong53Test,CacheDbCacheClusterRedisTest,RedisBulkDeleteClusterTest,EncryptedBulkDeleteClusterTest,CacheInitialProfileSafetyRedisTest,RedisCompositeSignatureTest,RedisNearCacheTest,CacheCausalContextTest,JdbcReorderingMetricsTest,ClusterNamespaceShardingTest,CacheRuntimeRoleTest,AtomicWriteBatchEnvelopeCleanTest,RedisAtomicWriteBatchTest,TypedSnapshotRepositoryTest,SnapshotPartitionCursorIsolationTest,SnapshotStreamingTest,SnapshotIndexDeltaRedisTest,JacksonFreeSnapshotTest,JacksonFreeSnapshotRedisTest,StreamingJsonCodecTest,JsonTokenWriterTest,InMemoryCacheRepositoryTest,JdbcPooledSequenceIdGeneratorTest' `
                '-Dsurefire.failIfNoSpecifiedTests=false' `
                '-Dcachedb.snapshot.redis=true' `
                '-Dcachedb.snapshot.redis.host=127.0.0.1' `
                '-Dcachedb.snapshot.redis.port=16383' `
                '-Dcachedb.snapshot.providers=true' `
                '-Dcachedb.initial.isolatedSql=true' `
                '-Dcachedb.redis.cluster=true'
            if ($LASTEXITCODE -ne 0) { throw 'Live Redis Cluster suite failed.' }
            & pwsh -NoProfile -File ./tools/ci/check-full-environment-tests.ps1 -ClusterOnly -SummaryPath target/cluster-environment-tests.md
            if ($LASTEXITCODE -ne 0) { throw 'Cluster environment gate failed.' }
            Assert-ZeroJfrPinning 'Phase 3 (Redis Cluster)'
        }

        $resumeArgs = if ($ResumeFromModule) { @('-rf', $ResumeFromModule) } else { @() }
        if ($Mode -eq 'RedisPostgres') {
            if (-not $SkipPhase4a) {
                Write-Host '=== Phase 4a: Running Full Reactor Standalone Redis + PostgreSQL + Integration + Production Suites ==='
                & mvn -B -ntp @jfrArgs @resumeArgs clean install `
                    '-Dcachedb.snapshot.redis=true' `
                    '-Dcachedb.initial.isolatedSql=true' `
                    '-Dcachedb.initial.native.provider=postgres' `
                    '-Dcachedb.snapshot.redis.host=127.0.0.1' `
                    '-Dcachedb.snapshot.redis.port=16383' `
                    '-Dcachedb.test.redis.uri=redis://127.0.0.1:16383' `
                    '-Dcachedb.test.redis.required=true'
                if ($LASTEXITCODE -ne 0) { throw 'RedisPostgres reactor Maven run failed.' }
                Assert-ZeroJfrPinning 'Phase 4a (Reactor Redis + PostgreSQL)'
            }

            if (-not $SkipPhase4b) {
                Write-Host '=== Phase 4b: Running PostgreSQL Isolated Initial & Bootstrap JFR Suites ==='
                & mvn -B -ntp @jfrArgs -pl cachedb-spring-boot-starter,cachedb-processor test `
                    '-Dtest=CacheInitialProfileSafetyRedisTest,GeneratedInitialNativeRedisTest,GeneratedInitialProtectedVirtualThreadRedisTest,GeneratedInitialSqlSandboxPostgresCleanupTest,KilledInitialParticipantRedisTest,CacheInitialAuthorityRedisTest,CacheInitialNativeAmbiguityRedisTest,CacheInitialNativeRecoveryRedisTest' `
                    '-Dsurefire.failIfNoSpecifiedTests=false' `
                    '-Dcachedb.snapshot.redis=true' `
                    '-Dcachedb.snapshot.providers=true' `
                    '-Dcachedb.initial.isolatedSql=true' `
                    '-Dcachedb.initial.native.provider=postgres' `
                    '-Dcachedb.snapshot.redis.host=127.0.0.1' `
                    '-Dcachedb.snapshot.redis.port=16383' `
                    '-Dcachedb.test.redis.uri=redis://127.0.0.1:16383' `
                    '-Dcachedb.test.redis.required=true'
                if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL isolated initial/bootstrap suites failed.' }
                Assert-ZeroJfrPinning 'Phase 4b (PostgreSQL Initial & Bootstrap)'
            }
        } else {
            Write-Host '=== Phase 4: Running Full Multi-Provider Reactor (Redis + PostgreSQL + MSSQL + Oracle) ==='
            & mvn -B -ntp @jfrArgs clean install `
                '-Dcachedb.snapshot.redis=true' `
                '-Dcachedb.snapshot.providers=true' `
                '-Dcachedb.initial.isolatedSql=true' `
                '-Dcachedb.initial.native.provider=postgres' `
                '-Dcachedb.snapshot.redis.host=127.0.0.1' `
                '-Dcachedb.snapshot.redis.port=16383' `
                '-Dcachedb.it.mssql.required=true' `
                '-Dcachedb.it.oracle.required=true' `
                '-Dcachedb.test.redis.uri=redis://127.0.0.1:16383' `
                '-Dcachedb.test.redis.required=true'
            if ($LASTEXITCODE -ne 0) { throw 'Full multi-provider Maven run failed.' }
            Assert-ZeroJfrPinning 'Phase 4 (Full Multi-Provider Reactor)'
        }

        Write-Host '=== Phase 5: Running Live OpenTelemetry Observation + Environment Gate + Sample External ITs ==='
        $version = (& mvn -B -ntp -q help:evaluate '-Dexpression=project.version' '-DforceStdout').Trim()
        & mvn -B -ntp -f tools/benchmarks/observation-otel/pom.xml test `
            "-Dcachedb.version=$version" `
            '-Dcachedb.snapshot.redis=true' `
            '-Dcachedb.snapshot.redis.port=16383' `
            '-Dcachedb.observation.postgres=true'
        if ($LASTEXITCODE -ne 0) { throw 'OpenTelemetry observation live suite failed.' }
        if ($Mode -eq 'Full') {
            & pwsh -NoProfile -File ./tools/ci/check-full-environment-tests.ps1
            if ($LASTEXITCODE -ne 0) { throw 'check-full-environment-tests gate failed.' }
        }

        Invoke-SampleExternalSuites `
            -SampleDir 'sample-cache-database-postgresql' `
            -MainJdbcUrl 'jdbc:postgresql://127.0.0.1:15435/cachedb_sample_it' `
            -PurgeJdbcUrl 'jdbc:postgresql://127.0.0.1:15435/cachedb_sample_purge_it' `
            -JdbcUser 'postgres' `
            -JdbcPassword 'LocalFixture_7p92_test'

        if ($Mode -eq 'Full') {
            Invoke-SampleExternalSuites `
                -SampleDir 'sample-cache-database-mssql' `
                -MainJdbcUrl 'jdbc:sqlserver://127.0.0.1:14331;databaseName=cachedb_sample_it;encrypt=false;trustServerCertificate=true' `
                -PurgeJdbcUrl 'jdbc:sqlserver://127.0.0.1:14331;databaseName=cachedb_sample_purge_it;encrypt=false;trustServerCertificate=true' `
                -JdbcUser 'sa' `
                -JdbcPassword 'CacheDbSnapshot123'

            Invoke-SampleExternalSuites `
                -SampleDir 'sample-cache-database-oracle' `
                -MainJdbcUrl 'jdbc:oracle:thin:@//127.0.0.1:15211/FREEPDB1' `
                -PurgeJdbcUrl 'jdbc:oracle:thin:@//127.0.0.1:15211/FREEPDB1' `
                -JdbcUser 'sample_it' `
                -JdbcPassword 'CacheDbOracle123' `
                -PurgeUser 'sample_purge_it'
        }

        if ($hasJfr) {
            Write-Host '=== Phase 6: Verifying JFR Pinning Controls ==='
            & pwsh -NoProfile -File ./tools/ci/test-virtual-thread-pinning.ps1 -EvidenceDirectory ./target/pinning-controls -JavaHome $env:JAVA_HOME
            if ($LASTEXITCODE -ne 0) { throw 'test-virtual-thread-pinning controls failed.' }
        }

        Write-Host "TESTS_PASSED ($Mode)"
    } finally {
        if (-not $KeepContainers) {
            foreach ($c in $containers) {
                Invoke-DockerCommand @('rm', '-f', $c) *> $null
            }
            $LASTEXITCODE = 0
        }
    }
} finally {
    if ($null -ne $wslKeepAlive -and -not $wslKeepAlive.HasExited) {
        $wslKeepAlive.Kill()
    }
    Pop-Location
}
