[CmdletBinding()]
param([string]$ToolchainRoot = (Join-Path $PSScriptRoot '..\.android-toolchain'))
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$ToolchainRoot = [IO.Path]::GetFullPath($ToolchainRoot)
New-Item -ItemType Directory -Path $ToolchainRoot -Force | Out-Null
Add-Type -AssemblyName System.IO.Compression.FileSystem

# Official portable packages, pinned and checked against vendor checksums.
# This script changes no registry, machine environment, or system installation.
$packages = @(
    @{ Name='jdk.zip'; Url='https://aka.ms/download-jdk/microsoft-jdk-17.0.20.1-windows-x64.zip'; Algorithm='SHA256'; Hash='3d9006956fc8af5601cd24ffc4f468bef48279c7ebd8171b9bdf90d0aabfbf1f'; Prefix=''; Destination='jdk'; Probe='jdk\jdk-17.0.20.1+1\bin\javac.exe' },
    @{ Name='platform-35_r02.zip'; Url='https://dl.google.com/android/repository/platform-35_r02.zip'; Algorithm='SHA1'; Hash='0bb560a90a7a2cbd0dd8348224d518b638fe7949'; Prefix=''; Destination='sdk\platforms'; Probe='sdk\platforms\android-35\android.jar' },
    @{ Name='build-tools_r35_windows.zip'; Url='https://dl.google.com/android/repository/build-tools_r35_windows.zip'; Algorithm='SHA1'; Hash='af059bb67cf7786f45ee0db85e2d24985df1b4b6'; Prefix='android-15/'; Destination='sdk\build-tools\35.0.0'; Probe='sdk\build-tools\35.0.0\aapt2.exe' },
    @{ Name='platform-tools_r37.0.1-win.zip'; Url='https://dl.google.com/android/repository/platform-tools_r37.0.1-win.zip'; Algorithm='SHA1'; Hash='e03e78b1d80b396f1c3358e31251cb31740e1110'; Prefix=''; Destination='sdk'; Probe='sdk\platform-tools\adb.exe' }
)
$metadata = Join-Path $ToolchainRoot 'repository2-1.xml'
if (!(Test-Path -LiteralPath $metadata)) { Invoke-WebRequest -Uri 'https://dl.google.com/android/repository/repository2-1.xml' -OutFile $metadata }
[xml]$repository = Get-Content -LiteralPath $metadata
$license = $repository.'sdk-repository'.license | Where-Object { $_.id -eq 'android-sdk-license' }
if (!$license) { throw 'Android SDK license missing from official repository metadata.' }
$licensePath = Join-Path $ToolchainRoot 'ANDROID-SDK-LICENSE.txt'
[IO.File]::WriteAllText($licensePath, $license.InnerText, [Text.UTF8Encoding]::new($false))
Write-Host "Android SDK development license: $licensePath"

foreach ($package in $packages) {
    if (Test-Path -LiteralPath (Join-Path $ToolchainRoot $package.Probe)) { Write-Host "Already available: $($package.Probe)"; continue }
    $archivePath = Join-Path $ToolchainRoot $package.Name
    if (!(Test-Path -LiteralPath $archivePath)) { Write-Host "Downloading $($package.Name)..."; Invoke-WebRequest -Uri $package.Url -OutFile $archivePath }
    $actual = (Get-FileHash -LiteralPath $archivePath -Algorithm $package.Algorithm).Hash
    if ($actual -ne $package.Hash) { throw "Checksum mismatch: $archivePath. Existing file was preserved." }
    $destination = [IO.Path]::GetFullPath((Join-Path $ToolchainRoot $package.Destination)) + [IO.Path]::DirectorySeparatorChar
    New-Item -ItemType Directory -Path $destination -Force | Out-Null
    $archive = [IO.Compression.ZipFile]::OpenRead($archivePath)
    try {
        foreach ($entry in $archive.Entries) {
            if (!$entry.FullName.StartsWith($package.Prefix, [StringComparison]::Ordinal)) { throw 'Unexpected archive layout.' }
            $relative = $entry.FullName.Substring($package.Prefix.Length)
            if (!$relative) { continue }
            $target = [IO.Path]::GetFullPath((Join-Path $destination $relative))
            if (!$target.StartsWith($destination, [StringComparison]::OrdinalIgnoreCase)) { throw 'Unsafe archive path.' }
            if ($entry.FullName.EndsWith('/')) { New-Item -ItemType Directory -Path $target -Force | Out-Null }
            else {
                New-Item -ItemType Directory -Path ([IO.Path]::GetDirectoryName($target)) -Force | Out-Null
                if (!(Test-Path -LiteralPath $target)) { [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $target, $false) }
            }
        }
    } finally { $archive.Dispose() }
}
$licenses = Join-Path $ToolchainRoot 'sdk\licenses'
New-Item -ItemType Directory -Path $licenses -Force | Out-Null
[IO.File]::WriteAllText((Join-Path $licenses 'android-sdk-license'), "8933bad161af4178b1185d1a37fbf41ea5269c55`n", [Text.Encoding]::ASCII)
Write-Host "Portable Android toolchain ready: $ToolchainRoot"
