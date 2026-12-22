<#
.SYNOPSIS
    Installs the standalone `jnks.exe` binary on Windows without administrator rights.
.DESCRIPTION
    Downloads the requested GitHub Release zip and `checksums.txt`, verifies SHA-256,
    installs `jnks.exe` and `SKILL.md` into `%LOCALAPPDATA%\Programs\jnks`, and adds it
    to the current user's PATH.
.EXAMPLE
    .\install.ps1                  # Installs latest read-only default release
    .\install.ps1 -Version v0.3.0-all
#>
[CmdletBinding()]
param(
    [string]$Version = $(if ($env:JNKS_VERSION) { $env:JNKS_VERSION } else { "latest" }),
    [switch]$All,
    [string]$Repo = $(if ($env:JNKS_REPO) { $env:JNKS_REPO } else { "razvan-grq/jnks-cli" }),
    [string]$InstallDir = $(if ($env:JNKS_INSTALL_DIR) { $env:JNKS_INSTALL_DIR } else { Join-Path $env:LOCALAPPDATA "Programs\jnks" })
)

$ErrorActionPreference = "Stop"
if (-not $All -and $env:JNKS_EDITION -eq "all") {
    $All = $true
}

# Ensure TLS 1.2 is enabled on Windows PowerShell 5.1 (GitHub rejects TLS 1.0/1.1).
[Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12

function Resolve-LatestReleaseTag {
    param([string]$Repository)
    # Prefer the non-API /releases/latest redirect (avoids GitHub's 60 req/hr unauthenticated API limit behind shared NATs).
    try {
        $req = [System.Net.HttpWebRequest]::Create("https://github.com/$Repository/releases/latest")
        $req.Method = "HEAD"
        $req.AllowAutoRedirect = $false
        $req.UserAgent = "jnks-installer"
        $resp = $null
        $location = $null
        try {
            $resp = $req.GetResponse()
            $location = $resp.Headers["Location"]
        } catch [System.Net.WebException] {
            $errResp = $_.Exception.Response
            if ($null -ne $errResp) {
                $location = $errResp.Headers["Location"]
                $errResp.Close()
            }
        } finally {
            if ($null -ne $resp) { $resp.Close() }
        }
        if ($location -match '/releases/tag/([^/?#]+)') {
            return $Matches[1]
        }
    } catch {
        # Fall back to GitHub REST API below if redirect probe is unavailable.
    }
    $release = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repository/releases/latest" -Headers @{ "User-Agent" = "jnks-installer" }
    return $release.tag_name
}

if ($Version -eq "latest") {
    $tag = Resolve-LatestReleaseTag -Repository $Repo
    if (-not $tag) {
        throw "Could not determine latest release tag from GitHub"
    }
    if ($All -and $tag -notlike "*-all") {
        $tag = "$tag-all"
    }
} else {
    $tag = if ($Version.StartsWith("v")) { $Version } else { "v$Version" }
    if ($All -and $tag -notlike "*-all") {
        $tag = "$tag-all"
    }
}

# Releases before 0.7.0 were published as `jks` and need the installer from their own tag.
if ($tag -match '^v0\.[0-6]\.') {
    throw "$tag was released under the former name jks. Install it with: & ([scriptblock]::Create((irm https://raw.githubusercontent.com/$Repo/$tag/scripts/install.ps1))) -Version $tag"
}

$archiveName = "jnks-$tag-windows-x86_64.zip"
$baseUrl = "https://github.com/$Repo/releases/download/$tag"
$tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("jnks-install-" + [System.Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tmpDir | Out-Null

try {
    $zipPath = Join-Path $tmpDir $archiveName
    $checksumsPath = Join-Path $tmpDir "checksums.txt"

    Write-Host "Downloading $archiveName ($tag)..."
    $headers = @{ "User-Agent" = "jnks-installer" }
    Invoke-WebRequest -Uri "$baseUrl/$archiveName" -OutFile $zipPath -Headers $headers -UseBasicParsing
    Invoke-WebRequest -Uri "$baseUrl/checksums.txt" -OutFile $checksumsPath -Headers $headers -UseBasicParsing

    $checksumPattern = '^[0-9a-fA-F]{64}\s+\*?' + [regex]::Escape($archiveName) + '\s*$'
    $expectedLine = Get-Content -LiteralPath $checksumsPath | Where-Object { $_ -match $checksumPattern } | Select-Object -First 1
    if (-not $expectedLine) {
        throw "Could not find checksum entry for $archiveName in checksums.txt"
    }
    $expectedHash = ($expectedLine.Trim() -split '\s+')[0].ToLowerInvariant()
    $actualHash = (Get-FileHash -LiteralPath $zipPath -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actualHash -ne $expectedHash) {
        throw "SHA-256 mismatch for ${archiveName}: expected $expectedHash, got $actualHash"
    }
    Write-Host "SHA-256 verified ($actualHash)."

    Expand-Archive -LiteralPath $zipPath -DestinationPath $tmpDir -Force
    $extractedDir = Join-Path $tmpDir "jnks-$tag-windows-x86_64"
    New-Item -ItemType Directory -Path $InstallDir -Force | Out-Null
    $targetExe = Join-Path $InstallDir "jnks.exe"
    try {
        Copy-Item -LiteralPath (Join-Path $extractedDir "jnks.exe") -Destination $targetExe -Force
    } catch {
        throw "Could not overwrite '$targetExe'. Close any running jnks.exe processes and retry: $($_.Exception.Message)"
    }
    foreach ($doc in @("SKILL.md", "README.md", "LICENSE", "jnks-logo.png")) {
        $src = Join-Path $extractedDir $doc
        if (Test-Path -LiteralPath $src) {
            Copy-Item -LiteralPath $src -Destination (Join-Path $InstallDir $doc) -Force
        }
    }

    # Preserve REG_EXPAND_SZ in HKCU\Environment\Path so variables like %USERPROFILE% are not flattened.
    $normalizedInstallDir = [System.IO.Path]::GetFullPath($InstallDir).TrimEnd('\')
    $envKey = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey("Environment", $true)
    if ($null -eq $envKey) {
        Write-Warning "Could not open HKCU\Environment; add '$InstallDir' to your User PATH manually."
    } else {
        try {
            $rawUserPath = $envKey.GetValue("Path", "", [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames)
            $segments = if ($rawUserPath) { $rawUserPath.Split(';', [System.StringSplitOptions]::RemoveEmptyEntries) } else { @() }
            $alreadyPresent = $false
            foreach ($seg in $segments) {
                $expanded = [System.Environment]::ExpandEnvironmentVariables($seg).TrimEnd('\')
                if ($expanded -ieq $normalizedInstallDir) {
                    $alreadyPresent = $true
                    break
                }
            }
            if (-not $alreadyPresent) {
                $newPath = ($segments + $normalizedInstallDir) -join ';'
                $envKey.SetValue("Path", $newPath, [Microsoft.Win32.RegistryValueKind]::ExpandString)
                Write-Host "Added $normalizedInstallDir to your User PATH (restart existing terminals to pick it up)."
            }
        } finally {
            $envKey.Close()
        }
    }
    $rawSessionPath = if ($env:Path) { $env:Path } else { "" }
    $sessionSegments =
        $rawSessionPath.Split(';', [System.StringSplitOptions]::RemoveEmptyEntries) |
            ForEach-Object { [System.Environment]::ExpandEnvironmentVariables($_.Trim('"')).TrimEnd('\') }
    if ($sessionSegments -notcontains $normalizedInstallDir) {
        $env:Path = if ($rawSessionPath) { "$normalizedInstallDir;$rawSessionPath" } else { $normalizedInstallDir }
    }

    $installedExe = Join-Path $InstallDir "jnks.exe"
    $ver = & $installedExe --version
    if ($LASTEXITCODE -ne 0) {
        throw "Installed binary '$installedExe' failed to start (exit $LASTEXITCODE). If missing runtime DLLs, install the Microsoft Visual C++ Redistributable (x64)."
    }
    Write-Host "Installed: $ver -> $installedExe"
    $installedSkill = Join-Path $InstallDir "SKILL.md"
    if (Test-Path -LiteralPath $installedSkill) {
        Write-Host "Using an AI agent? Copy $installedSkill into its skills folder so it uses jnks safely."
    }
    $formerDir = Join-Path $env:LOCALAPPDATA "Programs\jks"
    if (Test-Path -LiteralPath (Join-Path $formerDir "jks.exe")) {
        Write-Host "The former jks command is still in $formerDir; delete that folder once you no longer need it."
    }
    Write-Host "Optional PowerShell completion: add 'jnks completion powershell | Out-String | Invoke-Expression' to `$PROFILE"
} finally {
    Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
}
