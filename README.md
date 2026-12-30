# PhoneBridge

**点星科技 · 免费开源 · 本地互联 · 手机与电脑外设共享**

> ## ⚠️ 项目状态：半成品（WIP / 公开测试版）
>
> 本仓库是**开发中的半成品**，公开用于学习、交流与测试，**不是稳定可用的成品**，请勿用于生产或关键场景。
>
> - 核心链路（摄像头 / 麦克风 / 扬声器）已能跑通；多链路分流、蓝牙 RFCOMM、双向音量、延迟优化等仍在调试中，行为可能变化。
> - 已知问题：高负载下延迟偏高、扬声器音频可能卡顿、音量同步偶发不一致、部分界面仍在调整。
> - 不提供任何明示或默示担保（包括适销性、特定用途适用性）。使用风险自负；远程控制、关机等操作请谨慎。
> - 安装包见本仓库 **Releases**（`v1.2.9`），源码在 `main` 分支。

PhoneBridge 让 Android 手机（最低 **Android 6.0 / API 23**）与 Windows 10/11 电脑通过 **Wi-Fi 局域网** 或 **USB 数据线** 互联，把手机变成电脑的：

- 📷 **摄像头**：手机摄像头 → 电脑实时预览 + 虚拟摄像头（可在 OBS / Zoom / Teams / 浏览器中选择）
- 🎤 **麦克风**：手机麦克风 → 电脑虚拟麦克风（配合免费驱动 VB-CABLE，系统应用可直接选用）
- 🔊 **扬声器**：电脑系统声音（WASAPI Loopback）→ 手机扬声器/耳机实时回放
- 🖱️ **触控板 + ⌨️ 电脑键盘**（v1.2.4 大改版）：
  - **触控板**：参考虚拟触控板界面重制，深色触控区 + 左侧快捷工具栏（剪贴板直发粘贴、Ctrl+X、Ctrl+Z、后退/前进 Alt+←/→）+ 右上灵敏度/旋转/键盘按钮 + 左/右键小按钮，支持多指触控与系统手势；安装包自带并**自动安装虚拟精确式触控板驱动**（也可无驱动降级）。
  - **电脑键盘**：与触控板同一模块内的独立分页，**直接调用手机默认输入法**打字上屏电脑（支持中文候选、英文、符号、emoji），附 Ctrl/Shift/Alt/Win 粘滞修饰键和 Esc/Tab/方向/F1–F12 特殊键条。
  - **跨系统识别与自动降级**：Windows 优先虚拟触控板驱动 → Win11 原生触控注入（`Build ≥ 22000`）→ `SendInput` 鼠标模拟；Linux 优先 `/dev/uinput` → X11 XTest；macOS 本期明确不支持（界面显示不支持，不报错不闪退）。

免费、开源、无账号、无云服务、无 Root、不依赖厂商云、不收集个人数据。双端均为原生应用（Android Java 原生 / Windows WPF .NET 8），**不是网页套壳**。

---

## 功能一览

