[CmdletBinding(SupportsShouldProcess = $true, ConfirmImpact = 'Medium')]
param(
    [switch]$Apply
)

$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Split-Path -Parent $PSScriptRoot)).TrimEnd('\', '/')
$boundary = $root + [IO.Path]::DirectorySeparatorChar

if (!(Test-Path -LiteralPath (Join-Path $root 'pom.xml') -PathType Leaf) -or
    !(Test-Path -LiteralPath (Join-Path $root 'cachedb-core\src') -PathType Container) -or
    !(Test-Path -LiteralPath (Join-Path $root '.git'))) {
    throw 'Run this script from the scripts directory of the CacheDB checkout.'
}

$gitCommand = Get-Command git -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
if ($gitCommand) {
    $git = $gitCommand.Source
} elseif (Test-Path -LiteralPath 'C:\Program Files\Git\cmd\git.exe') {
    $git = 'C:\Program Files\Git\cmd\git.exe'
} else {
    throw 'Git is required to protect tracked files. Nothing was deleted.'
}

# Only known disposable locations; never delete .codex, tools, or output wholesale.
$relativePaths = @(
    '.codex\diagnostics'
    '.codex\distribution-packaging'
    '.codex\evidence'
    '.codex\sample-docs-20261114\samples.tgz'
    'tools\tmp'
    'tools\benchmarks\inmemory\target'
    'tools\benchmarks\redis\target'
    '.playwright-cli'
    'output\playwright'
    '%SystemDrive%'
    'temp'
    'target'
)
$relativePaths += @(Get-ChildItem -LiteralPath $root -Directory -Force |
    Where-Object { $_.Name -match '^(cachedb-|sample-cache-database-)' } |
    ForEach-Object { $_.Name + '\target' })
$relativePaths += @(Get-ChildItem -LiteralPath $root -File -Filter 'v013-*.log' |
    ForEach-Object { $_.Name })

$targets = @()
foreach ($relative in ($relativePaths | Sort-Object -Unique)) {
    $path = [IO.Path]::GetFullPath((Join-Path $root $relative))
    if (!$path.StartsWith($boundary, [StringComparison]::OrdinalIgnoreCase)) {
        throw "Cleanup path escapes the checkout: $path"
    }
    if (!(Test-Path -LiteralPath $path)) { continue }

    # Reject junctions/symlinks in the target and every parent, including the root.
    $cursor = $path
    while ($true) {
        $item = Get-Item -LiteralPath $cursor -Force
        if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Symbolic link or junction rejected: $cursor"
        }
        if ($cursor.Equals($root, [StringComparison]::OrdinalIgnoreCase)) { break }
        $cursor = [IO.Path]::GetDirectoryName($cursor)
    }

    $targets += [PSCustomObject]@{ Relative = $relative; Path = $path; Bytes = 0L; Files = 0L }
}

if ($targets.Count -eq 0) {
    Write-Host 'No known temporary artifacts remain.'
    return
}

$pathspecs = @($targets | ForEach-Object { ':(literal)' + $_.Relative.Replace('\', '/') })
$tracked = @(& $git -C $root -c core.quotepath=false ls-files --cached -- @pathspecs)
if ($LASTEXITCODE -ne 0) { throw 'Git safety check failed. Nothing was deleted.' }
if ($tracked.Count -gt 0) {
    throw ('Tracked files found inside cleanup targets. Nothing was deleted: ' + ($tracked -join ', '))
}

# Inspect all candidates before deleting anything; do not follow reparse points.
foreach ($target in $targets) {
    $item = Get-Item -LiteralPath $target.Path -Force
    if (!$item.PSIsContainer) {
        $target.Bytes = $item.Length
        $target.Files = 1L
        continue
    }
    Get-ChildItem -LiteralPath $target.Path -Recurse -Force | ForEach-Object {
        if (($_.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Symbolic link or junction inside cleanup target: $($_.FullName)"
        }
        if (!$_.PSIsContainer) {
            $target.Bytes += $_.Length
            $target.Files++
        }
    }
}

$targets | Sort-Object Bytes -Descending |
    Select-Object @{Name = 'Path'; Expression = { $_.Relative }}, Files,
        @{Name = 'MiB'; Expression = { [Math]::Round($_.Bytes / 1MB, 2) }} |
    Format-Table -AutoSize
$totalBytes = ($targets | Measure-Object -Property Bytes -Sum).Sum
Write-Host ('Estimated reclaimable space: {0:N2} GiB' -f ($totalBytes / 1GB))
Write-Host 'Protected: source, docs, .git, memories, dist releases, PDF deliverables, latest sample test reports.'

if (!$Apply) {
    Write-Host 'PREVIEW ONLY. To delete the listed artifacts, run this script again with -Apply.'
    return
}

$failures = @()
$removed = 0
foreach ($target in $targets) {
    if ($PSCmdlet.ShouldProcess($target.Path, 'Delete temporary artifacts')) {
        try {
            Remove-Item -LiteralPath $target.Path -Recurse -Force -ErrorAction Stop
            $removed++
            Write-Host ('Removed: ' + $target.Relative)
        } catch {
            $failures += $target.Relative
            Write-Warning ('Could not fully remove {0}: {1}' -f $target.Relative, $_.Exception.Message)
        }
    }
}
Write-Host ('Removed targets: {0}; failed targets: {1}.' -f $removed, $failures.Count)
if ($failures.Count -gt 0) {
    throw 'Some artifacts could not be removed. Close processes using them, then rerun the script.'
}
