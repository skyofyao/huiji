[CmdletBinding()]
param([string]$Python = (Join-Path $PSScriptRoot '.venv\Scripts\python.exe'))
$ErrorActionPreference = 'Stop'
$cacheRoot = Join-Path $PSScriptRoot 'cache'
# Respect existing package-cache settings, otherwise keep all build caches here.
if (!$env:PIP_CACHE_DIR) { $env:PIP_CACHE_DIR = Join-Path $cacheRoot 'pip' }
if (!$env:PYINSTALLER_CONFIG_DIR) { $env:PYINSTALLER_CONFIG_DIR = Join-Path $cacheRoot 'pyinstaller' }
$env:TEMP = Join-Path $PSScriptRoot 'build-tmp'
$env:TMP = $env:TEMP
New-Item -ItemType Directory -Path $env:TEMP -Force | Out-Null
if (!(Test-Path -LiteralPath $Python)) { throw 'Create the project .venv and install requirements-build.txt first.' }
Push-Location -LiteralPath $PSScriptRoot
try {
    $resources = Join-Path $PSScriptRoot 'resources'
    $icon = Join-Path $resources 'huiji.ico'
    & $Python -m PyInstaller --noconfirm --windowed --onedir --name HuijiDesktop --distpath build-output --workpath build-tmp/pyinstaller --specpath build-tmp --icon $icon --add-data "$resources;resources" main.py
    if ($LASTEXITCODE -ne 0) { throw 'Windows bundle build failed.' }
    Copy-Item -LiteralPath docs/USAGE.md -Destination build-output/HuijiDesktop/使用说明.md -Force
    Copy-Item -LiteralPath docs/使用说明.html -Destination build-output/HuijiDesktop/使用说明.html -Force
    Copy-Item -LiteralPath licenses -Destination build-output/HuijiDesktop/licenses -Recurse -Force
    Copy-Item -LiteralPath THIRD_PARTY_NOTICES.txt -Destination build-output/HuijiDesktop/THIRD_PARTY_NOTICES.txt -Force
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot '..\LICENSE') -Destination build-output/HuijiDesktop/LICENSE -Force
    Copy-Item -LiteralPath resources/demo.zip -Destination build-output/HuijiDesktop/示例报告.zip -Force
    Write-Host 'Ready: build-output/HuijiDesktop/HuijiDesktop.exe'
} finally { Pop-Location }
