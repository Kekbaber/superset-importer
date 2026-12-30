param(
    [switch]$SkipTests
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path

Push-Location $Root
try {
    $pom = [xml](Get-Content -Raw -Encoding UTF8 (Join-Path $Root 'pom.xml'))
    $version = [string]$pom.project.version
    $artifact = [string]$pom.project.artifactId
    $jarName = "$artifact-$version.jar"

    foreach ($tool in @('mvn', 'jpackage')) {
        if (-not (Get-Command $tool -ErrorAction SilentlyContinue)) {
            throw "Required tool '$tool' was not found in PATH."
        }
    }

    Write-Host "==> Building $jarName ..."
    if ($SkipTests) {
        & mvn -q -DskipTests package
    } else {
        & mvn -q package
    }
    if ($LASTEXITCODE -ne 0) {
        throw "Maven build failed with exit code $LASTEXITCODE."
    }

    $jarPath = Join-Path $Root "target\$jarName"
    if (-not (Test-Path $jarPath)) {
        throw "Built jar not found: $jarPath"
    }

    $inputDir = Join-Path $Root 'target\jpackage-input'
    $destDir = Join-Path $Root 'target\dist'
    $tempDir = Join-Path $Root 'target\jpackage-tmp'
    $appDir = Join-Path $destDir 'SupersetImporter'

    foreach ($dir in @($inputDir, $tempDir)) {
        if (Test-Path $dir) {
            Remove-Item -Recurse -Force $dir
        }
    }
    New-Item -ItemType Directory -Path $inputDir -Force | Out-Null
    Copy-Item -Path $jarPath -Destination (Join-Path $inputDir $jarName)

    if (Test-Path $appDir) {
        Remove-Item -Recurse -Force $appDir
    }
    New-Item -ItemType Directory -Path $destDir -Force | Out-Null

    # Runtime modules used by Spring Boot, Tomcat, H2, HTTPS, logging and AWT/browser integration.
    $modules = @(
        'java.base', 'java.compiler', 'java.desktop', 'java.instrument', 'java.logging',
        'java.management', 'java.naming', 'java.net.http', 'java.prefs', 'java.rmi',
        'java.scripting', 'java.security.jgss', 'java.security.sasl', 'java.sql',
        'java.transaction.xa', 'java.xml', 'jdk.charsets', 'jdk.crypto.ec',
        'jdk.localedata', 'jdk.management', 'jdk.naming.dns', 'jdk.unsupported', 'jdk.zipfs'
    ) -join ','

    $iconPath = Join-Path $Root 'packaging\windows\SupersetImporter.ico'

    $jpackageArgs = @(
        '--type', 'app-image',
        '--name', 'SupersetImporter',
        '--app-version', $version,
        '--vendor', 'Superset Importer',
        '--description', 'Web tool for importing Superset dashboards',
        '--input', $inputDir,
        '--main-jar', $jarName,
        '--main-class', 'org.springframework.boot.loader.launch.JarLauncher',
        '--dest', $destDir,
        '--temp', $tempDir,
        '--win-console',
        '--java-options', '-Dimporter.portable=true',
        '--java-options', '-Djava.awt.headless=false',
        '--add-modules', $modules,
        '--jlink-options', '--strip-debug --no-header-files --no-man-pages --compress=zip-6'
    )
    if (Test-Path $iconPath) {
        $jpackageArgs += @('--icon', $iconPath)
    }

    Write-Host '==> Running jpackage ...'
    & jpackage @jpackageArgs
    if ($LASTEXITCODE -ne 0) {
        throw "jpackage failed with exit code $LASTEXITCODE."
    }

    $exePath = Join-Path $appDir 'SupersetImporter.exe'
    if (-not (Test-Path $exePath)) {
        throw "Expected launcher not found: $exePath"
    }

    Set-Content -Path (Join-Path $appDir 'VERSION') -Value $version -Encoding ASCII

    $updateScript = Join-Path $Root 'packaging\update.ps1'
    $updateCmd = Join-Path $Root 'packaging\update.cmd'
    foreach ($updateFile in @($updateScript, $updateCmd)) {
        if (-not (Test-Path -LiteralPath $updateFile)) {
            throw "Required updater file not found: $updateFile"
        }
    }
    Copy-Item -LiteralPath $updateScript -Destination (Join-Path $appDir 'update.ps1') -Force
    Copy-Item -LiteralPath $updateCmd -Destination (Join-Path $appDir 'update.cmd') -Force

    $zipPath = Join-Path $destDir "SupersetImporter-$version-windows-x64.zip"
    if (Test-Path $zipPath) {
        Remove-Item -Force $zipPath
    }
    Write-Host '==> Creating zip archive ...'
    Compress-Archive -Path $appDir -DestinationPath $zipPath -CompressionLevel Optimal

    Write-Host ''
    Write-Host 'Build complete:'
    Write-Host "  Folder : $appDir"
    Write-Host "  Exe    : $exePath"
    Write-Host "  Zip    : $zipPath"
} finally {
    Pop-Location
}
