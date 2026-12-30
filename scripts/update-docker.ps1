<#
.SYNOPSIS
    Обновление контейнера Superset Importer на хосте Windows (НЕ внутри контейнера).

.DESCRIPTION
    Определяет текущую версию контейнера по OCI-метке или IMPORTER_VERSION из .env,
    получает последний релиз из GitHub (или версию из -Version), создаёт backup ./data,
    обновляет .env, выполняет docker compose pull/up и ждёт healthy/HTTP.
    При ошибке откатывает .env и перезапускает предыдущий образ.

.PARAMETER Check
    Только показать текущую и целевую версию, ничего не менять.

.PARAMETER Version
    Конкретная версия (например 1.9.2), без запроса к GitHub.

.PARAMETER NoBackup
    Не создавать архив ./data перед обновлением.

.PARAMETER TimeoutSeconds
    Сколько секунд ждать healthy/HTTP (по умолчанию 180).

.PARAMETER HealthUrl
    URL проверки готовности (по умолчанию http://127.0.0.1:8090/login.html).

.EXAMPLE
    .\scripts\update-docker.ps1 -Check

.EXAMPLE
    .\scripts\update-docker.ps1 -Version 1.9.2

.EXAMPLE
    .\scripts\update-docker.ps1 -NoBackup
#>
[CmdletBinding()]
param(
    [switch]$Check,
    [string]$Version,
    [switch]$NoBackup,
    [int]$TimeoutSeconds = 180,
    [string]$HealthUrl = "http://127.0.0.1:8090/login.html"
)

$ErrorActionPreference = "Stop"

$ScriptDir = $PSScriptRoot
$ProjectDir = Split-Path -Parent $ScriptDir
$EnvPath = Join-Path $ProjectDir ".env"
$DataDir = Join-Path $ProjectDir "data"
$BackupDir = Join-Path $ProjectDir "backups"
$ImageRepo = "ghcr.io/kekbaber/superset-importer"
$GitHubRepo = "Kekbaber/superset-importer"

if ($TimeoutSeconds -le 0) {
    Write-Host "ERROR: TimeoutSeconds должен быть положительным целым числом" -ForegroundColor Red
    exit 2
}

function Normalize-Version {
    param([string]$Value)
    if ($null -eq $Value) { return "" }
    return ($Value.Trim() -replace '^[vV]', '')
}

function Test-Version {
    param([string]$Value)
    return ($Value -match '^[A-Za-z0-9][A-Za-z0-9._-]*$')
}

function Get-EnvVersion {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path)) { return $null }
    $value = $null
    foreach ($line in [System.IO.File]::ReadAllLines($Path)) {
        if ($line -match '^\s*IMPORTER_VERSION\s*=\s*(.*)$') {
            $v = $Matches[1].Trim()
            if ($v.Length -ge 2) {
                if (($v.StartsWith('"') -and $v.EndsWith('"')) -or
                    ($v.StartsWith("'") -and $v.EndsWith("'"))) {
                    $v = $v.Substring(1, $v.Length - 2)
                }
            }
            if ($v -ne '') { $value = $v } else { $value = $null }
        }
    }
    return $value
}

function Set-EnvVersion {
    param([string]$Path, [string]$Value)
    $lines = New-Object System.Collections.Generic.List[string]
    if (Test-Path -LiteralPath $Path) {
        foreach ($line in [System.IO.File]::ReadAllLines($Path)) {
            $lines.Add($line)
        }
    }
    $out = New-Object System.Collections.Generic.List[string]
    $found = $false
    foreach ($line in $lines) {
        if ($line -match '^\s*IMPORTER_VERSION\s*=') {
            if (-not $found) {
                $out.Add("IMPORTER_VERSION=$Value")
                $found = $true
            }
        } else {
            $out.Add($line)
        }
    }
    if (-not $found) {
        $out.Add("IMPORTER_VERSION=$Value")
    }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($Path, $out.ToArray(), $utf8NoBom)
}

if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    Write-Host "ERROR: docker не найден в PATH. Скрипт запускается на хосте с установленным Docker." -ForegroundColor Red
    exit 1
}

Push-Location -LiteralPath $ProjectDir

$script:UseComposePlugin = $true
try {
    & docker compose version *> $null
    if ($LASTEXITCODE -ne 0) { $script:UseComposePlugin = $false }
} catch {
    $script:UseComposePlugin = $false
}
if (-not $script:UseComposePlugin) {
    if (-not (Get-Command docker-compose -ErrorAction SilentlyContinue)) {
        Write-Host "ERROR: не найден docker compose (плагин или docker-compose)" -ForegroundColor Red
        exit 1
    }
}

