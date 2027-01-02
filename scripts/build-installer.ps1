<#
.SYNOPSIS
    使用 Inno Setup 编译 PhoneBridge Windows 安装包（Setup.exe）。

.DESCRIPTION
    前置条件：已执行 scripts\build-windows.ps1，存在 dist\PhoneBridge-win-x64。
    ISCC.exe 默认位于 E:\phonebridge-tools\InnoSetup\ISCC.exe（可用 -IsccPath 指定）。

.EXAMPLE
    .\scripts\build-installer.ps1
#>
param(
    [string]$IsccPath = "E:\phonebridge-tools\InnoSetup\ISCC.exe"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$iss = Join-Path $root "scripts\installer\PhoneBridge.iss"
$publishDir = Join-Path $root "dist\PhoneBridge-win-x64"

if (-not (Test-Path $IsccPath)) { throw "未找到 ISCC.exe：$IsccPath（请安装 Inno Setup 6）" }
if (-not (Test-Path (Join-Path $publishDir "PhoneBridge.exe"))) {
    throw "未找到 dist\PhoneBridge-win-x64\PhoneBridge.exe，请先执行 scripts\build-windows.ps1"
}

& $IsccPath $iss
if ($LASTEXITCODE -ne 0) { throw "Inno Setup 编译失败（exit $LASTEXITCODE）" }

$setup = Join-Path $root "dist\PhoneBridge-Setup-1.2.38.exe"
if (Test-Path $setup) { Write-Host ("安装包: {0}  ({1:N1} MB)" -f $setup, ((Get-Item $setup).Length / 1MB)) }
Write-Host "安装包构建完成。"
