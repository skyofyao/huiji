[CmdletBinding()]
param(
    [string]$ToolchainRoot = (Join-Path $PSScriptRoot '..\.android-toolchain'),
    [string]$OutputPath = (Join-Path $PSScriptRoot 'dist\huiji-debug.apk')
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

# This build intentionally needs no Gradle, Android Studio, Maven, or external libraries.
# The output is a development APK signed with a stable local debug key.
$ToolchainRoot = [IO.Path]::GetFullPath($ToolchainRoot)
$jdk = Get-ChildItem -LiteralPath (Join-Path $ToolchainRoot 'jdk') -Directory -ErrorAction SilentlyContinue | Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin\javac.exe') } | Select-Object -First 1
if (!$jdk) { throw 'Local JDK missing. Run setup-toolchain.ps1 first.' }
$java = Join-Path $jdk.FullName 'bin\java.exe'
$javac = Join-Path $jdk.FullName 'bin\javac.exe'
$jar = Join-Path $jdk.FullName 'bin\jar.exe'
$keytool = Join-Path $jdk.FullName 'bin\keytool.exe'
$sdk = Join-Path $ToolchainRoot 'sdk'
$buildTools = Join-Path $sdk 'build-tools\35.0.0'
$androidJar = Join-Path $sdk 'platforms\android-35\android.jar'
foreach ($required in @($java, $javac, $jar, $keytool, $androidJar, (Join-Path $buildTools 'aapt2.exe'), (Join-Path $buildTools 'zipalign.exe'), (Join-Path $buildTools 'lib\d8.jar'), (Join-Path $buildTools 'lib\apksigner.jar'))) {
    if (!(Test-Path -LiteralPath $required)) { throw "Missing build tool: $required. Run setup-toolchain.ps1 first." }
}
function Invoke-Checked([string]$Executable, [string[]]$Arguments) {
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Build command failed: $Executable (exit $LASTEXITCODE)" }
}

$buildBase = Join-Path $PSScriptRoot '.build'
# Each build has an isolated temporary directory, avoiding recursive cleanup of existing work.
$build = Join-Path $buildBase ([DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss-fff'))
$generated = Join-Path $build 'generated'
$classes = Join-Path $build 'classes'
$dex = Join-Path $build 'dex'
$private = Join-Path $PSScriptRoot '.private'
$OutputPath = [IO.Path]::GetFullPath($OutputPath)
foreach ($directory in @($generated, $classes, $dex, $private, ([IO.Path]::GetDirectoryName($OutputPath)))) { New-Item -ItemType Directory -Path $directory -Force | Out-Null }
$res = Join-Path $PSScriptRoot 'app\src\main\res'
$manifest = Join-Path $PSScriptRoot 'app\src\main\AndroidManifest.xml'
$resourceZip = Join-Path $build 'resources.zip'
$baseApk = Join-Path $build 'base.apk'
Write-Host 'Compiling Android resources...'
Invoke-Checked (Join-Path $buildTools 'aapt2.exe') @('compile', '--dir', $res, '-o', $resourceZip)
Invoke-Checked (Join-Path $buildTools 'aapt2.exe') @('link', '-o', $baseApk, '--manifest', $manifest, '-I', $androidJar, '--java', $generated, '--min-sdk-version', '26', '--target-sdk-version', '35', '--version-code', '8', '--version-name', '0.6.0', '--auto-add-overlay', '-R', $resourceZip)
$sourcePaths = @(Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'app\src\main\java') -Filter '*.java' -File -Recurse | ForEach-Object { $_.FullName }) + @(Get-ChildItem -LiteralPath $generated -Filter '*.java' -File -Recurse | ForEach-Object { $_.FullName })
if ($sourcePaths.Count -eq 0) { throw 'No Java sources found.' }
$sourceList = Join-Path $build 'sources.txt'
$sourceLines = @($sourcePaths | ForEach-Object { '"' + $_.Replace('\', '/') + '"' })
[IO.File]::WriteAllLines($sourceList, $sourceLines, [Text.UTF8Encoding]::new($false))
Write-Host 'Compiling Java and Android bytecode...'
Invoke-Checked $javac @('-J-Duser.language=en', '-J-Duser.country=US', '-J-Dfile.encoding=UTF-8', '-encoding', 'UTF-8', '--release', '8', '-classpath', $androidJar, '-d', $classes, ('@' + $sourceList))
[xml]$manifestXml = Get-Content -LiteralPath $manifest -Raw
foreach ($component in $manifestXml.manifest.application.ChildNodes) {
    if ($component.LocalName -notin @('activity', 'service', 'receiver', 'provider')) { continue }
    $componentName = $component.GetAttribute('name', 'http://schemas.android.com/apk/res/android')
    if ($componentName.StartsWith('.')) { $componentName = $manifestXml.manifest.package + $componentName }
    elseif (!$componentName.Contains('.')) { $componentName = $manifestXml.manifest.package + '.' + $componentName }
    $componentClass = Join-Path $classes ($componentName.Replace('.', [IO.Path]::DirectorySeparatorChar) + '.class')
    if (!(Test-Path -LiteralPath $componentClass)) { throw "Manifest component has no compiled class: $componentName" }
}
$classesJar = Join-Path $build 'classes.jar'
Invoke-Checked $jar @('--create', '--file', $classesJar, '-C', $classes, '.')
Invoke-Checked $java @('-cp', (Join-Path $buildTools 'lib\d8.jar'), 'com.android.tools.r8.D8', '--debug', '--min-api', '26', '--lib', $androidJar, '--output', $dex, $classesJar)
Invoke-Checked $jar @('--update', '--file', $baseApk, '-C', $dex, '.')
$aligned = Join-Path $build 'aligned.apk'
Invoke-Checked (Join-Path $buildTools 'zipalign.exe') @('-f', '-P', '16', '4', $baseApk, $aligned)
$keystore = Join-Path $private 'debug.keystore'
if (!(Test-Path -LiteralPath $keystore)) {
    Invoke-Checked $keytool @('-genkeypair', '-noprompt', '-keystore', $keystore, '-storetype', 'JKS', '-storepass', 'android', '-keypass', 'android', '-alias', 'androiddebugkey', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000', '-dname', 'CN=Huiji Android Debug,O=Local Development,C=CN')
}
Write-Host 'Signing and checking APK...'
Invoke-Checked $java @('-jar', (Join-Path $buildTools 'lib\apksigner.jar'), 'sign', '--ks', $keystore, '--ks-key-alias', 'androiddebugkey', '--ks-pass', 'pass:android', '--key-pass', 'pass:android', '--out', $OutputPath, $aligned)
Invoke-Checked $java @('-jar', (Join-Path $buildTools 'lib\apksigner.jar'), 'verify', '--verbose', '--print-certs', $OutputPath)
Invoke-Checked (Join-Path $buildTools 'zipalign.exe') @('-c', '-P', '16', '4', $OutputPath)
Invoke-Checked (Join-Path $buildTools 'aapt.exe') @('dump', 'badging', $OutputPath)
$hash = (Get-FileHash -LiteralPath $OutputPath -Algorithm SHA256).Hash.ToLowerInvariant()
($hash + '  ' + [IO.Path]::GetFileName($OutputPath)) | Set-Content -LiteralPath ($OutputPath + '.sha256') -Encoding ascii
Write-Host "APK ready: $OutputPath"
