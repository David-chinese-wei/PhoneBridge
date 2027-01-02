# PhoneBridge

**点星科技 · 免费开源 · 本地互联 · 手机与电脑外设共享**

> ## ⚠️ 项目状态：半成品（WIP / 公开测试版）
>
> 本仓库是**开发中的半成品**，公开用于学习、交流与测试，**不是稳定可用的成品**，请勿用于生产或关键场景。
>
> - 核心链路（摄像头 / 麦克风 / 扬声器）已能跑通；多链路分流、蓝牙 RFCOMM、双向音量、延迟优化等仍在调试中，行为可能变化。
> - 已知问题：高负载下延迟偏高、极端网络抖动仍可能造成音频欠载、音量同步偶发不一致、部分界面仍在调整。
> - 不提供任何明示或默示担保（包括适销性、特定用途适用性）。使用风险自负；远程控制、关机等操作请谨慎。
> - 安装包见本仓库 **Releases**（`v1.2.38`：Windows Setup.exe + Android APK，驱动已内置），源码在 `main` 分支。

PhoneBridge 让 Android 手机（最低 **Android 6.0 / API 23**）与 Windows 10/11 或 Linux 电脑通过 **Wi-Fi 局域网** 或 **USB 数据线** 互联，把手机变成电脑的：

- 📷 **摄像头**：手机摄像头 → 电脑实时预览 + 虚拟摄像头（可在 OBS / Zoom / Teams / 浏览器中选择）
- 🎤 **麦克风**：手机麦克风 → 电脑虚拟麦克风（Windows 安装程序会自动安装 VB-CABLE 基础版驱动，系统应用可直接选用）
- 🔊 **扬声器**：电脑系统声音（WASAPI Loopback）→ 手机扬声器/耳机实时回放
- 🖱️ **触控板 + ⌨️ 电脑键盘**（v1.2.4 大改版）：
  - **触控板**：参考虚拟触控板界面重制，深色触控区 + 左侧快捷工具栏（剪贴板直发粘贴、Ctrl+X、Ctrl+Z、后退/前进 Alt+←/→）+ 右上灵敏度/旋转/键盘按钮 + 左/右键小按钮，支持多指触控与系统手势；安装包自带并**自动安装虚拟精确式触控板驱动**（也可无驱动降级）。
  - **电脑键盘**：与触控板同一模块内的独立分页，**直接调用手机默认输入法**打字上屏电脑（支持中文候选、英文、符号、emoji），附 Ctrl/Shift/Alt/Win 粘滞修饰键和 Esc/Tab/方向/F1–F12 特殊键条。
  - **跨系统识别与自动降级**：Windows 优先虚拟触控板驱动 → Win11 原生触控注入（`Build ≥ 22000`）→ `SendInput` 鼠标模拟；Linux 优先 `/dev/uinput` → X11 XTest；macOS 本期明确不支持（界面显示不支持，不报错不闪退）。

免费、开源、无账号、无云服务、无 Root、不依赖厂商云、不收集个人数据。三端均为原生应用（Android Java 原生 / Windows WPF .NET 8 / Linux Avalonia .NET 8），**不是网页套壳**。

---

## 功能一览

| 能力 | Android 端 | Windows 端 |
|------|-----------|-----------|
| 连接 | Wi-Fi 自动发现 / 手动 IP:端口 / USB (`adb reverse`) / 监听模式 / 扫码配对 / PIN | 设备发现应答、配对二维码、手动 IP 直连手机、USB adb 自动检测与端口转发、PIN 校验、自动重连 |
| 视频 | Camera2 H.264 Surface 零拷贝硬编（非 LEGACY）+ 字节 NV12 批量写入回退 + MJPEG 兼容、Camera1 兼容、前后摄切换、闪光灯、480p/720p/1080p | 实时预览（旋转/镜像校正）、虚拟摄像头输出（softcam DirectShow）、FPS/码率显示 |
| 麦克风 | AudioRecord 16k/44.1k/48k 单声道 PCM16 | 接收 → 虚拟麦克风（NAudio WasapiOut → `CABLE Input`）、电平监测、真实设备状态 |
| 扬声器 | AudioTrack 48k/44.1k 立体声播放、音量调节 | WASAPI Loopback 捕获系统输出 → 重采样 PCM16 → 回传手机、电平监测 |
| 触控板 | 独立模块「触控板」分页：最多 5 触点采集、左侧快捷工具栏、折叠灵敏度面板、屏幕方向切换、左/右键轻点 | 驱动模式（自带 UMDF2 + 系统 VHF 精确触控板驱动，`0x61` → PTP Report）→ Win11 原生注入（修复句柄赋值）→ `SendInput` / Linux uinput / XTest |
| 电脑键盘 | 同一模块「键盘」分页：调用系统默认输入法（中文候选确认后上屏）+ 粘滞修饰键 + 一键快捷键槽位（预置 Ctrl+A/C/V/X/Z 等 + 6 个自定义槽，长按编辑）+ 电脑特殊键条（`0x62`） | Windows `SendInput` Unicode + 快捷键组合（支持中文/emoji）；Linux uinput/XTest；macOS 不支持 |
| 控制与状态 | 三通道独立开关、参数设置、运行状态、日志、权限引导 | 三模块开关、设置中心、实时性能（FPS/码率/RTT/丢帧/CPU/内存）、日志、系统托盘、开机启动、最小化到托盘 |
| 截屏与剪贴板 | 一键请求电脑截屏并自动保存到手机相册；手机复制 → 电脑剪贴板，电脑复制 → 手机剪贴板 | 抓取主屏 JPEG 回传 `screenshot_data`；监听系统剪贴板并同步到手机，收到手机文本写入系统剪贴板 |
| 多链路分流 | 「分流」页配置 Wi-Fi / USB / 蓝牙链路与摄像头 / 麦克风 / 扬声器三通道的多对多额度；音频优先、过载时控制 > 音频 > 视频 | 按链路维护并行会话（`LinkPlan` + `ChannelScheduler`），蓝牙 RFCOMM、双向音量同步与键盘音量键映射 |
| 米家智能家居 | 「米家」页扫码登录、设备列表、开关控制；二维码过期自动更新 | 「米家」页共用同一云端凭证，设备列表与开关状态与手机端双向实时同步 |

