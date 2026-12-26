param(
    [string[]]$Tasks = @(':app:assembleDebug'),
    [switch]$Offline,
    # ai-studio branch: committed renderer assets are the source of truth and
    # there is no tapswoop-upstream/ checkout in AI Studio. The renderer is
    # rebuilt only on explicit opt-in (-RebuildRenderer or
    # TAPSWOOP_REBUILD_RENDERER=1, and only when tapswoop-upstream exists).
    [switch]$RebuildRenderer
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
# ai-studio branch: the Android Gradle project lives at the repo root.
$androidRoot = $projectRoot
$userRoot = $env:USERPROFILE
$javaRoot = $env:JAVA_HOME
if (-not $javaRoot) { $javaRoot = 'C:\Program Files\Android\Android Studio\jbr' }
if (-not (Test-Path -LiteralPath (Join-Path $javaRoot 'bin\java.exe'))) {
    throw 'Set JAVA_HOME to Android Studio''s bundled JDK.'
}

# A fresh clone has no local.properties at the root (it is ignored), so Gradle
# cannot find the SDK. Derive it from the environment or the standard install
# path and write the file before Gradle runs.
$sdkRoot = $env:ANDROID_HOME
if (-not $sdkRoot) { $sdkRoot = $env:ANDROID_SDK_ROOT }
if (-not $sdkRoot) { $sdkRoot = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
if (-not (Test-Path -LiteralPath $sdkRoot)) {
    throw 'Android SDK not found. Set ANDROID_HOME to the SDK directory.'
}
$localProperties = Join-Path $androidRoot 'local.properties'
if (-not (Test-Path -LiteralPath $localProperties)) {
    $escapedSdk = $sdkRoot -replace '\\', '\\' -replace ':', '\:'
    Set-Content -LiteralPath $localProperties -Value "sdk.dir=$escapedSdk" -Encoding ascii
    Write-Host "Wrote $localProperties"
}

$androidUserRoot = Join-Path $androidRoot '.android-home'
New-Item -ItemType Directory -Path $androidUserRoot -Force | Out-Null

# ai-studio branch: the renderer assets are committed; never auto-rebuild
# them (tapswoop-upstream/ does not exist in AI Studio, so a triggered
# rebuild would fail the build). Rebuild only when explicitly opted in via
# -RebuildRenderer / TAPSWOOP_REBUILD_RENDERER=1 AND tapswoop-upstream/src
# exists. Plain gradlew builds never invoke node or upstream at all.
$allowRendererRebuild = ($RebuildRenderer -or $env:TAPSWOOP_REBUILD_RENDERER -eq '1') -and
    (Test-Path -LiteralPath (Join-Path $projectRoot 'tapswoop-upstream\src'))
$rendererIndex = Join-Path $androidRoot 'app\src\main\assets\renderer\index.html'
$rendererAssets = Join-Path $androidRoot 'app\src\main\assets\renderer'
$bridgeSource = Join-Path $projectRoot 'bridge\bridge.js'
$androidBridgeSource = Join-Path $projectRoot 'bridge\android.js'
$bridgeAsset = Join-Path $rendererAssets 'bridge-host\bridge.js'
$androidBridgeAsset = Join-Path $rendererAssets 'bridge-host\android.js'
$needsRenderer = $allowRendererRebuild -and (-not (Test-Path -LiteralPath $rendererIndex) -or
    -not (Test-Path -LiteralPath $bridgeAsset) -or -not (Test-Path -LiteralPath $androidBridgeAsset))
if ($allowRendererRebuild -and -not $needsRenderer -and (Test-Path -LiteralPath $rendererIndex)) {
    $rendererTime = (Get-Item -LiteralPath $rendererIndex).LastWriteTimeUtc
    $sourceRoot = Join-Path $projectRoot 'tapswoop-upstream\src'
    if (Test-Path -LiteralPath $sourceRoot) {
        $newestSource = Get-ChildItem -LiteralPath $sourceRoot -Recurse -File -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
        if ($newestSource -and $newestSource.LastWriteTimeUtc -gt $rendererTime) { $needsRenderer = $true }
    }
    $rendererInputs = @(
        $bridgeSource
        $androidBridgeSource
        (Join-Path $projectRoot 'scripts\build-renderer.mjs')
        (Join-Path $projectRoot 'tapswoop-upstream\index.html')
        (Join-Path $projectRoot 'tapswoop-upstream\vite.android.config.mjs')
        (Join-Path $androidRoot 'app\src\main\res\values\strings.xml')
    )
    foreach ($source in $rendererInputs) {
        if ((Test-Path -LiteralPath $source) -and
            (Get-Item -LiteralPath $source).LastWriteTimeUtc -gt $rendererTime) {
            $needsRenderer = $true
        }
    }
}
if ($needsRenderer) {
    Write-Host 'Renderer assets are missing or stale; building them first...'
    & node (Join-Path $projectRoot 'scripts\build-renderer.mjs')
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $rendererIndex)) {
        throw 'Could not build the renderer assets. Run node scripts/build-renderer.mjs, then retry.'
    }
}

