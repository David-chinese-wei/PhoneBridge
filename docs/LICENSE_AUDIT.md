# PhoneBridge 第三方依赖清单与许可证审计报告

- 项目：PhoneBridge（点星科技 / Dianxing Tech）
- 本项目许可证：MIT（见根目录 `LICENSE`）
- 审计日期：2026-12-26
- 审计范围：
  1. 任务书指定的四个开源参考项目（逐个检查 LICENSE 文件与真实代码，不只看 README）；
  2. PhoneBridge 自身构建产物中实际使用/随附的第三方代码与二进制；
  3. 仅作为外部可选软件、不随本项目分发的组件。

---

## 1. 四个参考项目的许可证与代码审计

### 1.1 PhoneCam — `GPUInAntarctica/PhoneCam`

| 项目 | 结论 |
|------|------|
| 许可证 | **MIT**（`LICENSE`，Copyright (c) 2026 GPUInAntarctica，1093 字节，标准 MIT 文本） |
| 代码位置（已克隆并阅读） | `app/src/main/java/com/example/phonecam/…`、`desktop/phonecam_client.py` |
| Android 技术栈 / 最低版本 | Kotlin + Jetpack Compose + CameraX；`app/build.gradle.kts` 中 `minSdk = 24`（Android 7.0）、`compileSdk = 36`、`targetSdk = 36` |
| 实际功能（代码确认） | 手机端内置手写 HTTP 服务器（`stream/StreamServer.kt` + `StreamingService.kt` 前台服务）：`GET /video.mjpeg`（MJPEG）、`/audio.wav`（44.1kHz mono PCM 分块）、`/snapshot.jpg`、`/status`、`POST /control?flip=|torch=`；`CameraStreamer.kt` CameraX 预览 NV21→旋转→JPEG；`MicStreamer.kt` AudioRecord 44.1kHz；`FrameHub.kt` 最新帧广播；`desktop/phonecam_client.py`（Python）用 `adb forward`（USB）或 Wi-Fi URL 拉流，在 Linux 映射 `v4l2loopback`、在 Windows 通过 **OBS Virtual Camera + VB-Cable** 映射虚拟设备；README 记录了国产 ROM 杀后台、USB 授权等实测坑。 |
| 是否满足 Android 6.0 | **否**：minSdk 24，且 CameraX/Compose 栈不面向 API 23。 |
| PhoneBridge 是否复用其代码 | **否（零代码复制）**。仅借鉴设计思路：MJPEG+PCM 的低复杂度推流、NV21→`YuvImage.compressToJpeg` 的零拷贝思路、USB `adb` 端口转发、Windows 侧“OBS 虚拟摄像头 + VB-Cable”组合的结论及其已知问题（后台被杀、授权）。 |
| 许可证义务 | 未复制代码，无附加义务；已在本文档声明来源与结论。 |

### 1.2 Owlmic — `diveshpatil9104/owlmic`

| 项目 | 结论 |
|------|------|
| 许可证 | **MIT**（`LICENSE`，Copyright (c) 2026 Divesh Patil，1090 字节） |
| 代码位置 | `android/`（Kotlin + Compose + C++ Oboe）、`shared/protocol/`、`docs/technical/protocol.md`、`scripts/packaging/windows/dependencies.json`、`desktop/`（Rust 2024 + Win32 Direct2D，README 与源码清单确认） |
| Android 最低版本 | `android/app/build.gradle.kts` 与 `android/core/build.gradle.kts`：`minSdk = 26`（Android 8.0）、`compileSdk = 37`、`targetSdk = 36` |
| 实际功能（代码/文档确认） | 三合一（麦克风、1080p60 摄像头、扬声器回传）；Wire Protocol v3：TCP 7653 控制帧（1B type + 3B 长度 + JSON）、UDP 7654 发现、UDP 7655 媒体；NIST P-256 握手 + HKDF + AES-256-GCM；Opus / RNNoise / 48kHz 音频；adb reverse / USB 网络共享 / Wi-Fi / 蓝牙 RFCOMM 四种载波；Windows 虚拟设备：Win11 `MFCreateVirtualCamera`（`owlmic_vcam.dll`）、Win10 DirectShow 回退 `softcam.dll`（其 `dependencies.json` 固定 `sha256 = 9D635E0A…F0B`）、VB-CABLE。 |
| 是否满足 Android 6.0 | **否**：minSdk 26，且依赖 Oboe/AAudio、CameraX 等；Rust 桌面端无源码可移植到 C#/Java 栈。 |
| PhoneBridge 是否复用其代码 | **否（零代码复制）**。借鉴：双向“任一端可切换功能状态并保持一致”的状态同步思想（其 `STATE` 消息）→ 本项目 `STREAM_STATE` 幂等规则；协议分层/版本化；对 `softcam.dll` 的来源交叉验证（其依赖清单与本项目取得的二进制 SHA-256 完全一致，证明该预编译 DLL 是被两个独立项目共同采用的同一上游产物）。 |
| 许可证义务 | 未复制代码；其依赖清单引用的 softcam.dll 溯源信息在本项目第三方许可中单独列明。 |

