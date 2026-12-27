<#
.SYNOPSIS
    实测 PhoneBridge 两个 Windows 虚拟设备：
      1) 虚拟麦克风：TestHost 写 VB-CABLE 的 CABLE Input，用 ffmpeg 从 CABLE Output 真实录音，分析 RMS 是否收到手机 440Hz 正弦波；
      2) 虚拟摄像头：TestHost 向 softcam 送帧，用 ffmpeg 作为真实 DirectShow 消费端抓取 5 帧 PNG，分析画面是否非纯黑/有变化。
    前提：已安装 VB-CABLE（出现 "CABLE Output (VB-Audio Virtual Cable)"）并已注册 softcam（出现 "DirectShow Softcam"）。
    结果写入 dist\e2e\virtual-devices\ 与 docs\test-reports\virtual-devices-report.json。
#>
param(
    [int]$Port = 47811,
    [string]$Pin = "1234",
    [string]$Python = "python"
)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$hostExe = Join-Path $root "windows\PhoneBridge.TestHost\bin\Release\net8.0-windows\PhoneBridge.TestHost.exe"
$sim = Join-Path $root "scripts\test\sim_phone.py"
$outRoot = Join-Path $root "dist\e2e\virtual-devices"
$reportDir = Join-Path $root "docs\test-reports"
New-Item -ItemType Directory -Force -Path $outRoot, $reportDir | Out-Null
$env:Path = "$env:Path;C:\Users\<user>\AppData\Local\Microsoft\WinGet\Links"

function Wait-Exit([System.Diagnostics.Process]$p, [int]$timeoutMs) {
    try { if (-not $p.WaitForExit($timeoutMs)) { try { $p.Kill() } catch {} } } catch {}
}