# Gradle can report package tasks up-to-date when only assets changed, leaving
# the previous renderer in the APK/AAB. If the asset tree is newer than the
# requested output, drop that variant's asset-merge and packaging outputs so
# the next build re-merges and repackages. Kotlin and other incremental
# outputs are untouched. Release targets are handled exactly like debug:
# assembleRelease owns the release APK, bundleRelease owns the release AAB,
# and both share the mergeReleaseAssets output.
$packageTargets = @(
    @{
        Task = ':app:assembleDebug'
        Label = 'debug APK'
        Output = Join-Path $androidRoot 'app\build\outputs\apk\debug\app-debug.apk'
        Cleanup = @(
            (Join-Path $androidRoot 'app\build\intermediates\assets\debug\mergeDebugAssets'),
            (Join-Path $androidRoot 'app\build\intermediates\apk\debug')
        )
    },
    @{
        Task = ':app:assembleRelease'
        Label = 'release APK'
        Output = Join-Path $androidRoot 'app\build\outputs\apk\release\app-release.apk'
        Cleanup = @(
            (Join-Path $androidRoot 'app\build\intermediates\assets\release\mergeReleaseAssets'),
            (Join-Path $androidRoot 'app\build\intermediates\apk\release')
        )
    },
    @{
        Task = ':app:bundleRelease'
        Label = 'release AAB'
        Output = Join-Path $androidRoot 'app\build\outputs\bundle\release\app-release.aab'
        Cleanup = @(
            (Join-Path $androidRoot 'app\build\intermediates\assets\release\mergeReleaseAssets'),
            (Join-Path $androidRoot 'app\build\intermediates\bundle\release'),
            (Join-Path $androidRoot 'app\build\outputs\bundle\release\app-release.aab')
        )
    }
)
foreach ($target in $packageTargets) {
    if (@($Tasks) -notcontains $target.Task) { continue }
    $newestAsset = Get-ChildItem -LiteralPath $rendererAssets -Recurse -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
    $outputPath = $target.Output
    $outputTime = if (Test-Path -LiteralPath $outputPath) {
        (Get-Item -LiteralPath $outputPath).LastWriteTimeUtc
    } else {
        $null
    }
    if (-not $outputTime -or ($newestAsset -and $newestAsset.LastWriteTimeUtc -gt $outputTime)) {
        Write-Host "Renderer assets are newer than the $($target.Label); forcing repackage..."
        foreach ($path in @($target.Cleanup)) {
            Remove-Item -Recurse -Force $path -ErrorAction SilentlyContinue
        }
        Remove-Item -Force $outputPath -ErrorAction SilentlyContinue
    }
}

$signingRoot = Join-Path $androidRoot '.build-signing'
New-Item -ItemType Directory -Path $signingRoot -Force | Out-Null
$debugKey = Join-Path $signingRoot 'tapswoop-debug.keystore'
$existingDebugKey = Join-Path $userRoot '.android\debug.keystore'
if (-not (Test-Path -LiteralPath $debugKey)) {
    if (Test-Path -LiteralPath $existingDebugKey) {
        # Preserve the existing debug signature, so APK updates remain installable.
        Copy-Item -LiteralPath $existingDebugKey -Destination $debugKey
    } else {
        & (Join-Path $javaRoot 'bin\keytool.exe') -genkeypair -keystore $debugKey `
            -storepass android -keypass android -alias androiddebugkey `
            -dname 'CN=Android Debug,O=Android,C=US' -keyalg RSA -keysize 2048 -validity 10000
        if ($LASTEXITCODE -ne 0) { throw 'Could not generate the local debug signing key.' }
    }
}

$wrapperProperties = Get-Content -LiteralPath (Join-Path $androidRoot 'gradle\wrapper\gradle-wrapper.properties')
$versionLine = $wrapperProperties | Where-Object { $_ -match 'gradle-([\d.]+)-bin\.zip' }
$gradleVersion = [regex]::Match($versionLine, 'gradle-([\d.]+)-bin\.zip').Groups[1].Value
$gradlePattern = Join-Path $userRoot ".gradle\wrapper\dists\gradle-$gradleVersion-bin\*\gradle-$gradleVersion\bin\gradle.bat"
$gradleExecutable = Get-ChildItem -Path $gradlePattern -File -ErrorAction SilentlyContinue |
    Select-Object -First 1 -ExpandProperty FullName
if (-not $gradleExecutable) { $gradleExecutable = Join-Path $androidRoot 'gradlew.bat' }

$savedEnvironment = @{}
foreach ($name in @('JAVA_HOME', 'JAVA_TOOL_OPTIONS', 'GRADLE_USER_HOME', 'GRADLE_RO_DEP_CACHE', 'ANDROID_USER_HOME')) {
    $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}
try {
    $env:JAVA_HOME = $javaRoot
    $escapedUserRoot = $userRoot -replace '"', '\"'
    $userHomeOption = '-Duser.home="' + $escapedUserRoot + '"'
    $env:JAVA_TOOL_OPTIONS = "$env:JAVA_TOOL_OPTIONS $userHomeOption".Trim()
    $env:GRADLE_USER_HOME = Join-Path $androidRoot '.gradle-home'
    $existingCache = Join-Path $userRoot '.gradle\caches'
    if (Test-Path -LiteralPath $existingCache) { $env:GRADLE_RO_DEP_CACHE = $existingCache }
    $env:ANDROID_USER_HOME = Join-Path $androidRoot '.android-home'
    $arguments = @($Tasks) + @(
        '--console=plain', '--no-daemon', '--no-problems-report',
        '-Pkotlin.compiler.execution.strategy=in-process',
        "-PtapswoopDebugKeystore=$debugKey"
    )
    if ($Offline) { $arguments += '--offline' }
    Push-Location $androidRoot
    try {
        & $gradleExecutable @arguments
        $buildExitCode = $LASTEXITCODE
    } finally {
        Pop-Location
    }
} finally {
    foreach ($name in $savedEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process')
    }
}
exit $buildExitCode
