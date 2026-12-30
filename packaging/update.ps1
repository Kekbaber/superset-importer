$ErrorActionPreference = 'Stop'

$Check = $false
$NoRestart = $false
$File = $null

function Show-Usage {
    Write-Host @'
Usage: update.cmd [options]
       update.ps1 [options]

Options:
  --check, -Check          Check whether a newer release exists; do not download or change anything
  --file, -File <path>     Update from a local .zip archive (a <path>.sha256 sidecar is required);
                           GitHub is not contacted
  --no-restart, -NoRestart Do not start SupersetImporter after a successful update
  -h, --help, -Help        Show this help

Environment:
  UPDATE_REPO              GitHub repository (default: Kekbaber/superset-importer)
  GITHUB_TOKEN             Optional token for GitHub API requests (e.g. rate limits/private repos)

The application must be stopped before updating. The data\ folder is never modified.
'@
}

$argIndex = 0
while ($argIndex -lt $args.Count) {
    $arg = [string]$args[$argIndex]
    if ($arg -match '^(--check|-Check)$') {
        $Check = $true
        $argIndex++
    } elseif ($arg -match '^(--no-restart|-NoRestart)$') {
        $NoRestart = $true
        $argIndex++
    } elseif ($arg -match '^(--file|-File)$') {
        if ($argIndex + 1 -ge $args.Count) {
            Write-Host 'ERROR: --file/-File requires a path argument.' -ForegroundColor Red
            exit 2
        }
        $File = [string]$args[$argIndex + 1]
        $argIndex += 2
    } elseif ($arg -match '^(--file|-File)=(.*)$') {
        $File = $Matches[2]
        $argIndex++
    } elseif ($arg -match '^(--help|-h|-Help|/\?)$') {
        Show-Usage
        exit 0
    } else {
        Write-Host "ERROR: unknown argument: $arg" -ForegroundColor Red
        Show-Usage
        exit 2
    }
}

if ($Check -and $File) {
    Write-Host 'ERROR: --check/-Check cannot be combined with --file/-File.' -ForegroundColor Red
    exit 2
}

$AppDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$Repo = if ($env:UPDATE_REPO) { $env:UPDATE_REPO } else { 'Kekbaber/superset-importer' }
$script:TempDir = $null

try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
} catch {
    # Ignore on newer PowerShell versions where this is not required.
}

function Remove-TempDir {
    if ($script:TempDir -and (Test-Path -LiteralPath $script:TempDir)) {
        Remove-Item -LiteralPath $script:TempDir -Recurse -Force -ErrorAction SilentlyContinue
    }
    $script:TempDir = $null
}

function Fail([string]$Message) {
    Write-Host "ERROR: $Message" -ForegroundColor Red
    Remove-TempDir
    exit 1
}

