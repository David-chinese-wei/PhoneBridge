# PhoneBridge 构建指南

本文说明如何在 Windows 上从零准备环境并构建 Android APK、Windows 便携版与 Windows 安装包。

## 1. 目录结构

```
PhoneBridge/
├── android/                     Android 客户端工程（Gradle 8.11.1 / AGP 8.7.3 / Java 17 编译，minSdk 23）
├── windows/                     Windows 客户端解决方案（.NET 8）
│   ├── PhoneBridge.Core         协议、TCP 服务端/会话、设备发现（无第三方依赖）
│   ├── PhoneBridge.Audio        NAudio：虚拟麦克风输出、WASAPI Loopback、
│   ├── PhoneBridge.Video        softcam 虚拟摄像头 P/Invoke、JPEG 解码
│   ├── PhoneBridge.Desktop      WPF 桌面应用（托盘/设置/日志）
│   ├── PhoneBridge.TestHost     无 UI 联调宿主
│   ├── PhoneBridge.Tests        xunit 单元测试
│   └── third-party/softcam/     softcam.dll（MIT 预编译）、softcam_installer.exe、LICENSE
├── protocol/                    PhoneBridge Core Protocol v1（protocol.md、message-schema.json）
├── scripts/                     一键构建脚本、安装包脚本、联调测试脚本
├── docs/                        架构 / 构建 / 兼容性 / 许可证审计 / 测试报告
├── third-party/LICENSES/        第三方许可证全文
└── dist/                        构建产物（APK、便携版 zip、安装包 exe）
```

## 2. 必需工具链

| 工具 | 版本 | 说明 |
|------|------|------|
| JDK | 17（Temurin 17.0.14 已验证） | 编译 Android（AGP 8.7.3 要求 JDK 17+） |
| Android SDK | Platform **android-34**、Build-Tools **34.0.0**（platform-tools 含 adb） | `compileSdk 34`；`minSdk 23`；**不要求**安装 android-23 平台 |
| Gradle | 8.11.1 | 工程含 wrapper，也可用本地安装版 |
| .NET SDK | 8.0（8.0.428 已验证） | 构建 Windows 客户端与测试 |
| Inno Setup | 6.x（6.7.4 已验证） | 仅打包 Windows 安装包时需要 |
| Python | 3.9+，含 Pillow | 仅自动化联调脚本 `scripts/test/sim_phone.py` 需要 |

> 说明：本机环境把工具装在 E 盘（`E:\phonebridge-tools\`）：`jdk17\jdk-17.0.14+7`、`gradle\gradle-8.11.1`、`gradle-home`（GRADLE_USER_HOME）、`dotnet`（.NET SDK）、`InnoSetup`。脚本会自动探测这些路径；换机器时用环境变量 `JAVA_HOME`、`ANDROID_HOME`、`GRADLE_USER_HOME` 覆盖即可。

## 3. 一键构建

```powershell
# 如访问外网需要代理（示例 7890 端口）
.\scripts\build-all.ps1 -Proxy http://127.0.0.1:7890
```

分步：

```powershell
.\scripts\build-android.ps1   -Proxy http://127.0.0.1:7890   # 单测 + debug/release APK → dist\android\
.\scripts\build-windows.ps1   -Proxy http://127.0.0.1:7890   # 编译 + 单测 + 自包含发布 + 便携 zip
.\scripts\build-installer.ps1                                 # Inno Setup → dist\PhoneBridge-Setup-1.0.0.exe
```

产物：

| 文件 | 说明 |
|------|------|
| `dist\android\PhoneBridge-1.0.0-release.apk` | 正式签名 APK（minSdk 23，targetSdk 34） |
| `dist\android\PhoneBridge-1.0.0-debug.apk` | 调试 APK |
| `dist\PhoneBridge-win-x64\` | Windows 自包含便携版目录（直接运行 `PhoneBridge.exe`） |
| `dist\PhoneBridge-1.0.0-win-x64-portable.zip` | 便携版压缩包 |
| `dist\PhoneBridge-Setup-1.0.0.exe` | Windows 安装包（开始菜单/桌面快捷方式、卸载） |

## 4. 手动构建（Android）

```powershell
$env:JAVA_HOME       = "E:\phonebridge-tools\jdk17\jdk-17.0.14+7"
$env:ANDROID_HOME    = "C:\Users\<user>\AppData\Local\Android\Sdk"
$env:GRADLE_USER_HOME= "E:\phonebridge-tools\gradle-home"   # 可选：把 Gradle 缓存与下载放 E 盘
cd android

