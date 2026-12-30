[CmdletBinding()]
param(
    [string]$ToolchainRoot = (Join-Path $PSScriptRoot '../../.android-toolchain'),
    [string]$OutputPath = (Join-Path $PSScriptRoot '../qa-output/playback-v060'),
    [string]$JavaHome = $env:JAVA_HOME
)
$ErrorActionPreference='Stop'
Set-StrictMode -Version Latest
$project=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$ToolchainRoot=[IO.Path]::GetFullPath($ToolchainRoot)
$OutputPath=[IO.Path]::GetFullPath($OutputPath)
$executableSuffix=if([IO.Path]::DirectorySeparatorChar -eq '\'){'.exe'}else{''}
$javacRelative='bin/javac'+$executableSuffix
$jdkHome=$JavaHome
if(!$jdkHome -or !(Test-Path -LiteralPath (Join-Path $jdkHome $javacRelative))){
    $jdk=Get-ChildItem -LiteralPath (Join-Path $ToolchainRoot 'jdk') -Directory -ErrorAction SilentlyContinue | Where-Object {Test-Path -LiteralPath (Join-Path $_.FullName $javacRelative)} | Select-Object -First 1
    if(!$jdk){throw 'JDK missing. Supply -JavaHome, set JAVA_HOME, or run setup-toolchain.ps1.'}
    $jdkHome=$jdk.FullName
}
$java=Join-Path $jdkHome ('bin/java'+$executableSuffix)
$javac=Join-Path $jdkHome $javacRelative
$run=Join-Path $OutputPath ([DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss-fff'))
$classes=Join-Path $run 'classes'
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$production=Join-Path $project 'app/src/main/java/com/skyofyao/huiji'
$sources=@('ReviewPlaybackPanel','SlidePlaybackTimeline') | ForEach-Object {Join-Path $production ($_+'.java')}
foreach($folder in @('playback-stubs','playback')){$sources+=@(Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot $folder) -Recurse -File -Filter '*.java' | ForEach-Object FullName)}
foreach($folder in @('third_party/android-json','json-annotations')){$sources+=@(Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot $folder) -Recurse -File -Filter '*.java' | ForEach-Object FullName)}
$list=Join-Path $run 'sources.txt'
[IO.File]::WriteAllLines($list,@($sources | ForEach-Object {'"'+$_.Replace('\','/')+'"'}),[Text.UTF8Encoding]::new($false))
& $javac '-J-Dfile.encoding=UTF-8' '-encoding' 'UTF-8' '--release' '8' '-d' $classes ('@'+$list)
if($LASTEXITCODE -ne 0){throw 'Playback host compile failed.'}
$scope='Actual production ReviewPlaybackPanel with synthetic files and fake Android API events; no Android decoder/UI/device/credentials/cloud.'
$lines=& $java '-Dfile.encoding=UTF-8' ('-Djava.io.tmpdir='+$run) '-cp' $classes 'com.skyofyao.huiji.ReviewPlaybackPanelHostTest' (Join-Path $run 'fixtures') 2>&1
$code=$LASTEXITCODE
$lines | ForEach-Object {Write-Host $_}
[ordered]@{success=($code -eq 0);scope=$scope;run=$run;output=($lines -join "`n")} | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $run 'result.json') -Encoding utf8
Write-Host ('Playback QA report: '+(Join-Path $run 'result.json'))
if($code -ne 0){throw 'Playback host regression failed.'}