# ---------------------------------------------------------------- 1) 虚拟麦克风
Write-Host "================ 虚拟麦克风：手机麦克风 -> CABLE Input -> ffmpeg 从 CABLE Output 录回 ================"
$dirMic = Join-Path $outRoot "vmic"
if (Test-Path $dirMic) { Remove-Item $dirMic -Recurse -Force }
New-Item -ItemType Directory -Force -Path $dirMic | Out-Null
$hostProc = Start-Process -FilePath $hostExe -ArgumentList @("--port", "$Port", "--seconds", "22", "--pin", $Pin, "--out-dir", $dirMic, "--log", (Join-Path $dirMic "testhost.log"), "--enable-vmic") -PassThru -WindowStyle Hidden
Start-Sleep -Milliseconds 1500
$simProc = Start-Process -FilePath $Python -ArgumentList @($sim, "--host", "127.0.0.1", "--port", "$Port", "--pin", $Pin, "--seconds", "10", "--mic", "--out", (Join-Path $dirMic "sim_report.json")) -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $dirMic "sim_stdout.log")
Start-Sleep -Milliseconds 3500
$wav = Join-Path $dirMic "vbcable_capture.wav"
$ff = Start-Process -FilePath "ffmpeg" -ArgumentList @("-y", "-hide_banner", "-loglevel", "error", "-f", "dshow", "-i", '"audio=CABLE Output (VB-Audio Virtual Cable)"', "-t", "5", "-ar", "48000", "-ac", "2", "`"$wav`"") -PassThru -WindowStyle Hidden -RedirectStandardError (Join-Path $dirMic "ffmpeg_capture.log")
$ff.WaitForExit(20000) | Out-Null
Wait-Exit $simProc 15000
Wait-Exit $hostProc 15000

$micAnalysis = & $Python -c @"
import json, wave, struct, math, sys
p = sys.argv[1]
try:
    w = wave.open(p, 'rb')
    ch, sw, rate, n = w.getnchannels(), w.getsampwidth(), w.getframerate(), w.getnframes()
    raw = w.readframes(n); w.close()
    vals = struct.unpack('<%dh' % (len(raw)//2), raw) if sw == 2 else []
    rms = math.sqrt(sum(v*v for v in vals)/max(1,len(vals)))
    peak = max((abs(v) for v in vals), default=0)
    print(json.dumps({'ok': True, 'channels': ch, 'sampleWidth': sw, 'rate': rate, 'frames': n, 'seconds': round(n/max(1,rate),2), 'rms': round(rms,1), 'peak': peak}))
except Exception as e:
    print(json.dumps({'ok': False, 'error': str(e)}))
"@ $wav
"mic capture analysis: $micAnalysis"
Write-Host "--- TestHost 虚拟麦克风日志 ---"
Select-String -Path (Join-Path $dirMic "testhost.log") -Pattern '虚拟麦克风|WASAPI|CABLE|虚拟设备' -Encoding UTF8 | Select-Object -First 6 | ForEach-Object { Write-Host $_.Line.Trim() }

# ---------------------------------------------------------------- 2) 虚拟摄像头
Write-Host ""
Write-Host "================ 虚拟摄像头：TestHost -> softcam -> ffmpeg 从 DirectShow Softcam 抓帧 ================"
$dirCam = Join-Path $outRoot "vcam"
if (Test-Path $dirCam) { Remove-Item $dirCam -Recurse -Force }
New-Item -ItemType Directory -Force -Path $dirCam | Out-Null
$hostProc2 = Start-Process -FilePath $hostExe -ArgumentList @("--port", "$Port", "--seconds", "22", "--pin", $Pin, "--out-dir", $dirCam, "--log", (Join-Path $dirCam "testhost.log"), "--enable-vcam") -PassThru -WindowStyle Hidden
Start-Sleep -Milliseconds 1500
$simProc2 = Start-Process -FilePath $Python -ArgumentList @($sim, "--host", "127.0.0.1", "--port", "$Port", "--pin", $Pin, "--seconds", "10", "--video", "--width", "640", "--height", "480", "--fps", "30", "--out", (Join-Path $dirCam "sim_report.json")) -PassThru -WindowStyle Hidden -RedirectStandardOutput (Join-Path $dirCam "sim_stdout.log")
Start-Sleep -Milliseconds 4000
$pattern = Join-Path $dirCam "vcam_%02d.png"
$ff2 = Start-Process -FilePath "ffmpeg" -ArgumentList @("-y", "-hide_banner", "-loglevel", "error", "-f", "dshow", "-video_size", "640x480", "-i", '"video=DirectShow Softcam"', "-frames:v", "5", "`"$pattern`"") -PassThru -WindowStyle Hidden -RedirectStandardError (Join-Path $dirCam "ffmpeg_capture.log")
$ff2.WaitForExit(20000) | Out-Null
Wait-Exit $simProc2 15000
Wait-Exit $hostProc2 15000

$camAnalysis = & $Python -c @"
import json, glob, sys
from PIL import Image, ImageStat
d = sys.argv[1]
files = sorted(glob.glob(d + '/vcam_*.png'))
frames = []
for f in files:
    img = Image.open(f).convert('RGB')
    st = ImageStat.Stat(img)
    frames.append({'file': f.split('\\\\')[-1].split('/')[-1], 'size': list(img.size), 'mean': [round(x,1) for x in st.mean], 'stddev': [round(x,1) for x in st.stddev]})
ok = len(frames) > 0 and any(sum(f['stddev'])/3 > 3 for f in frames)
print(json.dumps({'ok': ok, 'frameCount': len(frames), 'frames': frames}))
"@ $dirCam
"vcam capture analysis: $camAnalysis"
Write-Host "--- TestHost 虚拟摄像头日志 ---"
Select-String -Path (Join-Path $dirCam "testhost.log") -Pattern 'softcam|虚拟摄像头' -Encoding UTF8 | Select-Object -First 6 | ForEach-Object { Write-Host $_.Line.Trim() }

# ---------------------------------------------------------------- 汇总
$mic = $micAnalysis | ConvertFrom-Json
$cam = $camAnalysis | ConvertFrom-Json
$micPass = ($mic.ok -and $mic.seconds -ge 3 -and $mic.rms -gt 300)
$camPass = [bool]$cam.ok
""
"================ 汇总 ================"
"[{0}] 虚拟麦克风：录音 {1}s，RMS={2}，峰值={3}（阈值 RMS>300）" -f $(if($micPass){"PASS"}else{"FAIL"}), $mic.seconds, $mic.rms, $mic.peak
"[{0}] 虚拟摄像头：ffmpeg 作为消费端抓到 {1} 帧，首帧 stddev={2}" -f $(if($camPass){"PASS"}else{"FAIL"}), $cam.frameCount, $(if($cam.frames.Count -gt 0){ ($cam.frames[0].stddev -join '/') } else { 'n/a' })
$summary = [pscustomobject]@{
    timestamp = (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'); machine = "$env:COMPUTERNAME / $([System.Environment]::OSVersion.VersionString)"
    virtualMic = [pscustomobject]@{ pass = $micPass; analysis = $mic }
    virtualCamera = [pscustomobject]@{ pass = $camPass; analysis = $cam }
}
$summary | ConvertTo-Json -Depth 8 | Set-Content -Path (Join-Path $reportDir "virtual-devices-report.json") -Encoding UTF8
if (-not ($micPass -and $camPass)) { exit 1 }