| 能力 | Android 端 | Windows 端 |
|------|-----------|-----------|
| 连接 | Wi-Fi 自动发现 / 手动 IP:端口 / USB (`adb reverse`) / 监听模式 / 扫码配对 / PIN | 设备发现应答、配对二维码、手动 IP 直连手机、USB adb 自动检测与端口转发、PIN 校验、自动重连 |
| 视频 | Camera2 H.264 Surface 零拷贝硬编（非 LEGACY）+ 字节 NV12 批量写入回退 + MJPEG 兼容、Camera1 兼容、前后摄切换、闪光灯、480p/720p/1080p | 实时预览（旋转/镜像校正）、虚拟摄像头输出（softcam DirectShow）、FPS/码率显示 |
| 麦克风 | AudioRecord 16k/44.1k/48k 单声道 PCM16 | 接收 → 虚拟麦克风（NAudio WasapiOut → `CABLE Input`）、电平监测、真实设备状态 |
| 扬声器 | AudioTrack 48k/44.1k 立体声播放、音量调节 | WASAPI Loopback 捕获系统输出 → 重采样 PCM16 → 回传手机、电平监测 |
| 触控板 | 独立模块「触控板」分页：最多 5 触点采集、左侧快捷工具栏、折叠灵敏度面板、屏幕方向切换、左/右键轻点 | 驱动模式（自带 UMDF2 + 系统 VHF 精确触控板驱动，`0x61` → PTP Report）→ Win11 原生注入（修复句柄赋值）→ `SendInput` / Linux uinput / XTest |
| 电脑键盘 | 同一模块「键盘」分页：调用系统默认输入法（中文候选确认后上屏）+ 粘滞修饰键 + 电脑特殊键条（`0x62`） | Windows `SendInput` Unicode + 快捷键组合（支持中文/emoji）；Linux uinput/XTest；macOS 不支持 |
| 控制与状态 | 三通道独立开关、参数设置、运行状态、日志、权限引导 | 三模块开关、设置中心、实时性能（FPS/码率/RTT/丢帧/CPU/内存）、日志、系统托盘、开机启动、最小化到托盘 |

协议：**PhoneBridge Core Protocol v1**（`protocol/protocol.md`），帧版本化、通道复用、心跳/超时/自动重连、PIN 配对、幂等状态同步。

---

## 1.2.9 更新摘要

- **修复蓝牙链路「直接不可用」（Windows 11 + Android 6.0 重点兼容）**：
  - 电脑端 `BluetoothRfcommServer` 重写：绑定保护级别回退时重建 `StreamSocketListener`（旧版在同一半绑定 listener 上重试导致整个蓝牙服务启动失败）；同时注册 **PhoneBridge 自定义 UUID + 标准 SPP UUID `00001101-...`** 两套 SDP 服务，并开启无线电可被发现广播；启动前检查本机蓝牙适配器与开关状态。
  - 手机端 `BridgeConnection.bluetoothConnect()` 重写：改为按需逐个创建候选 socket，依次尝试加密/非加密（`createInsecureRfcommSocketToServiceRecord`）的自定义 UUID 与 SPP UUID，最后反射通道 1~4 兜底；Android 6.0 上无输入/显示能力的 Windows 蓝牙适配器不再因 secure link key 认证失败而连不上；单候选超时从 8s 降为 5s，蓝牙失败退避拉长避免线程堆积；提前校验系统配对状态并给出明确原因。
  - 新增「仅用蓝牙连接电脑」入口：蓝牙面板可一键以纯蓝牙主链路连接（不再被 Wi-Fi 主机地址校验拦截），也可把蓝牙作为 Wi-Fi/USB 之外的并行附加链路。
- **消除「蓝牙静默不可用」与多链路只显示一个的排查盲区**：
  - 电脑端概览页「设备与连接」新增 **蓝牙服务状态行**，直接显示就绪 / 部分就绪 / 启动失败原因（如未开蓝牙、无适配器、SDP 绑定失败）。
  - 手机端蓝牙面板显示最近一次蓝牙失败原因与配对提示；连接失败弹窗改为蓝牙专属文案，不再误报「请检查 IP、端口与网络」。
  - 双端版本统一升级 **1.2.9**（Android `versionCode 12`，APK 签名指纹不变可覆盖安装；Windows Setup exe / 便携包同步更新）。

## 1.2.8 更新摘要

