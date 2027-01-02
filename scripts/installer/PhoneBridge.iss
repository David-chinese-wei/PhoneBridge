; PhoneBridge Windows Installer (Inno Setup 6)
; 由 scripts/build-installer.ps1 调用 ISCC 编译。
; 安装内容来自 dist\PhoneBridge-win-x64（dotnet publish 自包含产物）。

#define AppName "PhoneBridge"
#define AppVersion "1.2.37"
#define AppPublisher "点星科技 (Dianxing Tech)"
#define AppExe "PhoneBridge.exe"
#define SourceDir "..\..\dist\PhoneBridge-win-x64"

[Setup]
AppId={{7C1B5E4A-9D2F-4B8E-A3C6-2F1D8E9A0B7C}
AppName={#AppName}
AppVersion={#AppVersion}
AppPublisher={#AppPublisher}
AppCopyright=Copyright (C) 2026 点星科技 (Dianxing Tech)
DefaultDirName={autopf}\PhoneBridge
DefaultGroupName=PhoneBridge
DisableProgramGroupPage=yes
UninstallDisplayName={#AppName}
UninstallDisplayIcon={app}\{#AppExe}
OutputDir=..\..\dist
OutputBaseFilename=PhoneBridge-Setup-{#AppVersion}
SetupIconFile=phonebridge.ico
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=admin
MinVersion=10.0
; 中文说明（语言文件使用默认英文界面，产品名/描述为中文）
VersionInfoDescription=PhoneBridge 安装程序 - 手机外设互联（摄像头 / 麦克风 / 扬声器 / 触控板 / 键盘）
VersionInfoProductName={#AppName}
VersionInfoCompany={#AppPublisher}
VersionInfoVersion={#AppVersion}

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务:"

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\PhoneBridge"; Filename: "{app}\{#AppExe}"
Name: "{group}\触控板驱动管理"; Filename: "{app}\PhoneBridge.TouchpadDriver.exe"
Name: "{group}\卸载 PhoneBridge"; Filename: "{uninstallexe}"
Name: "{autodesktop}\PhoneBridge"; Filename: "{app}\{#AppExe}"; Tasks: desktopicon

[Registry]
; Windows 11 Media Foundation 虚拟摄像头（PhoneBridge Camera）的媒体源 COM 注册。
; 与程序内「注册摄像头」按钮写入的键完全一致；安装时自动完成，用户无需再手动点。
Root: HKLM; Subkey: "SOFTWARE\Classes\CLSID\{{A7F3C2E1-5B4D-4E6F-9A1B-2C3D4E5F6071}\InprocServer32"; ValueType: string; ValueName: ""; ValueData: "{app}\PhoneBridgeVCamSource.dll"; Flags: uninsdeletekey
Root: HKLM; Subkey: "SOFTWARE\Classes\CLSID\{{A7F3C2E1-5B4D-4E6F-9A1B-2C3D4E5F6071}\InprocServer32"; ValueType: string; ValueName: "ThreadingModel"; ValueData: "Both"

[Run]
; 放行 Wi-Fi 视频/控制(TCP 47811)、UDP 发现(UDP 47810)、UDP 低延迟音频(UDP 47812) 入站（参考 AndroidMic 防火墙放行）
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""PhoneBridge""" ; Flags: runhidden
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""PhoneBridge TCP 47811"" dir=in action=allow protocol=TCP localport=47811 profile=any"; Flags: runhidden
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""PhoneBridge UDP 47810"" dir=in action=allow protocol=UDP localport=47810 profile=any"; Flags: runhidden
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""PhoneBridge UDP 47812"" dir=in action=allow protocol=UDP localport=47812 profile=any"; Flags: runhidden
; Windows 11 虚拟摄像头由 Frame Server（LocalService）加载媒体源 DLL。
; 用户把程序装到自己的用户目录时，LocalService 默认无法遍历该目录，会导致 IMFVirtualCamera.Start 返回 E_ACCESSDENIED。
Filename: "{sys}\icacls.exe"; Parameters: """{app}"" /grant *S-1-5-19:(OI)(CI)RX /T /C /Q"; Flags: runhidden waituntilterminated
; 安装虚拟精确式触控板驱动（全自动；若失败不阻塞主程序安装，用户可稍后在设置页重试）
Filename: "{app}\PhoneBridge.TouchpadDriver.exe"; Parameters: "--install --silent --ignore-errors"; Flags: runhidden waituntilterminated
; 注册 DirectShow virtual camera（softcam，MIT）
Filename: "{sys}\regsvr32.exe"; Parameters: "/s ""{app}\softcam.dll"""; Flags: runhidden waituntilterminated
; 安装官方 VB-CABLE 基础版驱动（来源 www.vb-cable.com，Donationware，官方原包未修改）。
; 静默参数 -i -h 为 VB-Audio 官方 Setup 支持的无交互安装；已安装时跳过。
Filename: "{app}\vbcable\VBCABLE_Setup_x64.exe"; Parameters: "-i -h"; WorkingDir: "{app}\vbcable"; Flags: runhidden waituntilterminated; Check: NeedVBCable
Filename: "{app}\{#AppExe}"; Description: "启动 PhoneBridge"; Flags: nowait postinstall skipifsilent

[UninstallRun]
; 卸载驱动与清理（默认在程序文件删除前执行；失败不阻塞卸载）
Filename: "{app}\PhoneBridge.TouchpadDriver.exe"; Parameters: "--uninstall --silent --ignore-errors"; Flags: runhidden waituntilterminated skipifdoesntexist; RunOnceId: "UninstallTouchpadDriver"
; 卸载时尽力注销 softcam 虚拟摄像头并清理防火墙规则（需要管理员权限，失败忽略）
Filename: "{sys}\regsvr32.exe"; Parameters: "/u /s ""{app}\softcam.dll"""; Flags: runhidden waituntilterminated; RunOnceId: "UnregisterSoftcam"
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""PhoneBridge"""; Flags: runhidden; RunOnceId: "RemoveFirewallRules"

[Code]
function VBCableDriverInstalled: Boolean;
var
  FindRec: TFindRec;
begin
  Result := False;
  if FindFirst(ExpandConstant('{sys}\DriverStore\FileRepository\vbmmecable64*.inf_*'), FindRec) then
  begin
    Result := True;
    FindClose(FindRec);
  end;
end;

function NeedVBCable: Boolean;
begin
  Result := not VBCableDriverInstalled;
end;
