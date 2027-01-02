<#
.SYNOPSIS
    构建 PhoneBridge Windows Client（.NET 8 WPF）：编译、单元测试、发布自包含便携版并打包 zip。

.DESCRIPTION
    - 自动定位 .NET 8 SDK（优先 E:\phonebridge-tools\dotnet\dotnet.exe）
    - 发布自包含 win-x64 到 dist\PhoneBridge-win-x64
    - 生成 dist\PhoneBridge-1.2.38-win-x64-portable.zip（含触控板驱动与一键安装/卸载脚本）

.PARAMETER Proxy
    可选 HTTP 代理（如 http://127.0.0.1:7890），用于 NuGet 还原。

.PARAMETER SkipTests
    跳过 xunit 单元测试。

.EXAMPLE
    .\scripts\build-windows.ps1 -Proxy http://127.0.0.1:7890
#>
param(
    [string]$Proxy = "",
    [switch]$SkipTests
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$winDir = Join-Path $root "windows"
$sln = Join-Path $winDir "PhoneBridge.sln"
$distRoot = Join-Path $root "dist"
$publishDir = Join-Path $distRoot "PhoneBridge-win-x64"

$dotnetCandidates = @("E:\phonebridge-tools\dotnet\dotnet.exe", "C:\Program Files\dotnet\dotnet.exe")
$pathDotnet = Get-Command dotnet -ErrorAction SilentlyContinue
if ($pathDotnet) { $dotnetCandidates += $pathDotnet.Source }
$dotnet = $null
foreach ($c in $dotnetCandidates) {
    if (Test-Path $c) {
        $sdks = & $c --list-sdks 2>$null
        if ($sdks -match "8\.0\.") { $dotnet = $c; break }
    }
}
if (-not $dotnet) { throw "未找到 .NET 8 SDK。请安装 .NET SDK 8 到 E:\phonebridge-tools\dotnet 或系统目录。" }

if ($Proxy) {
    $env:HTTP_PROXY = $Proxy
    $env:HTTPS_PROXY = $Proxy
}
$env:DOTNET_CLI_TELEMETRY_OPTOUT = "1"
$env:DOTNET_NOLOGO = "1"

if (-not (Test-Path $sln)) { throw "未找到解决方案：$sln" }

Write-Host "=============================================================="
Write-Host " PhoneBridge Windows Build"
Write-Host " dotnet : $dotnet"
Write-Host " solution : $sln"
Write-Host "=============================================================="

# Windows 11 Media Foundation 虚拟摄像头媒体源（C++/WinRT x64 Release）
# 先编译原生 DLL，Desktop.csproj 会把它复制到输出目录与发布目录。
$vcamProj = Join-Path $winDir "PhoneBridge.VCam\PhoneBridge.VCam.vcxproj"
if (Test-Path $vcamProj) {
    $msbuild = $null
    $vswhere = Join-Path ${env:ProgramFiles(x86)} "Microsoft Visual Studio\Installer\vswhere.exe"
    if (Test-Path $vswhere) {
        $found = & $vswhere -latest -products * -requires Microsoft.Component.MSBuild -find "MSBuild\**\Bin\MSBuild.exe" 2>$null | Select-Object -First 1
        if ($found) { $msbuild = $found }
    }
    foreach ($candidate in @("D:\BuildTools\MSBuild\Current\Bin\MSBuild.exe", "C:\Program Files\Microsoft Visual Studio\2022\BuildTools\MSBuild\Current\Bin\MSBuild.exe")) {
        if (-not $msbuild -and (Test-Path $candidate)) { $msbuild = $candidate }
    }

    if ($msbuild) {
        Write-Host "PhoneBridge.VCam: building native media source (x64 Release)..."
        & $msbuild $vcamProj /p:Configuration=Release /p:Platform=x64 /v:m /nologo
        if ($LASTEXITCODE -ne 0) { throw "PhoneBridge.VCam 编译失败（exit $LASTEXITCODE）" }
        $vcamDll = Join-Path $winDir "PhoneBridge.VCam\bin\Release\PhoneBridgeVCamSource.dll"
        if (-not (Test-Path $vcamDll)) { throw "未找到虚拟摄像头媒体源 DLL：$vcamDll" }
        Write-Host "PhoneBridge.VCam: $vcamDll"
    } else {
        Write-Warning "未找到 MSBuild，跳过 PhoneBridge.VCam 原生编译；将使用已有 Release DLL（若存在）。"
    }
}

& $dotnet build $sln -c Release --nologo
if ($LASTEXITCODE -ne 0) { throw "Windows 编译失败（exit $LASTEXITCODE）" }

if (-not $SkipTests) {
    $testProj = Join-Path $winDir "PhoneBridge.Tests\PhoneBridge.Tests.csproj"
    if (Test-Path $testProj) {
        & $dotnet test $testProj -c Release --no-build --nologo
        if ($LASTEXITCODE -ne 0) { throw "Windows 单元测试失败（exit $LASTEXITCODE）" }
    } else {
        Write-Warning "未找到 PhoneBridge.Tests，跳过测试。"
    }
}

# 就地覆盖发布（避免递归删除大目录触发安全策略；dotnet publish 会覆盖同名文件）
if (-not (Test-Path $publishDir)) { New-Item -ItemType Directory -Force -Path $publishDir | Out-Null }
$desktopProj = Join-Path $winDir "PhoneBridge.Desktop\PhoneBridge.Desktop.csproj"
& $dotnet publish $desktopProj -c Release -r win-x64 --self-contained true -p:PublishReadyToRun=false --nologo -o $publishDir
if ($LASTEXITCODE -ne 0) { throw "Windows 发布失败（exit $LASTEXITCODE）" }

# 驱动自动安装工具（发布到同一目录，复用自包含运行时 DLL，主程序设置页也可直接调用）
$driverToolProj = Join-Path $winDir "PhoneBridge.TouchpadDriver\PhoneBridge.TouchpadDriver.csproj"
& $dotnet publish $driverToolProj -c Release -r win-x64 --self-contained true -p:PublishReadyToRun=false --nologo -o $publishDir
if ($LASTEXITCODE -ne 0) { throw "驱动安装工具发布失败（exit $LASTEXITCODE）" }

# 触控板驱动包四件套（INF / DLL / CAT / CER），安装包自带，安装时自动安装、卸载时自动清理
$driverPrebuilt = Join-Path $root "drivers\windows\PhoneBridgeTouchpad\prebuilt"
$driverTarget = Join-Path $publishDir "touchpad-driver"
New-Item -ItemType Directory -Force -Path $driverTarget | Out-Null
foreach ($f in @("PhoneBridgeTouchpad.inf", "PhoneBridgeTP.dll", "PhoneBridgeTouchpad.cat", "PhoneBridgeTouchpad.cer")) {
    $src = Join-Path $driverPrebuilt $f
    if (-not (Test-Path $src)) { throw "缺少预编译驱动文件：$src（请先在 Linux/WSL 运行 drivers/windows/PhoneBridgeTouchpad/tools/build-driver.sh）" }
    Copy-Item $src $driverTarget -Force
}

# 便携版一键安装/卸载驱动脚本（用于不使用安装包的用户）
$installBat = @"
@echo off
chcp 65001 >nul
echo 正在安装 PhoneBridge 虚拟触控板驱动（请在弹出 UAC 提示时允许）...
"%~dp0PhoneBridge.TouchpadDriver.exe" --install
if errorlevel 1 (
    echo 安装失败，退出码 %errorlevel%。详细日志见 %ProgramData%\PhoneBridge\Logs\
) else (
    echo 安装成功！请重新连接手机触控板即可使用精确式触控板手势。
)
pause
"@
$uninstallBat = @"
@echo off
chcp 65001 >nul
echo 正在卸载 PhoneBridge 虚拟触控板驱动（请在弹出 UAC 提示时允许）...
"%~dp0PhoneBridge.TouchpadDriver.exe" --uninstall
if errorlevel 1 (
    echo 卸载失败，退出码 %errorlevel%。
) else (
    echo 卸载完成。
)
pause
"@
Set-Content -Path (Join-Path $publishDir "install-touchpad-driver.bat") -Value $installBat -Encoding UTF8
Set-Content -Path (Join-Path $publishDir "uninstall-touchpad-driver.bat") -Value $uninstallBat -Encoding UTF8

# 附带协议与许可证文档
foreach ($doc in @("README.md", "LICENSE", "protocol\protocol.md", "protocol\message-schema.json")) {
    $src = Join-Path $root $doc
    if (Test-Path $src) { Copy-Item $src $publishDir -Force }
}
$licDir = Join-Path $root "third-party\LICENSES"
if (Test-Path $licDir) { Copy-Item $licDir (Join-Path $publishDir "third-party-licenses") -Recurse -Force }
$docsDir = Join-Path $root "docs"
if (Test-Path $docsDir) { Copy-Item $docsDir (Join-Path $publishDir "docs") -Recurse -Force }

# 官方 VB-CABLE 基础版驱动包（原样不修改，随安装程序一起分发；来源 www.vb-cable.com，Donationware）
$vbCableZip = Join-Path $root "drivers\windows\VBCable\VBCABLE_Driver_Pack46.zip"
if (Test-Path $vbCableZip) {
    $vbCableDir = Join-Path $publishDir "vbcable"
    New-Item -ItemType Directory -Force -Path $vbCableDir | Out-Null
    Expand-Archive -Path $vbCableZip -DestinationPath $vbCableDir -Force
} else {
    Write-Host "警告：未找到 $vbCableZip，安装包将不包含 VB-CABLE 驱动" -ForegroundColor Yellow
}

# H.264 解码原生依赖（pbh264.dll + FFmpeg 运行库）：缺失时 Windows 端会自动退回 MJPEG，2K 高码率下代价很大
$ffmpegDir = Join-Path $root "third-party\ffmpeg-win-x64"
if (Test-Path $ffmpegDir) {
    $dlls = @(Get-ChildItem $ffmpegDir -Filter "*.dll" -ErrorAction SilentlyContinue)
    foreach ($dll in $dlls) { Copy-Item $dll.FullName $publishDir -Force }
    if ($dlls.Count -eq 0) {
        Write-Host "警告：$ffmpegDir 下没有 H.264 解码 DLL，Windows 端将退回 MJPEG（可运行 scripts/fetch-third-party.ps1 下载）" -ForegroundColor Yellow
    }
} else {
    Write-Host "警告：未找到 $ffmpegDir，Windows 端将退回 MJPEG（可运行 scripts/fetch-third-party.ps1 下载）" -ForegroundColor Yellow
}

$zip = Join-Path $distRoot "PhoneBridge-1.2.38-win-x64-portable.zip"
if (Test-Path $zip) { Remove-Item $zip -Force }
Compress-Archive -Path (Join-Path $publishDir "*") -DestinationPath $zip -CompressionLevel Optimal

$exe = Join-Path $publishDir "PhoneBridge.exe"
Write-Host ("便携版目录: {0}" -f $publishDir)
if (Test-Path $exe) { Write-Host ("主程序: {0}  ({1:N1} MB)" -f $exe, ((Get-Item $exe).Length / 1MB)) }
Write-Host ("便携版压缩包: {0}  ({1:N1} MB)" -f $zip, ((Get-Item $zip).Length / 1MB))
Write-Host "Windows 构建完成。"