# 使用本地 Gradle（推荐，无需再下载 Gradle 发行版）
& "E:\phonebridge-tools\gradle\gradle-8.11.1\bin\gradle.bat" testDebugUnitTest
& "E:\phonebridge-tools\gradle\gradle-8.11.1\bin\gradle.bat" assembleDebug assembleRelease
# 或者首次使用 wrapper（会自动下载 Gradle 8.11.1 到 GRADLE_USER_HOME）
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug assembleRelease
```

要点：

- `android/gradle.properties` 中的 `android.overridePathCheck=true` 用于允许工程位于含中文的路径；请勿删除。
- 若工程位于含中文的路径，`scripts/build-android.ps1` 会自动创建 ASCII 目录联接 `E:\phonebridge-build-link` 并在联接路径下执行 Gradle（文件仍保存在原目录），以避免 Gradle 单元测试 fork 进程因中文类路径报 `ClassNotFoundException`。手动执行时如遇该错误，也可自行 `New-Item -ItemType Junction -Path E:\pb-build -Target <工程根目录>` 后从 `E:\pb-build\android` 构建。
- 依赖仓库为 `google()` / `mavenCentral()`；Gradle 代理可通过 `GRADLE_USER_HOME\gradle.properties` 的 `systemProp.http(s).proxyHost/Port` 或命令行 `-Dhttp.proxyHost=...` 配置。
- 签名：`android/keystore/phonebridge.keystore`（alias `phonebridge`，storepass/keypass 均为 `phonebridge`）。这是开源项目自签名测试密钥，**不用于应用商店发布**；正式发布请替换为你自己的 keystore。

## 5. 手动构建（Windows）

```powershell
$dotnet = "E:\phonebridge-tools\dotnet\dotnet.exe"
$env:HTTP_PROXY  = "http://127.0.0.1:7890"   # 可选
$env:HTTPS_PROXY = "http://127.0.0.1:7890"

& $dotnet build windows\PhoneBridge.sln -c Release
& $dotnet test  windows\PhoneBridge.Tests\PhoneBridge.Tests.csproj -c Release --no-build
& $dotnet publish windows\PhoneBridge.Desktop\PhoneBridge.Desktop.csproj -c Release -r win-x64 `
    --self-contained true -p:PublishReadyToRun=false -o dist\PhoneBridge-win-x64
```

- `windows\third-party\softcam\*`（softcam.dll / softcam_installer.exe / LICENSE）会在构建时自动复制到输出目录。
- 自包含发布约 150 MB（含 .NET 8 运行时），目标机无需安装 .NET。
- 安装包：`& "E:\phonebridge-tools\InnoSetup\ISCC.exe" scripts\installer\PhoneBridge.iss`。

## 6. 自动化联调测试

```powershell
# 1) 启动无 UI 宿主（与 Desktop 相同的 Core/Audio/Video 后端）
$host = Start-Process "windows\PhoneBridge.TestHost\bin\Release\net8.0-windows\PhoneBridge.TestHost.exe" `
    -ArgumentList "--port","47811","--seconds","20","--pin","1234","--out-dir","dist\test-run","--log","dist\test-run\testhost.log" -PassThru

# 2) 模拟 Android 手机：发现 → 握手 → 发视频/麦克风 → 收电脑回传声音
python scripts\test\sim_phone.py --host 127.0.0.1 --port 47811 --pin 1234 --seconds 12 `
    --video --mic --speaker --width 1280 --height 720 --fps 30 --out dist\test-run\sim_report.json
```

也可使用 `.\scripts\run-e2e-test.ps1` 一次跑完多组场景并生成汇总报告（写入 `docs/test-reports/`）。

虚拟设备真实验证（需本机已安装 VB-CABLE 并已注册 softcam）：

```powershell
.\scripts\test\verify_virtual_devices.ps1   # 虚拟麦克风录音 RMS 分析 + ffmpeg 抓取 softcam 虚拟摄像头帧
```

结果写入 `docs/test-reports/virtual-devices-report.json` 与 `dist/e2e/virtual-devices/`。

## 7. 常见问题

| 现象 | 处理 |
|------|------|
| `Your project path contains non-ASCII characters` | 确认 `android/gradle.properties` 含 `android.overridePathCheck=true` |
| Gradle 下载依赖 TLS 握手失败 | 检查代理是否可用（`systemProp.https.proxyHost/Port`），或改用可用的镜像 |
| `未找到 .NET 8 SDK` | 将 .NET SDK 8 解压/安装到 `E:\phonebridge-tools\dotnet`，或安装到系统目录并确保 `dotnet --list-sdks` 有 8.0.x |
| 构建脚本报 `未找到 ISCC.exe` | 安装 Inno Setup 6 到 `E:\phonebridge-tools\InnoSetup`，或传 `-IsccPath` |
| APK 安装到 Android 6 提示解析错误 | 确认安装的是 `dist\android\PhoneBridge-1.0.0-release.apk`（minSdk 23，未启用仅高版本支持的压缩/格式） |
