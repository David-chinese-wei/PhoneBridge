<#
.SYNOPSIS
    一键构建 PhoneBridge 全部交付物：Android APK、Windows 便携版、Windows 安装包。

.EXAMPLE
    .\scripts\build-all.ps1 -Proxy http://127.0.0.1:7890
#>
param(
    [string]$Proxy = "",
    [switch]$SkipTests
)

$ErrorActionPreference = "Stop"
$scripts = $PSScriptRoot

Write-Host ">>> [1/3] Android APK"
& (Join-Path $scripts "build-android.ps1") -Proxy $Proxy -SkipTests:$SkipTests
if ($LASTEXITCODE -ne 0) { throw "Android 构建失败" }

Write-Host ">>> [2/3] Windows 便携版"
& (Join-Path $scripts "build-windows.ps1") -Proxy $Proxy -SkipTests:$SkipTests
if ($LASTEXITCODE -ne 0) { throw "Windows 构建失败" }

Write-Host ">>> [3/3] Windows 安装包"
& (Join-Path $scripts "build-installer.ps1")
if ($LASTEXITCODE -ne 0) { throw "安装包构建失败" }

Write-Host ""
Write-Host "==================== 构建产物 ===================="
$distDir = Join-Path (Split-Path -Parent $scripts) "dist"
Get-ChildItem $distDir -File | Sort-Object Name | ForEach-Object {
    Write-Host ("{0,-48} {1,8:N1} MB" -f $_.Name, ($_.Length / 1MB))
}
Get-ChildItem (Join-Path $distDir "android") -File -ErrorAction SilentlyContinue | Sort-Object Name | ForEach-Object {
    Write-Host ("android\{0,-40} {1,8:N1} MB" -f $_.Name, ($_.Length / 1MB))
}
