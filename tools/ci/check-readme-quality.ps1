param(
    [string]$SummaryPath = "target/readme-quality-summary.md"
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$summaryFullPath = Join-Path $repoRoot $SummaryPath
$summaryDirectory = Split-Path -Parent $summaryFullPath
$findings = [System.Collections.Generic.List[string]]::new()
[xml]$rootPom = Get-Content -LiteralPath (Join-Path $repoRoot "pom.xml")
$versionPattern = [regex]::Escape([string]$rootPom.project.version)

function Require-Text {
    param(
        [Parameter(Mandatory = $true)][string]$RelativePath,
        [Parameter(Mandatory = $true)][string[]]$Patterns
    )

    $path = Join-Path $repoRoot $RelativePath
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        $findings.Add("$RelativePath is missing")
        return
    }

    $content = Get-Content -LiteralPath $path -Raw
    foreach ($pattern in $Patterns) {
        if ($content -notmatch $pattern) {
            $findings.Add("$RelativePath is missing required contract: $pattern")
        }
    }
}

function Reject-Text {
    param(
        [Parameter(Mandatory = $true)][string]$RelativePath,
        [Parameter(Mandatory = $true)][string[]]$Patterns
    )

    $path = Join-Path $repoRoot $RelativePath
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        $findings.Add("$RelativePath is missing")
        return
    }

    $content = Get-Content -LiteralPath $path -Raw
    foreach ($pattern in $Patterns) {
        if ($content -match $pattern) {
            $findings.Add("$RelativePath contains forbidden internal/test clutter: $pattern")
        }
    }
}

Require-Text -RelativePath "README.md" -Patterns @(
    $versionPattern,
    '## Why CacheDB\?',
    '## 5-Minute Quick Start',
    '## Core Concepts',
    '## Key Features',
    '## Runnable Samples',
    '## Documentation',
    'cachedb-spring-boot-starter-postgres',
    'cachedb-spring-boot-starter-mssql',
    'cachedb-spring-boot-starter-oracle',
    'esasmer-dou\.github\.io/cache-database/maven2'
)

Require-Text -RelativePath "tr/README.md" -Patterns @(
    $versionPattern,
    '## Neden CacheDB\?',
    '## 5 Dakikada Spring Boot Kurulumu',
    '## Temel Kavramlar',
    '## Öne Çıkan Özellikler',
    '## Çalışan Örnek Uygulamalar',
    '## Dokümantasyon',
    'cachedb-spring-boot-starter-postgres',
    'cachedb-spring-boot-starter-mssql',
    'cachedb-spring-boot-starter-oracle',
    'esasmer-dou\.github\.io/cache-database/maven2'
)

Require-Text -RelativePath "cachedb-examples/README.md" -Patterns @(
    '## Choose the Right Starting Point',
    '## Quick Start: Spring Boot Load Demo',
    '## Migration Planner Walkthrough',
    '## Troubleshooting'
)

Require-Text -RelativePath "tr/cachedb-examples/README.md" -Patterns @(
    '## Doğru Başlangıç Noktasını Seçin',
    '## Hızlı Başlangıç: Spring Boot Yük Demosu',
    '## Geçiş Planlayıcı Akışı',
    '## Sorun Giderme'
)

Require-Text -RelativePath "cachedb-production-tests/README.md" -Patterns @(
    '## Scenario Overview',
    '## Running Scenarios Locally',
    '## Entity Write Semantics Covered'
)

Require-Text -RelativePath "tr/cachedb-production-tests/README.md" -Patterns @(
    '## Senaryo Özeti',
    '## Senaryoları Yerelde Çalıştırma',
    '## Kapsanan Yazma Semantikleri'
)

$samples = @(
    @{ Root = 'sample-cache-database-postgresql'; Provider = 'postgres'; Port = '8091'; Database = 'PostgreSQL' },
    @{ Root = 'sample-cache-database-mssql'; Provider = 'mssql'; Port = '8092'; Database = 'SQL Server' },
    @{ Root = 'sample-cache-database-oracle'; Provider = 'oracle'; Port = '8093'; Database = 'Oracle Database' }
)