协议：**PhoneBridge Core Protocol v1**（`protocol/protocol.md`），帧版本化、通道复用、心跳/超时/自动重连、PIN 配对、幂等状态同步。

---

## 更新日志

> **全部发布版本（1.0.0 → 1.2.38）的完整更新说明统一写在 [CHANGELOG.md](CHANGELOG.md)**，一个版本都不遗漏，按时间倒序排列。
> GitHub Releases 对应版本的正文与该文件保持一致，App 内「关于 → 检查更新 / 完整日志」可直接阅读。

### 1.2.38（2027-01-03，最新）

- **修复米家设备列表读不到（根因修复）**：`api.io.mi.com` 对扫码登录会话只接受新版 **HMAC-SHA256 明文协议**——签名串为 `{uri}&{signed_nonce}&{nonce}&data={明文}`（`uri` 带前导斜杠），`signed_nonce = SHA256(b64decode(ssecurity) + b64decode(nonce))`，表单只提交 `_nonce` / `data`（明文）/ `signature`，并对齐 iOS 端 UA 与 `serviceToken; userId; PassportDeviceId` cookie。旧版 RC4 协议（`rc4_hash__` + 密文 data + SHA1 串签）一律返回 `{"code":0,"message":"invalid signature"}`；因 `code=0` 会被误判成功，设备列表最终静默显示为 0 台。现已切换到新版协议，实测账号下 20 台设备全部可读、开关属性读取正常。
- **修复 `code=0` 被静默吞掉**：请求层原先只在 `code != 0` 时抛异常，`code == 0` 但字段缺失时静默跳过，导致所有失败都表现为「0 台设备」。现在统一按失败抛错并回传真实原因，同时兼容 `result` 为二次 JSON 编码字符串的返回形态。
- **手机端米家页交互卡顿（性能修复）**：原先收到设备列表后会对每台设备各发一条 `mijia_get`，电脑端逐台串行请求米家云端（20 台设备需 20 次往返、约 6.4 秒），每条属性回包又触发手机端整页 `removeAllViews` 全量重建 20 行，6 秒内反复重渲 8 次以上，导致页面交互发涩。现在电脑端用 `/miotspec/prop/get` 的 params 数组**一次批量**回读全部设备开关属性，随列表一并回传（`hasPower` / `power`），手机端不再逐台拉取，列表一次渲染到位。
- **电脑端米家页显示「设备（0）」**：切页时向米家云端的请求遇到网络抖动会悬挂，而页面无任何提示就一直显示默认的 0 台。现在 `MiJiaService` 增加设备列表缓存，切页先用缓存秒开（标题标注「缓存」）再后台刷新；读取中显示「正在读取米家设备列表…」，失败时保留缓存列表而不再闪回 0 台。
- 版本号统一升至 `1.2.38`（Android `versionCode 41`）；Windows 147 项单测、Android 97 项单测全通过，真机 Redmi Pro 实测电脑端回传「20 台，开关状态 8 台」，手机端 20 台设备与开关状态一次渲染到位。

> 更早版本的完整日志见 [CHANGELOG.md](CHANGELOG.md)。

## 开源参考与致谢

本版本在编码/传输/输入设计上参考了以下开源项目的公开实现思路（代码为本项目原生实现）：