function New-TempDir {
    $path = Join-Path ([System.IO.Path]::GetTempPath()) ('superset-update-' + [Guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $path -Force | Out-Null
    $script:TempDir = $path
    return $path
}

function Get-GitHubHeaders {
    $headers = @{
        'User-Agent' = 'SupersetImporter-Updater'
        'Accept'     = 'application/vnd.github+json'
    }
    if ($env:GITHUB_TOKEN) {
        $headers['Authorization'] = "Bearer $($env:GITHUB_TOKEN)"
    }
    return $headers
}

function Normalize-Version([string]$Value) {
    if (-not $Value) { return '' }
    $v = $Value.Trim()
    $v = $v -replace '^[vV]', ''
    $v = $v -replace '[-+].*$', ''
    return $v
}

function ConvertTo-VersionComponent([string]$Value) {
    if ($Value -match '^(\d+)') {
        $parsed = 0
        if ([int]::TryParse($Matches[1], [ref]$parsed)) { return $parsed }
    }
    return 0
}

function Compare-Version([string]$Left, [string]$Right) {
    $a = (Normalize-Version $Left).Split('.')
    $b = (Normalize-Version $Right).Split('.')
    $count = [Math]::Max($a.Length, $b.Length)
    for ($i = 0; $i -lt $count; $i++) {
        $x = if ($i -lt $a.Length) { ConvertTo-VersionComponent $a[$i] } else { 0 }
        $y = if ($i -lt $b.Length) { ConvertTo-VersionComponent $b[$i] } else { 0 }
        if ($x -gt $y) { return 1 }
        if ($x -lt $y) { return -1 }
    }
    return 0
}

function Assert-NotRunning {
    $running = Get-Process -Name 'SupersetImporter' -ErrorAction SilentlyContinue
    if ($running) {
        Fail 'SupersetImporter is running. Close the application and run the update again.'
    }
}

function Remove-ProgramFiles([string]$Root) {
    Get-ChildItem -LiteralPath $Root -Force | Where-Object { $_.Name -ne 'data' } | ForEach-Object {
        Remove-Item -LiteralPath $_.FullName -Recurse -Force
    }
}

function Copy-ProgramFiles([string]$SourceRoot, [string]$TargetRoot) {
    Get-ChildItem -LiteralPath $SourceRoot -Force | Where-Object { $_.Name -ne 'data' } | ForEach-Object {
        Copy-Item -LiteralPath $_.FullName -Destination $TargetRoot -Recurse -Force
    }
}

$versionFile = Join-Path $AppDir 'VERSION'
if (-not (Test-Path -LiteralPath $versionFile -PathType Leaf)) {
    Fail "VERSION file not found next to update.ps1: $versionFile"
}
$currentVersion = (Get-Content -LiteralPath $versionFile -Raw).Trim()
if (-not $currentVersion) {
    Fail "VERSION file is empty: $versionFile"
}

$archivePath = $null
$archiveName = $null
$shaPath = $null
$newVersion = $currentVersion

if ($File) {
    if ($Check) {
        Fail '-Check cannot be combined with -File.'
    }
    if (-not (Test-Path -LiteralPath $File -PathType Leaf)) {
        Fail "Archive not found: $File"
    }
    $archivePath = (Resolve-Path -LiteralPath $File).Path
    $archiveName = Split-Path -Leaf $archivePath
    $shaPath = "$archivePath.sha256"
    if (-not (Test-Path -LiteralPath $shaPath -PathType Leaf)) {
        Fail "Checksum file not found: $shaPath (expected next to the archive)"
    }
} else {
    $tempDir = New-TempDir
    $headers = Get-GitHubHeaders
    $apiUrl = "https://api.github.com/repos/$Repo/releases/latest"
    try {
        $release = Invoke-RestMethod -Uri $apiUrl -Headers $headers -UseBasicParsing
    } catch {
        Fail "Failed to query the latest GitHub release for $Repo`: $($_.Exception.Message)"
    }

    $tag = [string]$release.tag_name
    if (-not $tag) {
        Fail "Could not determine the latest release tag for $Repo"
    }
    $latestVersion = Normalize-Version $tag
    if (-not $latestVersion) {
        Fail "Could not parse latest version from release tag: $tag"
    }

    if ((Compare-Version $latestVersion $currentVersion) -le 0) {
        Write-Host "No update required: current version $currentVersion, latest version $latestVersion."
        Remove-TempDir
        exit 0
    }

    $assetName = "SupersetImporter-$latestVersion-windows-x64.zip"
    $asset = $release.assets | Where-Object { $_.name -eq $assetName } | Select-Object -First 1
    if (-not $asset) {
        Fail "Release $tag does not contain asset $assetName"
    }
    $assetUrl = [string]$asset.browser_download_url

    if ($Check) {
        Write-Host "Update available: $currentVersion -> $latestVersion ($assetName)"
        Remove-TempDir
        exit 0
    }

    Assert-NotRunning

    $archiveName = $assetName
    $archivePath = Join-Path $tempDir $assetName
    $shaPath = "$archivePath.sha256"
    try {
        Invoke-WebRequest -Uri $assetUrl -OutFile $archivePath -Headers $headers -UseBasicParsing
        Invoke-WebRequest -Uri "$assetUrl.sha256" -OutFile $shaPath -Headers $headers -UseBasicParsing
    } catch {
        Fail "Failed to download update files from GitHub: $($_.Exception.Message)"
    }
}

# Local archive path also needs the running check.
if ($File) {
    Assert-NotRunning
}

$shaLine = Get-Content -LiteralPath $shaPath | Where-Object { $_.Trim() -ne '' } | Select-Object -First 1
if (-not $shaLine) {
    Fail "Checksum file is empty: $shaPath"
}
$expectedHash = ($shaLine.Trim() -split '\s+')[0]
if ($expectedHash -notmatch '^[0-9a-fA-F]{64}$') {
    Fail "Invalid SHA-256 checksum file: $shaPath"
}
$expectedHash = $expectedHash.ToLowerInvariant()
$actualHash = (Get-FileHash -LiteralPath $archivePath -Algorithm SHA256).Hash.ToLowerInvariant()
if ($actualHash -ne $expectedHash) {
    Fail "SHA-256 mismatch for $archiveName`: expected $expectedHash, got $actualHash"
}

if (-not $script:TempDir) {
    $null = New-TempDir
}
$extractDir = Join-Path $script:TempDir 'extract'
New-Item -ItemType Directory -Path $extractDir -Force | Out-Null
try {
    Expand-Archive -LiteralPath $archivePath -DestinationPath $extractDir -Force
} catch {
    Fail "Failed to extract archive $archiveName`: $($_.Exception.Message)"
}

$newRoot = Join-Path $extractDir 'SupersetImporter'
if (-not (Test-Path -LiteralPath (Join-Path $newRoot 'SupersetImporter.exe') -PathType Leaf)) {
    Fail "Archive does not contain SupersetImporter\SupersetImporter.exe: $archiveName"
}
$newVersionFile = Join-Path $newRoot 'VERSION'
if (Test-Path -LiteralPath $newVersionFile -PathType Leaf) {
    $candidateVersion = (Get-Content -LiteralPath $newVersionFile -Raw).Trim()
    if ($candidateVersion) { $newVersion = $candidateVersion }
}

$parentDir = Split-Path -Parent $AppDir
$timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$backupDir = Join-Path $parentDir "backup-$currentVersion-$timestamp"
if (Test-Path -LiteralPath $backupDir) {
    $backupDir = "$backupDir-$(Get-Random)"
}
New-Item -ItemType Directory -Path $backupDir -Force | Out-Null
try {
    Copy-ProgramFiles -SourceRoot $AppDir -TargetRoot $backupDir
} catch {
    Remove-Item -LiteralPath $backupDir -Recurse -Force -ErrorAction SilentlyContinue
    Fail "Failed to create backup in $backupDir`: $($_.Exception.Message)"
}

$replaceError = $null
try {
    Remove-ProgramFiles -Root $AppDir
    Copy-ProgramFiles -SourceRoot $newRoot -TargetRoot $AppDir
} catch {
    $replaceError = $_.Exception.Message
}

if ($replaceError) {
    Write-Host "ERROR: Failed to install update: $replaceError" -ForegroundColor Red
    Write-Host "Rolling back from $backupDir ..." -ForegroundColor Yellow
    $rollbackError = $null
    try {
        Remove-ProgramFiles -Root $AppDir
        Copy-ProgramFiles -SourceRoot $backupDir -TargetRoot $AppDir
    } catch {
        $rollbackError = $_.Exception.Message
    }
    if ($rollbackError) {
        Fail "Rollback failed: $rollbackError. Backup is kept at $backupDir"
    }
    Fail "Update failed and was rolled back to version $currentVersion."
}

# Keep only the latest backup.
Get-ChildItem -LiteralPath $parentDir -Directory -Force -ErrorAction SilentlyContinue |
    Where-Object {
        $_.FullName -ne $backupDir -and $_.Name -match '^backup-.+-\d{8}-\d{6}(-\d+)?$'
    } |
    ForEach-Object {
        Remove-Item -LiteralPath $_.FullName -Recurse -Force -ErrorAction SilentlyContinue
    }

Remove-TempDir

Write-Host "Update complete: $currentVersion -> $newVersion"
Write-Host "Backup kept at: $backupDir"
Write-Host "Data folder was not modified: $(Join-Path $AppDir 'data')"

if (-not $NoRestart) {
    Write-Host 'Starting SupersetImporter ...'
    Start-Process -FilePath (Join-Path $AppDir 'SupersetImporter.exe') -WorkingDirectory $AppDir
}
exit 0
