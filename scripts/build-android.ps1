<#
.SYNOPSIS
    构建 PhoneBridge Android Client（debug / release APK + 单元测试）。

.DESCRIPTION
    自动定位 JDK 17、Android SDK、Gradle：
      - JDK 优先使用 $env:JAVA_HOME，否则查找 E:\phonebridge-tools\jdk17\*
      - Android SDK 使用 $env:ANDROID_HOME，否则 %LOCALAPPDATA%\Android\Sdk
      - Gradle 优先使用本地 E:\phonebridge-tools\gradle\gradle-8.11.1，否则使用工程内 gradlew.bat
    产物复制到 <项目根>\dist\android\。

.PARAMETER Proxy
    可选 HTTP 代理（如 http://127.0.0.1:7890），用于下载 Maven 依赖。

.PARAMETER SkipTests
    跳过 JVM 单元测试。

.EXAMPLE
    .\scripts\build-android.ps1 -Proxy http://127.0.0.1:7890
#>
param(
    [string]$Proxy = "",
    [switch]$SkipTests
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$androidDir = Join-Path $root "android"
$distDir = Join-Path $root "dist\android"

function Find-Jdk {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) { return $env:JAVA_HOME }
    $base = "E:\phonebridge-tools\jdk17"
    if (Test-Path $base) {
        $dir = Get-ChildItem $base -Directory | Where-Object { Test-Path (Join-Path $_.FullName "bin\java.exe") } | Select-Object -First 1
        if ($dir) { return $dir.FullName }
    }
    return $null
}

$jdk = Find-Jdk
if (-not $jdk) { throw "未找到 JDK 17。请安装 JDK 17 并设置 JAVA_HOME（或放到 E:\phonebridge-tools\jdk17）。" }
$env:JAVA_HOME = $jdk

if (-not $env:ANDROID_HOME) {
    $sdkCandidates = @("$env:LOCALAPPDATA\Android\Sdk", "C:\Users\<user>\AppData\Local\Android\Sdk")
    foreach ($c in $sdkCandidates) { if (Test-Path (Join-Path $c "platforms")) { $env:ANDROID_HOME = $c; break } }
}
if (-not $env:ANDROID_HOME) { throw "未找到 Android SDK，请设置 ANDROID_HOME。" }

if (-not $env:GRADLE_USER_HOME -and (Test-Path "E:\phonebridge-tools\gradle-home")) {
    $env:GRADLE_USER_HOME = "E:\phonebridge-tools\gradle-home"
}

$localGradle = "E:\phonebridge-tools\gradle\gradle-8.11.1\bin\gradle.bat"
$gradle = if (Test-Path $localGradle) { $localGradle } else { Join-Path $androidDir "gradlew.bat" }
if (-not (Test-Path $gradle)) { throw "未找到 Gradle：$gradle" }

# 当工程位于含非 ASCII（中文）字符的路径时，Gradle 单元测试的 fork 进程会因类路径编码问题报
# ClassNotFoundException。这里自动创建一个 ASCII 路径的目录联接（junction）来执行构建；
# 文件仍位于原工程目录（联接是透明的）。
$buildAndroidDir = $androidDir
if ($root -match '[^\x00-\x7F]') {
    $linkRoot = "E:\phonebridge-build-link"
    if (-not (Test-Path $linkRoot)) {
        try {
            New-Item -ItemType Junction -Path $linkRoot -Target $root | Out-Null
            Write-Host "已创建 ASCII 目录联接: $linkRoot -> $root"
        } catch {
            Write-Warning "无法创建目录联接（$($_.Exception.Message)），将在原路径构建（单元测试可能因中文路径失败，可加 -SkipTests）。"
        }
    }
    if (Test-Path (Join-Path $linkRoot "android\app\build.gradle")) {
        $buildAndroidDir = Join-Path $linkRoot "android"
    }
}

$gradleArgs = @("-p", $buildAndroidDir, "--console=plain")
if ($Proxy) {
    $uri = [Uri]$Proxy
    $gradleArgs += "-Dhttp.proxyHost=$($uri.Host)", "-Dhttp.proxyPort=$($uri.Port)", "-Dhttps.proxyHost=$($uri.Host)", "-Dhttps.proxyPort=$($uri.Port)"
}

Write-Host "=============================================================="
Write-Host " PhoneBridge Android Build"
Write-Host " JAVA_HOME         : $env:JAVA_HOME"
Write-Host " ANDROID_HOME      : $env:ANDROID_HOME"
Write-Host " GRADLE_USER_HOME  : $(if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { '(default)' })"
Write-Host " Gradle            : $gradle"
Write-Host " 构建路径          : $buildAndroidDir"
Write-Host "=============================================================="

Push-Location $buildAndroidDir
try {
    if (-not $SkipTests) {
        & $gradle @gradleArgs testDebugUnitTest
        if ($LASTEXITCODE -ne 0) { throw "Android 单元测试失败（exit $LASTEXITCODE）" }
    }
    & $gradle @gradleArgs assembleDebug assembleRelease
    if ($LASTEXITCODE -ne 0) { throw "Android 构建失败（exit $LASTEXITCODE）" }
} finally {
    Pop-Location
}

New-Item -ItemType Directory -Force -Path $distDir | Out-Null
$debugApk = Join-Path $androidDir "app\build\outputs\apk\debug\app-debug.apk"
$releaseApk = Join-Path $androidDir "app\build\outputs\apk\release\app-release.apk"
if (Test-Path $debugApk) { Copy-Item $debugApk (Join-Path $distDir "PhoneBridge-1.2.34-debug.apk") -Force }
if (Test-Path $releaseApk) { Copy-Item $releaseApk (Join-Path $distDir "PhoneBridge-1.2.34-release.apk") -Force }

Get-ChildItem $distDir -Filter "*.apk" | ForEach-Object {
    Write-Host ("APK: {0}  ({1:N1} MB)" -f $_.FullName, ($_.Length / 1MB))
}
Write-Host "Android 构建完成。"
