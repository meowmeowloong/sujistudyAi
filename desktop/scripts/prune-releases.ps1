[CmdletBinding()]
param(
    [string]$DistDir = '',
    [int]$KeepOldVersions = 3
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($DistDir)) {
    $DistDir = Join-Path (Split-Path -Parent $PSScriptRoot) 'dist'
}
if (-not (Test-Path -LiteralPath $DistDir -PathType Container)) {
    exit 0
}
if ($KeepOldVersions -lt 0) {
    $KeepOldVersions = 0
}

$pattern = 'Setup (?<ver>\d+(?:\.\d+)+)\.exe$'
$releases = @(
    Get-ChildItem -LiteralPath $DistDir -Filter '*SujiStudyAI Setup *.exe' -File |
        ForEach-Object {
            if ($_.Name -match $pattern) {
                [pscustomobject]@{
                    File = $_
                    Version = [version]$Matches['ver']
                }
            }
        } |
        Sort-Object -Property Version -Descending
)

$keepCount = 1 + $KeepOldVersions
$removed = 0
foreach ($item in @($releases | Select-Object -Skip $keepCount)) {
    $exePath = $item.File.FullName
    $blockmapPath = "$exePath.blockmap"
    Remove-Item -LiteralPath $exePath -Force -ErrorAction SilentlyContinue
    if (Test-Path -LiteralPath $blockmapPath -PathType Leaf) {
        Remove-Item -LiteralPath $blockmapPath -Force -ErrorAction SilentlyContinue
    }
    $removed++
}

if ($removed -gt 0) {
    Write-Host "[desktop] Pruned $removed old installer(s); keeping latest + $KeepOldVersions old version(s)."
}