function Invoke-Compose {
    param([string[]]$ComposeArgs)
    if ($script:UseComposePlugin) {
        & docker compose @ComposeArgs
    } else {
        & docker-compose @ComposeArgs
    }
}

function Get-ContainerId {
    try {
        $out = Invoke-Compose -ComposeArgs @("ps", "-q", "superset-importer") 2>$null
        if ($LASTEXITCODE -eq 0 -and $out) {
            $first = @($out | Where-Object { $_ -and $_.ToString().Trim() -ne '' } | Select-Object -First 1)
            if ($first.Count -gt 0) { return ([string]($first[0])).Trim() }
        }
    } catch { }
    try {
        $out = & docker ps -q --filter "name=^/superset-importer$" 2>$null
        if ($LASTEXITCODE -eq 0 -and $out) {
            $first = @($out | Where-Object { $_ -and $_.ToString().Trim() -ne '' } | Select-Object -First 1)
            if ($first.Count -gt 0) { return ([string]($first[0])).Trim() }
        }
    } catch { }
    return $null
}

function Get-DockerField {
    param([string]$ContainerId, [string]$Format)
    $out = & docker inspect --format $Format $ContainerId 2>$null
    if ($LASTEXITCODE -ne 0) { return "" }
    return (($out -join "`n").Trim())
}

function Test-HttpOk {
    try {
        if ($PSVersionTable.PSVersion.Major -ge 6) {
            $resp = Invoke-WebRequest -Uri $HealthUrl -TimeoutSec 3 -ErrorAction Stop
        } else {
            $resp = Invoke-WebRequest -Uri $HealthUrl -UseBasicParsing -TimeoutSec 3 -ErrorAction Stop
        }
        return ($resp.StatusCode -ge 200 -and $resp.StatusCode -lt 400)
    } catch {
        return $false
    }
}

function Wait-Healthy {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt $TimeoutSeconds) {
        $cid = Get-ContainerId
        if ($cid) {
            $state = Get-DockerField -ContainerId $cid -Format '{{.State.Status}}'
            $health = Get-DockerField -ContainerId $cid -Format '{{if .State.Health}}{{.State.Health.Status}}{{end}}'
            if ($state -eq 'exited' -or $state -eq 'dead') {
                Write-Host "ERROR: контейнер завершился (state=$state)" -ForegroundColor Red
                return $false
            }
            $httpOk = Test-HttpOk
            if ($health) {
                if ($health -eq 'healthy') {
                    if ($httpOk) { return $true }
                } elseif ($health -eq 'unhealthy') {
                    Write-Host "ERROR: контейнер unhealthy" -ForegroundColor Red
                    return $false
                }
            } elseif ($state -eq 'running' -and $httpOk) {
                # Образ без HEALTHCHECK — считаем успехом ответ HTTP.
                return $true
            }
        }
        Start-Sleep -Seconds 2
    }
    Write-Host "ERROR: контейнер не стал healthy/отзывчивым за $TimeoutSeconds с" -ForegroundColor Red
    return $false
}

function Get-LatestVersion {
    $headers = @{
        "Accept"     = "application/vnd.github+json"
        "User-Agent" = "superset-importer-update-script"
    }
    if ($env:GITHUB_TOKEN) {
        $headers["Authorization"] = "Bearer $($env:GITHUB_TOKEN)"
    }
    try {
        $release = Invoke-RestMethod -Uri "https://api.github.com/repos/$GitHubRepo/releases/latest" -Headers $headers -TimeoutSec 20 -ErrorAction Stop
    } catch {
        Write-Host "ERROR: не удалось получить последний релиз с GitHub: $($_.Exception.Message)" -ForegroundColor Red
        return $null
    }
    if (-not $release -or -not $release.tag_name) {
        Write-Host "ERROR: в ответе GitHub не найден tag_name релиза" -ForegroundColor Red
        return $null
    }
    return (Normalize-Version ([string]$release.tag_name))
}

# --- целевая версия ---
if ($Version) {
    $TargetVersion = Normalize-Version $Version
} else {
    $TargetVersion = Get-LatestVersion
    if (-not $TargetVersion) { exit 1 }
}

if (-not (Test-Version $TargetVersion)) {
    Write-Host "ERROR: недопустимая версия: $TargetVersion" -ForegroundColor Red
    exit 2
}

$ContainerId = Get-ContainerId
$CurrentVersion = $null
if ($ContainerId) {
    $label = Get-DockerField -ContainerId $ContainerId -Format '{{ index .Config.Labels "org.opencontainers.image.version" }}'
    if ($label -and $label -notin @('<no value>', '<nil>', 'null')) {
        $CurrentVersion = $label
    }
}
if (-not $CurrentVersion) {
    $envVersion = Get-EnvVersion -Path $EnvPath
    if ($envVersion) { $CurrentVersion = $envVersion }
}
if (-not $CurrentVersion) { $CurrentVersion = "latest" }

