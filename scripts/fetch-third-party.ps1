# 下载 Windows 构建所需的第三方原生依赖（FFmpeg H.264 解码库 + 官方 ADB）并解压到仓库根目录
# 用法：powershell -ExecutionPolicy Bypass -File scripts/fetch-third-party.ps1 [-Repo owner/repo] [-Tag v1.2.1]
param(
    [string]$Repo = "David-chinese-wei/PhoneBridge",
    [string]$Tag  = "v1.2.15"
)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$assetName = "PhoneBridge-third-party-deps.zip"
$url = "https://github.com/$Repo/releases/download/$Tag/$assetName"
$tmp = Join-Path $env:TEMP $assetName
Write-Host "Downloading $url ..."
Invoke-WebRequest -Uri $url -OutFile $tmp -UseBasicParsing
Write-Host "Extracting to $root ..."
Expand-Archive -Path $tmp -DestinationPath $root -Force
Remove-Item $tmp -Force
Write-Host "Done. third-party/ffmpeg-win-x64 and third-party/platform-tools-win are ready."