- [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy)（Apache-2.0）：MediaCodec Surface 输入编码、按需 IDR、100ms 重复帧、发送端无大队列背压。
- [dkrivoruchko/ScreenStream](https://github.com/dkrivoruchko/ScreenStream)（MIT）：MJPEG 最新帧覆盖（conflated）队列与低延迟帧丢弃思想。
- [google/grafika](https://github.com/google/grafika) / [googlesamples/android-Camera2Video](https://github.com/googlesamples/android-Camera2Video)（Apache-2.0）：Camera2 多 target 会话与 Surface 输入配置顺序。
- [KDE/kdeconnect-android](https://github.com/KDE/kdeconnect-android)（GPL-2.0+，仅参考 `InputConnection` 回调交互行为）：手机调起系统输入法转发已提交文本的边界处理。
- [cameron-gutman/WinUHid](https://github.com/cameron-gutman/WinUHid)（MIT）与 [melih3774/Nexus](https://github.com/melih3774/Nexus)（Apache-2.0）：用户态 VHF（`VhfUm.dll`）精确触控板驱动架构参考（详见 `third-party` 驱动源码声明）。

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

- **Android**：只需安装 `PhoneBridge-1.2.38.apk`（支持 Android 6.0 及以上）。也可在 App 顶栏「关于」中一键检查并下载更新。
- **Windows 10 / Windows 11**：只需运行 `PhoneBridge-Setup-1.2.38.exe`。安装器已内置 ADB、H.264 解码库、.NET 运行时、虚拟触控板驱动与安装器、DirectShow softcam、Windows 11 虚拟摄像头媒体源，以及官方 VB-CABLE 基础版驱动包；安装过程会自动安装/注册这些组件，无需再手动下载驱动。VB-CABLE 安装后如未立即生效，重启一次电脑即可。
- **Linux**：源码保留在仓库，当前 Release 只提供 Windows 与 Android 的安装文件，不额外分发 Linux 包。

### 2. 让电脑把手机“当外设”（可选，按需）

| 目标 | 需要做的事 |
|------|-----------|
| 摄像头（预览） | 无需额外组件，连接后打开“摄像头”模块即可看到画面 |
| 虚拟摄像头（给 OBS/Zoom/Teams 用） | Setup 已自动注册 DirectShow softcam 与 Windows 11「PhoneBridge Camera」；如被清理可在 Windows 端“设置 → 虚拟设备”重新注册。之后在 OBS/Zoom/Teams/浏览器中选择对应摄像头即可 |
| 虚拟麦克风（给系统/会议软件用） | Windows 安装程序会自动安装官方 [VB-CABLE](https://vb-audio.com/Cable/) 基础版驱动；PhoneBridge 会自动识别 VB-CABLE 的播放端点（兼容旧版 `CABLE Input` 与 Pack45 的 `CABLE Input (VB-Audio Virtual Cable)` 命名）并写入手机麦克风音频，应用中选择录音设备 `CABLE Output` |
| 电脑声音回传手机 | 无需额外组件，连接后打开“扬声器”模块即可 |

> 说明：PhoneBridge 安装包内置 VB-CABLE 基础版驱动原包并自动安装；VB-CABLE 是 VB-Audio 的 Donationware（来源 www.vb-cable.com），如果它对你有帮助，建议向 VB-Audio 捐赠。若驱动安装后尚未生效，请重启电脑一次；未检测到时界面会明确显示“未检测到 CABLE Input”，不会假装可用。OBS Virtual Camera 由 OBS 独占，本项目使用 MIT 协议的 softcam DirectShow 滤镜，两者不冲突。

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
| [CHANGELOG.md](CHANGELOG.md) | 全部发布版本（1.0.0 → 1.2.38）的完整更新日志 |
| [protocol/protocol.md](protocol/protocol.md) | PhoneBridge Core Protocol v1 规范 |
| [protocol/message-schema.json](protocol/message-schema.json) | 协议消息 JSON Schema |

---

## 许可证

本项目以 **MIT License** 开源（见 [`LICENSE`](LICENSE)）。第三方组件与许可证见 [`docs/LICENSE_AUDIT.md`](docs/LICENSE_AUDIT.md) 与 [`third-party/LICENSES/`](third-party/LICENSES)。

---

## 仓库分支结构

- `main`：最新源码（Android 客户端 + Windows 桌面端 + 协议 + 测试 + 构建脚本）。

> 编译 Windows 前需先准备第三方原生依赖（FFmpeg 解码库与官方 ADB，体积较大未直接入库）：
> 运行 `powershell -ExecutionPolicy Bypass -File scripts/fetch-third-party.ps1` 自动从 Release 下载解压即可。
- `release/1.2.1`：1.2.1 版本源码快照分支。
- `binaries`：**所有安装包统一存放的分支**（不含源码），按 `android/`、`windows/` 分目录集中存放各版本可安装的 APK 与 Windows 安装程序。
- GitHub Releases：与 `binaries` 同步的安装包下载入口，同时供 Android 客户端「关于 → 检查更新」在线升级使用。
