; PhoneBridge Windows Installer (Inno Setup 6)
; 由 scripts/build-installer.ps1 调用 ISCC 编译。
; 安装内容来自 dist\PhoneBridge-win-x64（dotnet publish 自包含产物）。

#define AppName "PhoneBridge"
#define AppVersion "1.0.0"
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
VersionInfoDescription=PhoneBridge 安装程序 - 手机外设互联（摄像头 / 麦克风 / 扬声器）
VersionInfoProductName={#AppName}
VersionInfoCompany={#AppPublisher}
VersionInfoVersion={#AppVersion}

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务:"

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\PhoneBridge"; Filename: "{app}\{#AppExe}"
Name: "{group}\卸载 PhoneBridge"; Filename: "{uninstallexe}"
Name: "{autodesktop}\PhoneBridge"; Filename: "{app}\{#AppExe}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AppExe}"; Description: "启动 PhoneBridge"; Flags: nowait postinstall skipifsilent

[UninstallRun]
; 卸载时尽力注销 softcam 虚拟摄像头（需要管理员权限，失败忽略）
Filename: "{app}\third-party\softcam\softcam_installer.exe"; Parameters: "unregister ""{app}\third-party\softcam\softcam.dll"""; Flags: runhidden; RunOnceId: "UnregisterSoftcam"
