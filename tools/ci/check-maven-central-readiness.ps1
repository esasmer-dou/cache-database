param(
    [string]$SummaryPath = "target/maven-central-readiness-summary.md"
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

$repoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$summaryFullPath = Join-Path $repoRoot $SummaryPath
$summaryDir = Split-Path -Parent $summaryFullPath

$publicModules = @(
    "cachedb-annotations",
    "cachedb-processor",
    "cachedb-core",
    "cachedb-json",
    "cachedb-storage-redis",
    "cachedb-storage-jdbc",
    "cachedb-storage-postgres",
    "cachedb-storage-mssql",
    "cachedb-storage-oracle",
    "cachedb-starter",
    "cachedb-spring-boot-starter",
    "cachedb-reactor",
    "cachedb-spring-data",
    "cachedb-spring-boot-starter-postgres",
    "cachedb-spring-boot-starter-mssql",
    "cachedb-spring-boot-starter-oracle",
    "cachedb-spring-boot-starter-admin",
    "cachedb-spring-boot-test",
    "cachedb-bom",
    "cachedb-maven-plugin",
    "cachedb-migration-recipes",
    "cachedb-examples"
)

$internalExcludedModules = @(
    "cachedb-integration-tests",
    "cachedb-production-tests"
)

$findings = New-Object System.Collections.Generic.List[string]

[xml]$rootPom = Get-Content -LiteralPath (Join-Path $repoRoot "pom.xml") -Raw
$rootProject = $rootPom.project
$rootVersion = [string]$rootProject.version

foreach ($field in @("groupId", "artifactId", "version", "name", "description", "url")) {
    if ([string]::IsNullOrWhiteSpace([string]$rootProject.$field)) {
        $findings.Add("Root pom.xml is missing required Maven Central metadata element <$field>.")
    }
}
if ($null -eq $rootProject.licenses -or @($rootProject.licenses.license).Count -lt 1) {
    $findings.Add("Root pom.xml is missing <licenses>.")
}
if ($null -eq $rootProject.developers -or @($rootProject.developers.developer).Count -lt 1) {
    $findings.Add("Root pom.xml is missing <developers>.")
}
if ($null -eq $rootProject.scm -or [string]::IsNullOrWhiteSpace([string]$rootProject.scm.url) -or [string]::IsNullOrWhiteSpace([string]$rootProject.scm.connection)) {
    $findings.Add("Root pom.xml is missing complete <scm> coordinates.")
}

$ossProfile = @($rootProject.profiles.profile) | Where-Object { $_.id -eq "oss-release" } | Select-Object -First 1
if ($null -eq $ossProfile) {
    $findings.Add("Root pom.xml is missing the oss-release profile.")
} else {
    $pluginArtifacts = @($ossProfile.build.plugins.plugin | ForEach-Object { [string]$_.artifactId })
    foreach ($requiredPlugin in @("maven-source-plugin", "maven-javadoc-plugin", "maven-gpg-plugin", "central-publishing-maven-plugin")) {
        if ($pluginArtifacts -notcontains $requiredPlugin) {
            $findings.Add("Root pom.xml oss-release profile is missing plugin '$requiredPlugin'.")
        }
    }
}

foreach ($module in $publicModules) {
    $pomPath = Join-Path $repoRoot "$module\pom.xml"
    if (-not (Test-Path -LiteralPath $pomPath -PathType Leaf)) {
        $findings.Add("Missing public module POM: $module/pom.xml")
        continue
    }
    [xml]$pom = Get-Content -LiteralPath $pomPath -Raw
    $proj = $pom.project
    if ([string]::IsNullOrWhiteSpace([string]$proj.name)) {
        $findings.Add("$module/pom.xml is missing <name>.")
    }
    if ([string]::IsNullOrWhiteSpace([string]$proj.description)) {
        $findings.Add("$module/pom.xml is missing <description> (required by Maven Central Portal).")
    }
    if ([string]$proj.parent.version -cne $rootVersion) {
        $findings.Add("$module/pom.xml parent version '$($proj.parent.version)' does not match root '$rootVersion'.")
    }
    $rawPom = Get-Content -LiteralPath $pomPath -Raw
    if ($rootVersion -notmatch '-SNAPSHOT$' -and $rawPom -match '<version>[^<]*-SNAPSHOT</version>') {
        $findings.Add("$module/pom.xml references a SNAPSHOT dependency in a release POM.")
    }
}

foreach ($internal in $internalExcludedModules) {
    $pomPath = Join-Path $repoRoot "$internal\pom.xml"
    if (-not (Test-Path -LiteralPath $pomPath -PathType Leaf)) {
        continue
    }
    $rawPom = Get-Content -LiteralPath $pomPath -Raw
    if ($rawPom -notmatch '<maven\.deploy\.skip>true</maven\.deploy\.skip>' -or $rawPom -notmatch '<skipPublishing>true</skipPublishing>') {
        $findings.Add("Internal test module $internal/pom.xml must set both <maven.deploy.skip>true</maven.deploy.skip> and <skipPublishing>true</skipPublishing>.")
    }
}

$workflowPath = Join-Path $repoRoot ".github\workflows\maven-central-publish.yml"
if (-not (Test-Path -LiteralPath $workflowPath -PathType Leaf)) {
    $findings.Add("Missing .github/workflows/maven-central-publish.yml workflow.")
} else {
    $wfRaw = Get-Content -LiteralPath $workflowPath -Raw
    foreach ($secretName in @("CENTRAL_USERNAME", "CENTRAL_PASSWORD", "GPG_PRIVATE_KEY", "GPG_PASSPHRASE")) {
        if ($wfRaw -notmatch [regex]::Escape("secrets.$secretName")) {
            $findings.Add("maven-central-publish.yml does not wire required secret '$secretName'.")
        }
    }
}

if (-not (Test-Path -LiteralPath $summaryDir)) {
    New-Item -ItemType Directory -Path $summaryDir -Force | Out-Null
}

$summary = @(
    "# Maven Central Readiness Summary",
    "",
    "- Root coordinates: ``$($rootProject.groupId):$($rootProject.artifactId):$rootVersion``",
    "- Public publishable POMs checked: $($publicModules.Count + 1) (parent + BOM + $($publicModules.Count - 1) public modules)",
    "- Internal test modules excluded from publishing: $($internalExcludedModules -join ', ')",
    "- Findings: $($findings.Count)",
    ""
)
if ($findings.Count -eq 0) {
    $summary += "- All Maven Central Portal POM metadata, oss-release plugin, SNAPSHOT-free, and workflow checks passed."
} else {
    $summary += "## Findings"
    $summary += ""
    foreach ($f in $findings) {
        $summary += "- $f"
    }
}
Set-Content -LiteralPath $summaryFullPath -Value ($summary -join [Environment]::NewLine) -Encoding utf8NoBOM

if ($findings.Count -gt 0) {
    foreach ($f in $findings) {
        Write-Host "[FAIL] $f"
    }
    throw "Maven Central readiness check failed with $($findings.Count) finding(s)."
}

Write-Host "Maven Central readiness validation passed ($($publicModules.Count + 1) public POMs + $($internalExcludedModules.Count) internal exclusions)."
Write-Host "Summary written to $summaryFullPath"
