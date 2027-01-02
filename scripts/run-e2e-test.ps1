<#
.SYNOPSIS
    PhoneBridge 自动化端到端联调测试。

.DESCRIPTION
    用 PhoneBridge.TestHost（与 Desktop 相同的 Core/Audio/Video 后端，无 UI）作为 Windows 服务端，
    用 scripts\test\sim_phone.py 模拟 Android 手机按 PBCP v1 拨号，依次执行多个场景：
      A. 720p@30 全功能（视频 + 麦克风 + 扬声器回传）
      B. 640x480@30 基础功能（视频 + 麦克风）
      C. UDP 发现 + 全功能
      D. 错误 PIN 拒绝（安全校验）
    每个场景的真实实测数据写入 docs\test-reports\ 与 dist\e2e\。

.PARAMETER Port
    服务端端口，默认 47811。

.PARAMETER Pin
    Windows 端 PIN，默认 1234。

.PARAMETER Seconds
    每个场景持续时间（秒），默认 15 / 10 / 8。

.EXAMPLE
    .\scripts\run-e2e-test.ps1
#>
param(
    [int]$Port = 47811,
    [string]$Pin = "1234",
    [string]$Python = "python"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$hostExe = Join-Path $root "windows\PhoneBridge.TestHost\bin\Release\net8.0-windows\PhoneBridge.TestHost.exe"
$sim = Join-Path $root "scripts\test\sim_phone.py"
$outRoot = Join-Path $root "dist\e2e"
$reportDir = Join-Path $root "docs\test-reports"
if (-not (Test-Path $hostExe)) { throw "未找到 TestHost：$hostExe（请先执行 scripts\build-windows.ps1）" }
if (-not (Test-Path $sim)) { throw "未找到模拟手机脚本：$sim" }
New-Item -ItemType Directory -Force -Path $outRoot, $reportDir | Out-Null

# 生成一段测试音（440Hz 立体声 16bit WAV），用于在“扬声器回传”场景中让系统真实发声，WASAPI Loopback 才能捕获到非静音数据
function New-TestWav([string]$path, [int]$seconds = 40) {
    $rate = 48000; $ch = 2; $bytes = $rate * $ch * 2 * $seconds
    $ms = New-Object System.IO.MemoryStream
    $bw = New-Object System.IO.BinaryWriter($ms)
    $bw.Write([System.Text.Encoding]::ASCII.GetBytes("RIFF")); $bw.Write([int](36 + $bytes))
    $bw.Write([System.Text.Encoding]::ASCII.GetBytes("WAVEfmt ")); $bw.Write([int]16); $bw.Write([int16]1)
    $bw.Write([int16]$ch); $bw.Write([int]$rate); $bw.Write([int]($rate * $ch * 2)); $bw.Write([int16]($ch * 2)); $bw.Write([int16]16)
    $bw.Write([System.Text.Encoding]::ASCII.GetBytes("data")); $bw.Write([int]$bytes)
    $phase = 0.0; $step = 2.0 * [math]::PI * 440.0 / $rate
    for ($i = 0; $i -lt $rate * $seconds; $i++) {
        $v = [int16](6000 * [math]::Sin($phase)); $phase += $step
        $bw.Write($v); $bw.Write($v)
    }
    $bw.Flush(); [System.IO.File]::WriteAllBytes($path, $ms.ToArray()); $bw.Dispose(); $ms.Dispose()
}

$wav = Join-Path $outRoot "test-tone.wav"
New-TestWav $wav 60

function Start-Tone {
    try {
        $player = New-Object System.Media.SoundPlayer($wav)
        $player.PlayLooping()
        return $player
    } catch { return $null }
}

function Invoke-Scenario {
    param(
        [string]$Name, [string]$Title, [double]$Seconds, [string[]]$SimArgs,
        [switch]$ExpectReject, [switch]$PlayTone, [switch]$EnableVcam, [switch]$EnableVmic,
        [string]$SimPin = ""
    )
    Write-Host ""
    Write-Host "================ 场景 $Name : $Title ================"
    $dir = Join-Path $outRoot $Name
    if (Test-Path $dir) { Remove-Item $dir -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $hostLog = Join-Path $dir "testhost.log"
    $hostArgs = @("--port", "$Port", "--seconds", "$([int]($Seconds + 12))", "--pin", $Pin, "--out-dir", $dir, "--log", $hostLog, "--enable-speaker")
    if ($EnableVcam) { $hostArgs += "--enable-vcam" }
    if ($EnableVmic) { $hostArgs += "--enable-vmic" }
    $hostProc = Start-Process -FilePath $hostExe -ArgumentList $hostArgs -PassThru -WindowStyle Hidden
    Start-Sleep -Milliseconds 1500
    $tone = $null
    if ($PlayTone) { $tone = Start-Tone }
    $simOut = Join-Path $dir "sim_report.json"
    if (-not $SimPin) { $SimPin = $Pin }
    $simLog = Join-Path $dir "sim.log"
    $simArgsFull = @($sim, "--host", "127.0.0.1", "--port", "$Port", "--pin", $SimPin, "--seconds", "$Seconds", "--out", $simOut) + $SimArgs
    & $Python @simArgsFull *> $simLog
    $simExit = $LASTEXITCODE
    Get-Content $simLog -Tail 3 | ForEach-Object { Write-Host $_ }
    if ($tone) { try { $tone.Stop(); $tone.Dispose() } catch {} }
    try { $hostProc.WaitForExit(15000) | Out-Null; if (-not $hostProc.HasExited) { $hostProc.Kill() } } catch {}
    $report = $null
    if (Test-Path $simOut) { $report = Get-Content $simOut -Raw -Encoding UTF8 | ConvertFrom-Json }
    return [pscustomobject]@{
        Name = $Name; Title = $Title; ExitCode = $simExit; Dir = $dir; Report = $report
        HostLog = $hostLog; ExpectReject = [bool]$ExpectReject
    }
}

$results = @()
$results += Invoke-Scenario -Name "A_full_720p30" -Title "720p@30 全功能（视频+麦克风+扬声器回传）" -Seconds 15 `
    -SimArgs @("--video", "--mic", "--speaker", "--width", "1280", "--height", "720", "--fps", "30") -PlayTone -EnableVcam -EnableVmic
$results += Invoke-Scenario -Name "B_basic_480p30" -Title "640x480@30 基础（视频+麦克风）" -Seconds 10 `
    -SimArgs @("--video", "--mic", "--width", "640", "--height", "480", "--fps", "30") -EnableVcam -EnableVmic
$results += Invoke-Scenario -Name "C_discovery_full" -Title "UDP 发现 + 全功能（视频+麦克风+扬声器）" -Seconds 10 `
    -SimArgs @("--discover", "--video", "--mic", "--speaker", "--width", "1280", "--height", "720", "--fps", "30") -PlayTone
$results += Invoke-Scenario -Name "D_wrong_pin" -Title "错误 PIN 拒绝（安全校验）" -Seconds 6 `
    -SimArgs @("--video") -SimPin "0000" -ExpectReject

# ---------- 汇总 ----------
$summary = @()
foreach ($r in $results) {
    $rep = $r.Report
    $pass = $false; $note = ""
    if ($r.ExpectReject) {
        $code = $null
        if ($rep -and $rep.handshake) { $code = $rep.handshake.code }
        $pass = ($r.ExitCode -ne 0) -and ($code -eq "pin_invalid")
        $note = "handshake.code=$code (期望 pin_invalid)"
    } else {
        $pass = ($r.ExitCode -eq 0) -and ($rep -and $rep.ok)
        $note = if ($rep -and $rep.checks) { ($rep.checks.PSObject.Properties | ForEach-Object { "$($_.Name)=$($_.Value)" }) -join ", " } else { "无报告" }
    }
    $hostLogTail = ""
    if (Test-Path $r.HostLog) { $hostLogTail = (Get-Content $r.HostLog -Tail 25) -join "`n" }
    $summary += [pscustomobject]@{
        scenario = $r.Name
        title = $r.Title
        pass = $pass
        note = $note
        sim_exit = $r.ExitCode
        report = $rep
        host_log_tail = $hostLogTail
    }
}

$stamp = Get-Date -Format "yyyy-MM-dd HH:mm:ss"
$machine = "$env:COMPUTERNAME / $([System.Environment]::OSVersion.VersionString)"
$json = [pscustomobject]@{ timestamp = $stamp; machine = $machine; port = $Port; scenarios = $summary }
$jsonPath = Join-Path $reportDir "e2e-report.json"
$json | ConvertTo-Json -Depth 12 | Set-Content -Path $jsonPath -Encoding UTF8

Write-Host ""
Write-Host "================ 联调测试汇总 ================"
foreach ($s in $summary) {
    Write-Host ("[{0}] {1} — {2}" -f $(if ($s.pass) { "PASS" } else { "FAIL" }), $s.scenario, $s.title)
    Write-Host ("        {0}" -f $s.note)
    if ($s.report -and -not $s.report.ok) { Write-Host ("        sim reason: {0}" -f $s.report.reason) }
}
Write-Host ("报告: {0}" -f $jsonPath)
if ($summary | Where-Object { -not $_.pass }) { exit 1 } else { exit 0 }