- **修复帧率从初代约 20fps 掉到 3~4fps 的核心瓶颈**（重点适配 Windows 11 + Android 6.0 / API 23 老机，如红米 Pro）：
  - 根因 1：Camera2 在采集回调线程逐字节调用 `ByteBuffer.get()` 做 UV 交错（720p 每帧约 46 万次 JNI 调用），单帧转换耗时约 200ms；H.264 编码器又用逐字节 `ByteBuffer.put()` 给 MediaCodec 喂帧（每帧上百万次 JNI 调用）。现已全部改为「整行批量读写 + 纯 Java 数组处理」。
  - 根因 2：Surface 零拷贝硬编优先——Camera2 非 LEGACY 设备直接把画面输出到 `MediaCodec.createInputSurface()`（相机 → 硬编无 CPU 像素拷贝，参考 scrcpy `CameraCapture` / Grafika），双 target 失败自动退回单编码 Surface target，再退回字节 NV12（优先显式 `COLOR_FormatYUV420SemiPlanar`，兼容联发科 Android 6.0 编码器），最终兜底 MJPEG。
  - 根因 3：H.264 多链路跳动与关键帧风暴——旧版 `pendingVideo >= 4` 就跨链路切视频，PC 收到另一链路帧又抢占主视频源并 flush 解码器，陷入「丢帧→flush→等 IDR」死循环；同时每次丢帧新建线程刷 `requestKeyFrame`。现改为视频链路强粘滞 + 队列满只丢当前 P 帧（新 IDR 到达才清旧队列）+ 关键帧请求 500ms 限频合并 + PC 区分「解码器正常缓冲」与「真实解码错误」，不再因 `dec=0` 误清解码器。
  - 背压控制：手机端 Socket 发送缓冲从 2MB 降为 256KB，MJPEG 发送队列限 2 帧最新优先，编码器开启 100ms 自动补帧（`REPEAT_PREVIOUS_FRAME_AFTER`），GOP 2s 并支持按需 IDR。
- **修复多通道卡顿与连接方式显示**：
  - 电脑端「设备与连接」新增 **Wi-Fi / USB / 蓝牙 三路状态徽标**（绿色为在线、标注主链路），「连接方式」同时显示所有在线链路组合（如 `Wi-Fi + USB`），不再只显示单一连接方式。
  - 手机总览「连接电脑」卡片重做：Wi-Fi / USB / 蓝牙 按钮固定文字只切换面板，不再因文字变化跳动、不再点击就自动断开重连或清掉对方链路组合、不再一点蓝牙就跳到系统设置；蓝牙面板提供链路开关、App 内已配对设备选择与显式「去系统设置配对」小按钮；标题栏右侧恢复独立「监听」入口。
- **键盘与触控板借鉴开源项目增强兼容性**：
  - 键盘（参考 KDE Connect `KeyInputConnection` 与开源远程输入实践）：补 `finishComposingText` 语音/手写输入兜底；`IME_FLAG_NO_FULLSCREEN` 横屏不强制全屏输入框；Windows 端注入 `SendInput` Unicode 时临时 `ImmAssociateContext` 解绑前台窗口中文输入法上下文并在结束后恢复，避免中文被输入法吞字/改写，部分发送失败自动补发。
  - 触控板：确认触控事件已按最新状态单帧合并 + 定间隔发送（与 `galaxy-trackpad` 一致），电脑端优先 VHF 用户态精确触控板驱动（`VhfUm.dll` 桥接 `vhf.sys`，非内核直调），降级 Win11 原生注入 / SendInput。

## 开源参考与致谢

本版本在编码/传输/输入设计上参考了以下开源项目的公开实现思路（代码为本项目原生实现）：