### 1.3 DroidCam — `xygt1/DroidCam`

| 项目 | 结论 |
|------|------|
| 许可证 | **GPL-3.0**（`LICENSE`，GNU GENERAL PUBLIC LICENSE Version 3，35823 字节） |
| 代码位置 | `DroidCamAndroid/app/src/main/java/com/droidcam/client/*.java`（Java，`minSdk 21`、`compileSdk 33`、`targetSdk 33`，`androidx.appcompat 1.6.1` + `material 1.9.0`）；`DroidCamServerUI/*.cs`（.NET 9 WinForms，`FFmpeg.AutoGen 6.1.0` + `NAudio 2.2.1` + `RNNoise.NET 1.0.0`） |
| 实际功能（代码确认） | Android：`H264Encoder.java`（MediaCodec H.264）、`UdpClient.java`（UDP 11111 PCM 16bit + 心跳）、`WebSocketClient.java`（52979 视频）、`DeviceDiscovery.java`、`StreamService.java` 前台服务；Windows：`ServerManager.cs` 接收 H.264（WebSocket）→ FFmpeg 解码 → 预览 + 可选 MJPEG HTTP 22222；UDP PCM → 降噪 → 输出 `VB-Audio Virtual Cable`；UDP 心跳双向在线检测。 |
| 是否满足 Android 6.0 | 是（minSdk 21），Java 原生。**但许可证不兼容**：GPL-3.0 具有传染性，复制其代码将导致整个 PhoneBridge 必须改用 GPL-3.0 并开源全部衍生作品。 |
| PhoneBridge 是否复用其代码 | **否（零代码复制、零链接）**。仅作为功能对照与方案验证阅读（发现+心跳超时+VB-Audio 输出思路）。本项目全部相关实现均为独立编写，协议、类名、结构均不相同。 |
| 许可证义务 | 未使用其代码，无 GPL 传染；本项目保持 MIT。**明确记录：禁止从本仓库复制任何代码/资源。** |

### 1.4 VCamdroid — `darusc/VCamdroid`

| 项目 | 结论 |
|------|------|
| 许可证 | **MIT**（`LICENSE`，Copyright (c) 2026 darusc，1084 字节） |
| 代码位置 | `android/`（Kotlin + CameraX 1.4.2 + `com.github.pedroSG94.RootEncoder` RTSP + MLKit 扫码，`minSdk = 28`、`compileSdk = 35`）；`windows/`（C++ / wxWidgets / FFmpeg / asio，Visual Studio 2022 工程，通过 `scCreateCamera`/`scSendFrame` 调用 **softcam**）；`client.py` |
| Android 最低版本 | `minSdk = 28`（Android 9.0），**不能**作为 Android 6.0 的基础依赖。 |
| 发行包实测 | GitHub Release `1.3.1` 的 `VCamdroid.zip`（29,900,472 字节）内含预编译 `softcam.dll`（69,632 字节，SHA-256 `9D635E0AF682A883C3C7D407513D47E59B0883771701B101216820DFCF997F0B`）、`softcam_installer.exe`（19,968 字节）、`scripts/install.bat`（`softcam_installer.exe register ..\softcam.dll`）等。 |
| PhoneBridge 是否复用其代码 | **否（零源码复制）**。仅将其作为 `softcam.dll` 预编译二进制的获取渠道之一；该二进制与 Owlmic 依赖清单中固定的 SHA-256 **完全一致**，上游为 `tshino/softcam`（MIT）。 |
| 许可证义务 | 复用其分发的 `softcam.dll` / `softcam_installer.exe` → 按 MIT 要求保留上游版权与许可声明：`windows/third-party/softcam/LICENSE`（Copyright (c) 2020 tshino），并随便携版、安装包一并分发；本报告列明来源、哈希。 |

