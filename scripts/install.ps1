<#
.SYNOPSIS
    Installs the standalone `jks.exe` binary on Windows without administrator rights.
.DESCRIPTION
    Downloads the requested GitHub Release zip and `checksums.txt`, verifies SHA-256,
    installs `jks.exe` and `SKILL.md` into `%LOCALAPPDATA%\Programs\jks`, and adds it
    to the current user's PATH.
.EXAMPLE
    .\install.ps1                  # Installs latest read-only default release
    .\install.ps1 -Version v0.3.0-all
#>
[CmdletBinding()]
param(
    [string]$Version = "latest",
    [switch]$All,
    [string]$Repo = "razvan-grq/jks-cli",
    [string]$InstallDir = (Join-Path $env:LOCALAPPDATA "Programs\jks")
)

$ErrorActionPreference = "Stop"

if ($Version -eq "latest") {
    $release = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/releases/latest" -Headers @{ "User-Agent" = "jks-installer" }
    $tag = $release.tag_name
    if ($All -and $tag -notlike "*-all") {
        $tag = "$tag-all"
    }
} else {
    $tag = if ($Version.StartsWith("v")) { $Version } else { "v$Version" }
    if ($All -and $tag -notlike "*-all") {
        $tag = "$tag-all"
    }
}

$archiveName = "jks-$tag-windows-x86_64.zip"
$baseUrl = "https://github.com/$Repo/releases/download/$tag"
$tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("jks-install-" + [System.Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tmpDir | Out-Null

try {
    $zipPath = Join-Path $tmpDir $archiveName
    $checksumsPath = Join-Path $tmpDir "checksums.txt"

    Write-Host "Downloading $archiveName ($tag)..."
    Invoke-WebRequest -Uri "$baseUrl/$archiveName" -OutFile $zipPath -UseBasicParsing
    Invoke-WebRequest -Uri "$baseUrl/checksums.txt" -OutFile $checksumsPath -UseBasicParsing

    $expectedLine = Get-Content $checksumsPath | Where-Object { $_ -match ([regex]::Escape($archiveName) + '$') } | Select-Object -First 1
    if (-not $expectedLine) {
        throw "Could not find checksum entry for $archiveName in checksums.txt"
    }
    $expectedHash = ($expectedLine.Trim() -split '\s+')[0].ToLowerInvariant()
    $actualHash = (Get-FileHash -Path $zipPath -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actualHash -ne $expectedHash) {
        throw "SHA-256 mismatch for ${archiveName}: expected $expectedHash, got $actualHash"
    }
    Write-Host "SHA-256 verified ($actualHash)."

    Expand-Archive -Path $zipPath -DestinationPath $tmpDir -Force
    $extractedDir = Join-Path $tmpDir "jks-$tag-windows-x86_64"
    New-Item -ItemType Directory -Path $InstallDir -Force | Out-Null
    Copy-Item -Path (Join-Path $extractedDir "jks.exe") -Destination (Join-Path $InstallDir "jks.exe") -Force
    foreach ($doc in @("SKILL.md", "README.md", "LICENSE")) {
        $src = Join-Path $extractedDir $doc
        if (Test-Path $src) {
            Copy-Item -Path $src -Destination (Join-Path $InstallDir $doc) -Force
        }
    }

    $userPath = [Environment]::GetEnvironmentVariable("Path", "User")
    $segments = if ($userPath) { $userPath.Split(';', [System.StringSplitOptions]::RemoveEmptyEntries) } else { @() }
    if ($segments -notcontains $InstallDir) {
        $newPath = ($segments + $InstallDir) -join ';'
        [Environment]::SetEnvironmentVariable("Path", $newPath, "User")
        Write-Host "Added $InstallDir to your User PATH (restart your terminal to pick it up)."
    }

    $ver = & (Join-Path $InstallDir "jks.exe") --version
    Write-Host "Installed: $ver -> $InstallDir\jks.exe"
    Write-Host "Optional PowerShell completion: add 'jks completion powershell | Out-String | Invoke-Expression' to `$PROFILE"
} finally {
    Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
}
