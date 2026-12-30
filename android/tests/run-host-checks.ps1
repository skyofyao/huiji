[CmdletBinding()]
param(
    [string]$ToolchainRoot = (Join-Path $PSScriptRoot '../../.android-toolchain'),
    [string]$OutputPath = (Join-Path $PSScriptRoot '../qa-output/host-v060'),
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$AndroidJar = '',
    [switch]$RequireSymlinkChecks
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$project = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$ToolchainRoot = [IO.Path]::GetFullPath($ToolchainRoot)
$OutputPath = [IO.Path]::GetFullPath($OutputPath)
$executableSuffix = if ([IO.Path]::DirectorySeparatorChar -eq '\') { '.exe' } else { '' }
$javacRelative = 'bin/javac' + $executableSuffix
$jdkHome = $JavaHome
if (!$jdkHome -or !(Test-Path -LiteralPath (Join-Path $jdkHome $javacRelative))) {
    $jdk = Get-ChildItem -LiteralPath (Join-Path $ToolchainRoot 'jdk') -Directory -ErrorAction SilentlyContinue | Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName $javacRelative) } | Select-Object -First 1
    if (!$jdk) { throw 'JDK missing. Supply -JavaHome, set JAVA_HOME, or run setup-toolchain.ps1.' }
    $jdkHome = $jdk.FullName
}
$java = Join-Path $jdkHome ('bin/java' + $executableSuffix)
$javac = Join-Path $jdkHome $javacRelative
if (!$AndroidJar) { $AndroidJar = Join-Path $ToolchainRoot 'sdk/platforms/android-35/android.jar' }
$jsonSources = Join-Path $PSScriptRoot 'third_party/android-json'
$annotations = Join-Path $PSScriptRoot 'json-annotations'
foreach ($required in @($java, $javac, $androidJar, $jsonSources, $annotations)) {
    if (!(Test-Path -LiteralPath $required)) { throw "Existing host-test prerequisite missing: $required. No download attempted." }
}
# Every run uses an isolated directory under the selected output path.
# No existing output directories are recursively removed.
$run = Join-Path $OutputPath ([DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss-fff'))
$classes = Join-Path $run 'classes'
$temp = Join-Path $run 'temp'
foreach ($directory in @($classes, $temp)) { New-Item -ItemType Directory -Path $directory -Force | Out-Null }
$production = Join-Path $project 'app/src/main/java/com/skyofyao/huiji'
$names = @('AudioTimeline', 'AudioEnhancer', 'PptPageDetector', 'CameraGeometry', 'CameraPreviewState',
    'VideoAudioTimeline', 'VideoCaptureConfig', 'NativeStore', 'MeetingArchive', 'ArchivePostprocess',
    'SubtitleUtils', 'PhotoTimeReader', 'RecordingTimeMatcher', 'ShareExportProvider', 'MeetingShare', 'XfyunClient')
foreach ($optional in @('MeetingDataCleanup', 'ZoomGeometry', 'SlidePlaybackTimeline')) {
    if (Test-Path -LiteralPath (Join-Path $production ($optional + '.java'))) { $names += $optional }
}
$sources = @($names | ForEach-Object { Join-Path $production ($_ + '.java') })
$sources += @(Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'archive-stubs') -File -Recurse -Filter '*.java' | ForEach-Object FullName)
$sources += @(Get-ChildItem -LiteralPath $jsonSources -File -Filter '*.java' | ForEach-Object FullName)
$sources += @(Get-ChildItem -LiteralPath $annotations -File -Recurse -Filter '*.java' | ForEach-Object FullName)
$sources += @(Get-ChildItem -LiteralPath $PSScriptRoot -File -Filter '*Test.java' | ForEach-Object FullName)
$sourceList = Join-Path $run 'sources.txt'
[IO.File]::WriteAllLines($sourceList, @($sources | ForEach-Object { '"' + $_.Replace('\','/') + '"' }), [Text.UTF8Encoding]::new($false))
& $javac '-J-Dfile.encoding=UTF-8' '-encoding' 'UTF-8' '--release' '8' '-classpath' $androidJar '-d' $classes ('@' + $sourceList)
if ($LASTEXITCODE -ne 0) { throw 'Host-test compile failed.' }
$classPath = $classes + [IO.Path]::PathSeparator + $androidJar
$results = [Collections.Generic.List[object]]::new()
function Invoke-Test([string]$Name, [string[]]$Arguments = @()) {
    $lines = & $java ('-Djava.io.tmpdir=' + $temp) '-Dfile.encoding=UTF-8' ('-Dhuiji.requireSymlinkChecks=' + ([bool]$RequireSymlinkChecks).ToString().ToLowerInvariant()) '-cp' $classPath ('com.skyofyao.huiji.' + $Name) @Arguments 2>&1
    $code = $LASTEXITCODE
    foreach ($line in $lines) { Write-Host $line }
    $results.Add([ordered]@{name=$Name; exitCode=$code; output=($lines -join "`n")})
    if ($code -ne 0) { throw "Host test failed: $Name" }
}
try {
    foreach ($test in @('AudioTimelineTest','CameraGeometryTest','CameraPreviewStateTest','PhotoRecordingTimeTest',
        'AudioEnhancerTest','PptPageDetectorTest','VideoAudioTimelineTest','VideoCaptureConfigTest','XfyunClientTest','ShareExportPathTest')) {
        Invoke-Test $test
    }
    Invoke-Test 'ReportArchiveTest' @((Join-Path $run 'report-archive'))
    Invoke-Test 'PostprocessArchiveTest' @((Join-Path $run 'postprocess-archive'))
    Invoke-Test 'FailedPhotoExportReproTest' @('--expect-fixed', (Join-Path $run 'failed-photo'))
    foreach ($optional in @('MeetingDataCleanupTest','ZoomGeometryTest','SlidePlaybackTimelineTest')) {
        if (Test-Path -LiteralPath (Join-Path $PSScriptRoot ($optional + '.java'))) {
            Invoke-Test $optional @((Join-Path $run $optional))
        }
    }
    $success = $true
} finally {
    $report = [ordered]@{success=[bool](Get-Variable success -ValueOnly -ErrorAction SilentlyContinue); run=$run;
        scope='Host Java logic and synthetic files only; no Android UI, real credentials, cloud recognition or real device input'; results=@($results.ToArray())}
    $report | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $run 'result.json') -Encoding utf8
    Write-Host ('Host QA report: ' + (Join-Path $run 'result.json'))
}