### 1.5 四仓库结论汇总

| 仓库 | 许可证 | Android 最低版本 | 技术栈 | 代码复用 | 是否适合作为 Android 6.0 基础 |
|------|--------|------------------|--------|----------|-------------------------------|
| PhoneCam | MIT | API 24 | Kotlin/Compose/CameraX + Python | 无（仅思路） | 否 |
| Owlmic | MIT | API 26 | Kotlin/Compose/Oboe + Rust | 无（仅思路） | 否 |
| DroidCam | GPL-3.0 | API 21 | Java + .NET 9 WinForms | **无（许可证禁止混用）** | 代码可用但不可用于 MIT 项目 |
| VCamdroid | MIT | API 28 | Kotlin/CameraX/RootEncoder + C++ | 无源码；复用其分发的 softcam 二进制 | 否 |

**结论**：四个项目均不能直接作为 PhoneBridge 的代码基础（三个 API 高于 23，一个 GPL）。PhoneBridge 双端代码全部自行实现；仅按 MIT 条款复用上游 `tshino/softcam` 的预编译虚拟摄像头 DLL 及其安装器。

---

## 2. PhoneBridge 自身使用的第三方组件清单

### 2.1 Android APK（进入最终产物）

| 组件 | 版本 | 许可证 | 用途 | 分发方式 |
|------|------|--------|------|----------|
| `com.google.zxing:core` | 3.5.3 | Apache-2.0 | 二维码解码（扫码配对） | 编译进 APK（R8 不混淆） |
| Android Framework | 系统 API 23+ | Apache-2.0（AOSP） | 全部 UI/相机/音频/网络 | 不随 APK 分发 |

> 除 zxing core 外，Android 端**不依赖任何第三方库**（未使用 AndroidX、Kotlin 标准库、CameraX、MLKit、OkHttp 等）。

### 2.2 Android 构建与测试期（不进入 APK）

| 组件 | 版本 | 许可证 | 用途 |
|------|------|--------|------|
| Android Gradle Plugin | 8.7.3 | Apache-2.0 | 构建 |
| Gradle | 8.11.1 | Apache-2.0 | 构建 |
| JUnit | 4.13.2 | EPL-1.0 | JVM 单元测试 |
| Hamcrest Core | 1.3 | BSD-3-Clause | JUnit 传递依赖 |
| org.json | 20231013 | JSON License（Public Domain 风格） | 仅 JVM 单测中替代 Android 存根 |

### 2.3 Windows 便携版 / 安装包（进入最终产物）

| 组件 | 版本 | 许可证 | 用途 | 分发方式 |
|------|------|--------|------|----------|
| .NET 8 Windows Desktop Runtime | 8.0 | MIT | 自包含运行时 | `dotnet publish --self-contained` 打进便携版 |
| NAudio | 2.2.1 | MIT | WASAPI Loopback 捕获、`WasapiOut` 输出、`MMDeviceEnumerator` 枚举设备 | 随程序集分发 |
| QRCoder | 1.6.0 | MIT | 生成配对二维码 | 随程序集分发 |
| softcam.dll（tshino/softcam） | 0.1.0 | MIT | DirectShow 虚拟摄像头滤镜（`scCreateCamera`/`scSendFrame`/`scDeleteCamera`/`scIsConnected`） | `windows/third-party/softcam/softcam.dll`，随便携版与安装包分发，附 LICENSE |
| softcam_installer.exe（tshino/softcam 示例安装器） | 0.1.0 | MIT | 注册/注销 softcam.dll | 同上，附 LICENSE |