- [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy)（Apache-2.0）：MediaCodec Surface 输入编码、按需 IDR、100ms 重复帧、发送端无大队列背压。
- [dkrivoruchko/ScreenStream](https://github.com/dkrivoruchko/ScreenStream)（MIT）：MJPEG 最新帧覆盖（conflated）队列与低延迟帧丢弃思想。
- [google/grafika](https://github.com/google/grafika) / [googlesamples/android-Camera2Video](https://github.com/googlesamples/android-Camera2Video)（Apache-2.0）：Camera2 多 target 会话与 Surface 输入配置顺序。
- [KDE/kdeconnect-android](https://github.com/KDE/kdeconnect-android)（GPL-2.0+，仅参考 `InputConnection` 回调交互行为）：手机调起系统输入法转发已提交文本的边界处理。
- [cameron-gutman/WinUHid](https://github.com/cameron-gutman/WinUHid)（MIT）与 [melih3774/Nexus](https://github.com/melih3774/Nexus)（Apache-2.0）：用户态 VHF（`VhfUm.dll`）精确触控板驱动架构参考（详见 `third-party` 驱动源码声明）。

## 1.2.4 更新摘要

- **虚拟触控板驱动 + 自动安装器 + 安装包自带**：
  - 自研 UMDF2 用户态驱动 `PhoneBridgeTP.dll` 配合 Windows 内置 VHF（`vhf.sys`）模拟标准 Precision Touchpad，**无需内核 `.sys`、无需关 Secure Boot、无需开启测试签名**；INF 已修复纯声明式并通过微软官方 `Inf2Cat` 校验（Errors: None），`.dll` 与 `.cat` 由项目自签名证书签名（私钥仅存开发机，仓库只放公钥 `.cer`）。
  - 新增独立自动安装程序 `PhoneBridge.TouchpadDriver.exe`：支持图形窗口与 `--install`/`--uninstall`/`--repair`/`--status`/`--silent` 命令行，非管理员自动 UAC 提权，自动导入证书到 `LocalMachine\Root` 和 `TrustedPublisher`、创建/复用 root 设备并绑定驱动；卸载时自动移除设备节点、`oem*.inf` 驱动包与精确匹配指纹的证书。
  - Inno 安装包新增默认勾选的「安装虚拟触控板驱动」任务（安装时自动执行、卸载时自动清理），开始菜单附带「触控板驱动管理」；便携包同样附带 `touchpad-driver/` 四件套与一键安装/卸载 `.bat`。
  - 电脑端 `TouchpadEngine` 重写自动降级链并修复两个关键 bug：旧版 `CreateSyntheticPointerDevice2(PT_TOUCHPAD)` 句柄未赋给 `_device` 导致原生模式失效、以及 Windows 10 未按 `Build >= 22000` 拦截误用 Win11 原生 API。
- **原生输入法电脑键盘**：新增协议消息 `0x62 KEYBOARD`（8 字节小端头 + UTF-8 文本或 VK 键码 + mods），双端按码点安全分片；`ImeEditText` 拦截 `InputConnection` 只把 `commitText` 已提交文本发到电脑，不重复、不丢字。断开连接自动 `ReleaseAll` 防卡键。
- 双端协议/应用版本统一升级 **1.2.4**（Android `versionCode 7`，APK 证书指纹与 1.2.3 完全一致，可直接覆盖安装）。

## 1.2.3 更新摘要

- **修复「已连接但零数据 / 手机开硬件开关电脑不响应」核心回归**（详情见提交说明与测试）。
- **修复 Lint 检出的真机隐患**：补充 `BLUETOOTH_SCAN` 权限声明与运行时权限检查（Android 12+ 蓝牙连接不再因权限抛 SecurityException）；修复 Android 6.0（API 23）上 APK 更新下载调用 API 24 `getContentLengthLong` 崩溃的问题；修复 Turkish 等系统语言下 `toLowerCase()` 区域化导致链路名解析异常。
- **修复 PC 选择 60 fps 被手机拒绝**的问题（`set_video_config` 帧率校验放宽到 5–120 fps）。
- **修复 H.264 解码误判**：SPS/PPS 参数集包不再计为解码失败，等待关键帧期间丢弃孤立 P 帧并主动请求 IDR。
- **新增触控板模块**：实现与算法参考并移植自开源项目 [Galaxy Trackpad](https://github.com/sansiuchicom/galaxy-trackpad)（MIT License，原版权保留于 `third-party/LICENSES/MIT-galaxy-trackpad.txt`），网络传输与 UI 为本项目原生集成。

## 仓库结构

```
PhoneBridge/
├── android/          Android 客户端（Java 原生，minSdk 23，Gradle 8.11.1 / AGP 8.7.3）
├── windows/          Windows 客户端（.NET 8：Core / Audio / Video / Desktop / TestHost / Tests）
├── protocol/         protocol.md（规范）、message-schema.json（消息结构）
├── scripts/          build-all.ps1 / build-android.ps1 / build-windows.ps1 / build-installer.ps1
│                     installer/（Inno Setup 脚本与图标）、test/sim_phone.py（自动化联调模拟手机）
├── docs/             ARCHITECTURE.md / BUILD.md / COMPATIBILITY.md / LICENSE_AUDIT.md / TEST_REPORT.md
├── third-party/      LICENSES/（第三方许可证全文）
└── dist/             本机构建产物（APK、Windows 便携版、Windows 安装包；不提交到 main，公开安装包见 Releases）
```

---

## 快速开始

### 1. 安装

- **Android**：安装 GitHub Releases 或 `binaries` 分支中的 `PhoneBridge-1.2.9.apk`（支持 Android 6.0 及以上）。也可在 App 顶栏「关于」中一键检查并下载更新。
- **Windows**：运行 GitHub Releases 或 `binaries` 分支中的 `PhoneBridge-Setup-1.2.9.exe`（含内置 ADB、H.264 解码库、虚拟触控板驱动与安装器，自包含 .NET 运行时）。驱动为自签名证书，安装时会导入本地计算机受信任根证书与发布者（仅影响本软件签名信任链）。

### 2. 让电脑把手机“当外设”（可选，按需）

| 目标 | 需要做的事 |
|------|-----------|
| 摄像头（预览） | 无需额外组件，连接后打开“摄像头”模块即可看到画面 |
| 虚拟摄像头（给 OBS/Zoom/Teams 用） | Windows 端“设置 → 虚拟设备 → 注册虚拟摄像头”（弹出 UAC 确认）。注册后任何支持 DirectShow 摄像头的应用（OBS 的“视频捕获设备”、Zoom、Teams、浏览器等）里会出现设备 **DirectShow Softcam**，选择它即可 |
| 虚拟麦克风（给系统/会议软件用） | 自行安装免费的 [VB-CABLE](https://vb-audio.com/Cable/)；PhoneBridge 会自动识别 VB-CABLE 的播放端点（兼容旧版 `CABLE Input` 与 Pack45 的 `CABLE Input (VB-Audio Virtual Cable)` 命名）并写入手机麦克风音频，应用中选择录音设备 `CABLE Output` |
| 电脑声音回传手机 | 无需额外组件，连接后打开“扬声器”模块即可 |

> 说明：PhoneBridge 不捆绑 VB-CABLE 驱动；未安装时界面会明确显示“未检测到 CABLE Input”，不会假装可用。OBS Virtual Camera 由 OBS 独占，本项目使用 MIT 协议的 softcam DirectShow 滤镜，两者不冲突。

### 3. 连接

**Wi-Fi**：手机与电脑连同一 Wi-Fi → 手机打开 PhoneBridge → “发现的电脑”里点选电脑（或输入电脑显示的 `IP:端口` 与 PIN）→ 点击连接；也可用手机“扫码配对”扫描电脑“设备”页的二维码。

**USB**（推荐更稳更低延迟）：手机开启“开发者选项 → USB 调试”并允许调试 → USB 连接电脑 → 手机连接方式选“USB”。Windows 端检测到 adb 设备后会自动执行 `adb reverse tcp:47811 tcp:47811`，手机连接 `127.0.0.1:47811`。

**PIN**：Windows 端首次运行自动生成 4 位随机 PIN（可在“设备”页查看/修改）。手机连接时需填写正确 PIN，连续 5 次错误断开。

### 4. 使用

连接成功后，在任一端独立打开 **摄像头 / 麦克风 / 扬声器** 三个开关即可，两端状态实时同步。

---

## 构建

见 [`docs/BUILD.md`](docs/BUILD.md)。一键构建：

```powershell
.\scripts\build-all.ps1 -Proxy http://127.0.0.1:7890
```

---

## 文档

| 文档 | 内容 |
|------|------|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 双端架构、端口与数据流、线程模型、虚拟设备真实边界、安全设计 |
| [docs/BUILD.md](docs/BUILD.md) | 工具链要求、脚本用法、手动构建、联调测试命令、常见问题 |
| [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md) | Android 6.0 (API 23) 兼容性报告（约束、静态检查、实机验证项） |
| [docs/LICENSE_AUDIT.md](docs/LICENSE_AUDIT.md) | 四个参考项目许可证与代码审计、第三方依赖清单、模块复用表 |
| [docs/TEST_REPORT.md](docs/TEST_REPORT.md) | 单元测试、自动化端到端联调实测数据、未验证项 |
| [protocol/protocol.md](protocol/protocol.md) | PhoneBridge Core Protocol v1 规范 |
| [protocol/message-schema.json](protocol/message-schema.json) | 协议消息 JSON Schema |

---

## 许可证

本项目以 **MIT License** 开源（见 [`LICENSE`](LICENSE)）。第三方组件与许可证见 [`docs/LICENSE_AUDIT.md`](docs/LICENSE_AUDIT.md) 与 [`third-party/LICENSES/`](third-party/LICENSES)。

---

## 2026-12-27 更新摘要

- **多链路并行**：Wi-Fi、USB（adb reverse）、蓝牙 RFCOMM 可同时在线；`HELLO.link`、`link_plan`、`link_status` 见 [protocol/protocol.md](protocol/protocol.md) §13。Android 端本机已配对电脑蓝牙可在「分流」页点击 MAC 框选择（显示名称+地址）。
- **通道 × 链路调度**：video / microphone / speaker 可各自选择允许链路，相机可分配更高额度；`audio_priority` 过载时优先音频。默认视频只走 Wi-Fi+USB，不把 720p 视频塞进 1.2Mbps 的蓝牙。
- **双向音量同步**：手机/电脑任一端调音量都会同步另一端；手机物理音量键与 Windows 键盘音量键（以及 Ctrl+Shift+↑/↓/M）均可映射。
- **性能指标**：优先使用 Windows PDH 计数器（与任务管理器同源）：CPU、内存、GPU、磁盘、网络；失败时回退 Win32。`pc_stats` 新字段见 protocol.md §13.3。
- **Windows 11 虚拟摄像头**：Media Foundation 虚拟摄像头 `PhoneBridge Camera`，可在 Windows 相机里选择（Win10 仍用 DirectShow softcam）；需在设置页点击注册。
- **手机端**：分流页重做为三通道激活中心（选通道 → 一键激活 → 显示真实状态）、链路卡片可横滑；六页布局压缩为一屏不裁切。


## 仓库分支结构

- `main`：最新源码（Android 客户端 + Windows 桌面端 + 协议 + 测试 + 构建脚本）。

> 编译 Windows 前需先准备第三方原生依赖（FFmpeg 解码库与官方 ADB，体积较大未直接入库）：
> 运行 `powershell -ExecutionPolicy Bypass -File scripts/fetch-third-party.ps1` 自动从 Release 下载解压即可。
- `release/1.2.1`：1.2.1 版本源码快照分支。
- `binaries`：**所有安装包统一存放的分支**（不含源码），按 `android/`、`windows/` 分目录集中存放各版本可安装的 APK 与 Windows 安装程序。
- GitHub Releases：与 `binaries` 同步的安装包下载入口，同时供 Android 客户端「关于 → 检查更新」在线升级使用。