foreach ($sample in $samples) {
    $root = [string]$sample.Root
    $provider = [string]$sample.Provider
    $port = [string]$sample.Port
    $database = [string]$sample.Database

    Require-Text -RelativePath "$root/docker-compose.roles.yml" -Patterns @(
        "target/$root-$versionPattern\.jar:/app/sample\.jar:ro"
    )

    Require-Text -RelativePath "$root/pom.xml" -Patterns @(
        '<repositories>',
        '<pluginRepositories>',
        '<id>cachedb-public</id>',
        'esasmer-dou\.github\.io/cache-database/maven2',
        '<artifactId>cachedb-maven-plugin</artifactId>'
    )

    Require-Text -RelativePath "$root/README.md" -Patterns @(
        "cachedb-spring-boot-starter-$provider",
        'SPRING_PROFILES_ACTIVE.*demo',
        "127\.0\.0\.1:$port",
        '## Quick Start',
        '## Maven Setup',
        '## Code Walkthrough',
        '## API & Feature Examples',
        '## Postman Collections',
        '## Configuration & Troubleshooting',
        '<pluginRepositories>',
        [regex]::Escape($database)
    )

    Require-Text -RelativePath "$root/README.tr.md" -Patterns @(
        "cachedb-spring-boot-starter-$provider",
        'SPRING_PROFILES_ACTIVE.*demo',
        "127\.0\.0\.1:$port",
        '## Hızlı Başlangıç',
        '## Maven Kurulumu',
        '## Kod Üzerinden Akış',
        '## API ve Özellik Örnekleri',
        '## Postman Koleksiyonları',
        '## Yapılandırma ve Sorun Giderme',
        '<pluginRepositories>',
        [regex]::Escape($database)
    )
}

$readmeFiles = @(
    'README.md',
    'tr/README.md',
    'cachedb-examples/README.md',
    'tr/cachedb-examples/README.md',
    'cachedb-production-tests/README.md',
    'tr/cachedb-production-tests/README.md',
    'sample-cache-database-postgresql/README.md',
    'sample-cache-database-postgresql/README.tr.md',
    'sample-cache-database-mssql/README.md',
    'sample-cache-database-mssql/README.tr.md',
    'sample-cache-database-oracle/README.md',
    'sample-cache-database-oracle/README.tr.md'
)

$forbiddenReadmeClutter = @(
    'BEGIN V019 PENDING COVERAGE',
    'SOURCE_IMPLEMENTED_RUNTIME_UNQUALIFIED',
    'PASS_BY_ACCEPTANCE_EXCEPTION',
    'FrameworkPackage != universalGA',
    'rawT4target',
    'P-SDK candidate',
    'EmaTech Kubernetes',
    'cachedb-ematech-control',
    'artifact-bound evidence',
    'pakete bağlı kanıt',
    'scripts/test-[a-z0-9-]+',
    'tools/ci/',
    'tools/release/',
    'ExternalIT',
    'ConfirmDisposableDemo',
    'auditApiCertification',
    'encryptionApiCertification',
    'rangeDataCertification',
    'cacheApiCertification'
)

$releaseNoteFiles = @(
    'CHANGELOG.md',
    'docs/release-history.md',
    'tr/docs/surum-gecmisi.md'
) + (
    Get-ChildItem -LiteralPath (Join-Path $repoRoot 'docs/releases') -Filter '*.md' |
        ForEach-Object { "docs/releases/$($_.Name)" }
) + (
    Get-ChildItem -LiteralPath (Join-Path $repoRoot 'tr/docs/releases') -Filter '*.md' |
        ForEach-Object { "tr/docs/releases/$($_.Name)" }
)

foreach ($readme in ($readmeFiles + $releaseNoteFiles)) {
    Reject-Text -RelativePath $readme -Patterns $forbiddenReadmeClutter
}

$publicEntryPoints = $readmeFiles + $releaseNoteFiles + @(
    'DOCUMENTATION_MAP.md',
    'tr/DOKUMAN_HARITASI.md'
)

$internalCadencePatterns = @(
    'framework-ux-[^\s\)]+',
    'ten[- ]iteration\s+(engineering\s+)?report',
    'on\s+iterasyonluk\s+(mühendislik\s+)?rapor',
    'framework\s+(UX\s+)?improvement\s+cycle',
    'framework\s+iyileştirme\s+döngüsü'
)

foreach ($entryPoint in $publicEntryPoints) {
    Reject-Text -RelativePath $entryPoint -Patterns $internalCadencePatterns
}

if (-not (Test-Path -LiteralPath $summaryDirectory)) {
    New-Item -ItemType Directory -Path $summaryDirectory -Force | Out-Null
}

$summary = @(
    '# README Quality Summary',
    '',
    "Findings: $($findings.Count)",
    ''
)
if ($findings.Count -eq 0) {
    $summary += '- root, module, and sample README contracts are clean and present'
} else {
    $summary += '## Findings'
    $summary += ''
    $summary += $findings | ForEach-Object { "- $_" }
}

Set-Content -LiteralPath $summaryFullPath -Value ($summary -join [Environment]::NewLine)

if ($findings.Count -gt 0) {
    $findings | ForEach-Object { Write-Host $_ }
    throw "README quality validation failed."
}

Write-Host "README quality validation passed."
Write-Host "Summary written to $summaryFullPath"