Write-Host "Текущая версия: $CurrentVersion"
Write-Host "Целевая версия: $TargetVersion"

if ($Check) {
    if ($CurrentVersion -eq $TargetVersion) {
        Write-Host "Обновление не требуется."
    } else {
        Write-Host "Доступно обновление: $CurrentVersion -> $TargetVersion"
    }
    exit 0
}

if ($CurrentVersion -eq $TargetVersion) {
    Write-Host "Уже установлена версия $TargetVersion — обновление не требуется."
    exit 0
}

# --- backup ./data ---
if (-not $NoBackup) {
    if (Test-Path -LiteralPath $DataDir -PathType Container) {
        New-Item -ItemType Directory -Force -Path $BackupDir | Out-Null
        $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
        $tar = Get-Command tar -ErrorAction SilentlyContinue
        if ($tar) {
            $archive = Join-Path $BackupDir "data-backup-$stamp.tar.gz"
            Write-Host "Создание backup: $archive"
            & tar -czf $archive -C $ProjectDir data
            if ($LASTEXITCODE -ne 0) {
                Write-Host "ERROR: tar завершился с ошибкой" -ForegroundColor Red
                exit 1
            }
        } else {
            $archive = Join-Path $BackupDir "data-backup-$stamp.zip"
            Write-Host "Создание backup: $archive"
            try {
                Compress-Archive -Path $DataDir -DestinationPath $archive -Force -ErrorAction Stop
            } catch {
                Write-Host "ERROR: не удалось создать backup: $($_.Exception.Message)" -ForegroundColor Red
                exit 1
            }
        }
    } else {
        Write-Host "Каталог ./data не найден — backup не требуется."
    }
} else {
    Write-Host "Backup пропущен (-NoBackup)."
}

# --- сохраняем предыдущее состояние для отката ---
$script:HadEnv = Test-Path -LiteralPath $EnvPath
$script:PrevEnvBytes = $null
if ($script:HadEnv) {
    $script:PrevEnvBytes = [System.IO.File]::ReadAllBytes($EnvPath)
}
$PrevEnvVersion = Get-EnvVersion -Path $EnvPath
$PrevImageId = $null
if ($ContainerId) {
    $PrevImageId = Get-DockerField -ContainerId $ContainerId -Format '{{.Image}}'
    if (-not $PrevImageId) { $PrevImageId = $null }
}

function Invoke-Rollback {
    Write-Host "Обновление не удалось — выполняется откат на предыдущую версию..." -ForegroundColor Yellow

    if ($script:HadEnv) {
        [System.IO.File]::WriteAllBytes($EnvPath, $script:PrevEnvBytes)
    } elseif (Test-Path -LiteralPath $EnvPath) {
        Remove-Item -LiteralPath $EnvPath -Force
    }

    if ($script:PrevImageId) {
        $restoreTag = if ($PrevEnvVersion) { Normalize-Version $PrevEnvVersion } else { "latest" }
        if ($restoreTag) {
            & docker tag $script:PrevImageId "${ImageRepo}:${restoreTag}" *> $null
        }
        Invoke-Compose -ComposeArgs @("up", "-d", "--force-recreate")
        if ($LASTEXITCODE -eq 0) {
            if (Wait-Healthy) {
                Write-Host "Откат выполнен: контейнер снова работает ($CurrentVersion)." -ForegroundColor Yellow
            } else {
                Write-Host "Контейнер перезапущен после отката, но не прошёл проверку готовности." -ForegroundColor Yellow
            }
        } else {
            Write-Host "ERROR: не удалось перезапустить контейнер после отката." -ForegroundColor Red
        }
    } else {
        Write-Host "Предыдущий образ контейнера не найден — автоматический откат невозможен." -ForegroundColor Yellow
    }
}

# --- обновляем .env и образ ---
Write-Host "Обновление $CurrentVersion -> $TargetVersion..."
Set-EnvVersion -Path $EnvPath -Value $TargetVersion

Invoke-Compose -ComposeArgs @("pull", "superset-importer")
if ($LASTEXITCODE -ne 0) {
    Write-Host "ERROR: docker compose pull завершился с ошибкой" -ForegroundColor Red
    Invoke-Rollback
    exit 1
}

Invoke-Compose -ComposeArgs @("up", "-d")
if ($LASTEXITCODE -ne 0) {
    Write-Host "ERROR: docker compose up -d завершился с ошибкой" -ForegroundColor Red
    Invoke-Rollback
    exit 1
}

if (-not (Wait-Healthy)) {
    Invoke-Rollback
    exit 1
}

Write-Host "Обновление завершено: контейнер работает на версии $TargetVersion."
Pop-Location