### 2.4 Windows 构建与测试期（不进入最终产物）

| 组件 | 版本 | 许可证 | 用途 |
|------|------|--------|------|
| .NET SDK | 8.0.428 | MIT | 构建 |
| xunit / xunit.runner.visualstudio | 2.x | Apache-2.0 | 单元测试 |
| Microsoft.NET.Test.Sdk | 17.x | MIT | 单元测试宿主 |

### 2.5 外部可选软件（**不随本项目分发**）

| 组件 | 许可证/性质 | 说明 |
|------|-------------|------|
| VB-CABLE Virtual Audio Device（VB-Audio） | 免费捐赠软件（闭源驱动） | 用户自行安装；PhoneBridge 仅检测 `CABLE Input` 渲染设备并写入 PCM，使 Windows 应用可从 `CABLE Output` 采集到手机麦克风。未安装时 UI 明确显示“未检测到 CABLE Input”，不会假装可用。 |
| OBS Studio（可选） | GPL-2.0 | 可作为“消费端”在 OBS 中选择 PhoneBridge 虚拟摄像头；OBS Virtual Camera 由 OBS 进程独占，本项目不注入、不依赖。 |
| Inno Setup 6.7.4 | Inno Setup License | 仅作为编译安装包的工具，不随产物分发。 |
| adb（Android SDK Platform-Tools） | Apache-2.0 | 本机已有；用于 USB `adb reverse/forward` 端口转发，不从本项目分发。 |

---

## 3. 模块复用表

| 模块 | 来源/实现方式 | 说明 |
|------|---------------|------|
| PBCP v1 帧协议、消息 schema | 自研 | 24 字节大端头 + JSON/二进制负载；参考 Owlmic 协议分层与双向状态同步思想，未复制代码 |
| TCP 多路复用、有界队列、心跳、重连 | 自研（Java / C# 各一份） | 按 protocol.md 独立实现 |
| UDP 发现（47810） | 自研 | 参考 DroidCam 发现流程思路，代码独立 |
| Android 相机采集（Camera1 + Camera2） | 自研 Java | PhoneCam 的 CameraX 不兼容 API 23；仅借鉴 NV21→`YuvImage.compressToJpeg` 思路 |
| Android 音频采集/播放 | 自研 Java（AudioRecord / AudioTrack） | 标准 framework API |
| Android 扫码 UI | 自研 + zxing core（Apache-2.0） | 使用 Camera1 预览帧解码 QR |
| Android 前台服务 / UI | 自研（framework View，无 AndroidX） | 深色科技风 |
| Windows Core（协议/服务端/会话/发现） | 自研 C#（无第三方依赖） | 与 Android 端字节级一致 |
| Windows 音频（虚拟麦克风、Loopback） | 自研 C# + NAudio（MIT） | 目标设备自动匹配 VB-CABLE |
| Windows 虚拟摄像头封装 | 自研 C# P/Invoke 封装 + softcam.dll（MIT 预编译二进制） | 0 行 C++ 重写；通过公开 C API 调用 |
| Windows 二维码 | QRCoder（MIT） | — |
| Windows UI / 托盘 / 安装包 | 自研 WPF + WinForms NotifyIcon；Inno Setup 脚本自研 | 非网页套壳 |

---

## 4. 合规声明

1. 本项目**未复制** PhoneCam、Owlmic、DroidCam、VCamdroid 的任何源代码或资源文件；DroidCam（GPL-3.0）仅作阅读研究，避免任何许可证混合风险。
2. 本项目复用的第三方二进制仅 `softcam.dll` 与 `softcam_installer.exe`（上游 `tshino/softcam`，MIT）；版权声明与许可全文保存在 `windows/third-party/softcam/LICENSE`，并随 Windows 便携版与安装包分发。
3. `third-party/LICENSES/` 目录汇总本项目全部第三方许可证文本；构建产物内亦随附相关声明。
4. 本项目不收集用户数据、不上传音视频到云端、不包含遥测/统计 SDK。
5. 本报告中的版本号、minSdk、许可证类型均来自对仓库实际文件（`LICENSE`、`build.gradle(.kts)`、源码与发行包）的读取与检索，而非 README 声明。
