param(
    [Parameter(Mandatory = $true)][string]$FlutterSdk,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$sdk = (Resolve-Path -LiteralPath $FlutterSdk).Path
$flutterCommand = if ($IsWindows -or $PSVersionTable.PSEdition -eq 'Desktop') { 'flutter.bat' } else { 'flutter' }
$flutter = Join-Path $sdk "bin/$flutterCommand"
$engine = (Get-Content -LiteralPath (Join-Path $sdk 'bin/cache/engine.stamp') -Raw).Trim()
if ($engine -ne 'deb287481e3ce9468f3434937ced4240a70539ca') {
    throw 'Use Flutter 3.47.7 so the native embedding and Dart snapshot use the same engine.'
}

$output = Join-Path $project 'app/build/frontend'
$compiled = Join-Path $output 'compiled'
$env:FLUTTER_SUPPRESS_ANALYTICS = 'true'
Push-Location -LiteralPath (Join-Path $project 'frontend')
try {
    $pubArgs = @('pub', 'get', '--enforce-lockfile')
    if ($Offline) { $pubArgs += '--offline' }
    & $flutter @pubArgs
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $assembleArgs = @(
        'assemble', '--output', $compiled, '-dTargetPlatform=android', '-dBuildMode=release',
        '-dTargetFile=lib/main.dart', '-dAndroidArchs=android-arm64 android-x64', '-dMinSdkVersion=30',
        'android_aot_bundle_release_android-arm64', 'android_aot_bundle_release_android-x64'
    )
    & $flutter @assembleArgs
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} finally {
    Pop-Location
}

$sourceAssets = Join-Path $compiled 'flutter_assets'
$destAssets = Join-Path $output 'assets/flutter_assets'
New-Item -ItemType Directory -Force -Path $destAssets | Out-Null
Get-ChildItem -LiteralPath $sourceAssets -Force | ForEach-Object {
    Copy-Item -LiteralPath $_.FullName -Destination $destAssets -Recurse -Force
}

Add-Type -AssemblyName System.IO.Compression.FileSystem
$platforms = [ordered]@{ 'arm64-v8a' = 'android-arm64'; 'x86_64' = 'android-x64' }
foreach ($abi in $platforms.Keys) {
    $libs = Join-Path $output "jniLibs/$abi"
    New-Item -ItemType Directory -Force -Path $libs | Out-Null
    Copy-Item -LiteralPath (Join-Path $compiled "$abi/app.so") -Destination (Join-Path $libs 'libapp.so') -Force
    $jar = Join-Path $sdk "bin/cache/artifacts/engine/$($platforms[$abi])-release/flutter.jar"
    $archive = [IO.Compression.ZipFile]::OpenRead($jar)
    try {
        $library = $archive.GetEntry("lib/$abi/libflutter.so")
        if ($null -eq $library) { throw "Missing $abi Flutter engine library in $jar" }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($library, (Join-Path $libs 'libflutter.so'), $true)
    } finally {
        $archive.Dispose()
    }
}
exit 0
