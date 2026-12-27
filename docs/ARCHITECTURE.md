# PhoneBridge 架构设计

- 项目：PhoneBridge（点星科技）
- 组成：PhoneBridge Android Client + PhoneBridge Windows Client，通过 **PhoneBridge Core Protocol v1**（`protocol/protocol.md`）互联。
- 原则：免费、开源、本地互联、双端原生（无网页套壳）、无云服务、无账号、无 Root、不收集个人数据。

---

## 1. 总览

```
┌──────────────────────────── Android 手机 (API 23+) ────────────────────────────┐
│  MainActivity / QrScanActivity (framework View, 深色科技风 UI)                   │
│        │ bind + 回调                                                            │
│  BridgeService (前台服务: camera|microphone|mediaPlayback)                       │
│        └─ BridgeEngine (状态机 / 业务编排)                                        │
│             ├─ BridgeConnection (TCP 47811: 帧编解码/握手/心跳/队列/重连)          │
│             ├─ Discovery (UDP 47810 probe/announce)                             │
│             ├─ CameraController → Camera1Streamer | Camera2Streamer → JPEG       │
│             ├─ MicStreamer (AudioRecord 16k/44.1k/48k mono PCM16, 20ms 块)       │
│             └─ SpeakerPlayer (AudioTrack 48k/44.1k stereo PCM16, 抖动队列)       │
└───────────────────────────────┬────────────────────────────────────────────────┘
                                │  TCP 47811 (Wi-Fi 局域网 / USB adb reverse|forward)
                                │  UDP 47810 (发现)
┌───────────────────────────────┴──────────────── Windows PC (Win10/11 x64) ─────┐
│  PhoneBridge.Desktop (WPF .NET 8, 深色科技风; WinForms NotifyIcon 托盘)          │
│        └─ 绑定/调用                                                              │
│  PhoneBridge.Core: PhoneBridgeServer(TcpListener 47811) / PhoneSession /         │
│                    DiscoveryResponder & Client (UDP 47810) / FrameCodec / DTO   │
│  PhoneBridge.Audio: VirtualMicOutput (NAudio WasapiOut → CABLE Input) /          │
│                     SystemAudioLoopback (NAudio WasapiLoopbackCapture) /         │
│                     PcmConvert (PCM16/重采样/声道转换)                             │
│  PhoneBridge.Video: SoftcamVirtualCamera (P/Invoke softcam.dll) /               │
│                     JpegFrameDecoder (WPF JPEG → BGRA32 预览 / BGR24 虚拟摄像头)  │
│  PhoneBridge.TestHost: 无 UI 控制台宿主（自动化联调测试用）                         │
└────────────────────────────────────────────────────────────────────────────────┘
```

## 2. 通信模型

### 2.1 端口

| 端口 | 协议 | 方向 | 用途 |
|------|------|------|------|
| 47811 | TCP | 单连接双向复用 | 控制 + 视频 + 麦克风 + 扬声器 + 心跳 |
| 47810 | UDP | 广播/单播 | 设备发现（probe / announce） |

### 2.2 连接方式

| 方式 | 谁拨号 | 步骤 |
|------|--------|------|
| Wi-Fi 局域网 | Android（默认） | UDP 47810 发现 PC（或手动输入 IP:端口）→ TCP 连接 PC:47811 → 握手 |
| USB（`adb reverse`） | Android | PC 执行 `adb -s <serial> reverse tcp:47811 tcp:47811`；Android 选择 USB 模式连接 `127.0.0.1:47811` |
| USB（`adb forward`，可选） | Windows（手动 IP/手机监听模式） | Android 切到“监听模式”（TCP 47811 监听）；PC 执行 `adb forward tcp:47811 tcp:47811` 后连接 `127.0.0.1:47811` |

协议对拨号方/监听方完全对称，握手总是「拨号方 HELLO → 监听方 HELLO_ACK」。

### 2.3 帧与通道

- 24 字节大端帧头：`magic "PBRG" | version=1 | type | channel | flags | seq(u32) | length(u32) | timestamp(i64 微秒)` + `payload`。
- 通道：`0 CONTROL`、`1 VIDEO`、`2 MICROPHONE`、`3 SPEAKER`、`4 HEARTBEAT`；每通道 seq 独立自增。
- 视频负载：完整 JPEG（MJPEG）。音频负载：裸 PCM16LE，固定 20ms 块。
- 队列与背压：视频队列 2 帧、音频队列 6 块（120ms）、控制队列 64 条；满则丢最旧并计数 `droppedVideo/droppedAudio`，始终优先低延迟。

### 2.4 会话状态机（每端相同）

```
IDLE → LISTENING / DIALING → HANDSHAKING → ACTIVE → CLOSING → IDLE（拨号方按 1/2/3/5s 退避自动重连）
```

- ACTIVE：双方立刻各发三条 `STREAM_STATE`；每 2s `HEARTBEAT`，收到即回 `HEARTBEAT_ACK`；10s 未收到对端任何帧判死；每 1s 发送 `STATS`。
- `STREAM_STATE` 为唯一通道启停控制消息，按幂等规则收敛（见 `protocol.md §5`）：一致不回、不一致则应用并回发实际值、本地变化主动发送。
- 断线即停止全部采集/播放并释放相机、麦克风、AudioTrack、虚拟设备输出。

### 2.5 数据流

| 功能 | 采集端 | 传输 | 接收/输出端 |
|------|--------|------|-------------|
| 摄像头 | 手机 Camera1/Camera2 → NV21 → `YuvImage` JPEG（rotation/mirror 作为元数据） | `VIDEO_FRAME`（通道 1） | PC 解码 → 预览（应用 rotation/mirror）→ 可选 softcam 虚拟摄像头（BGR24 top-down，stride 4 对齐） |
| 麦克风 | 手机 `AudioRecord` mono PCM16（16k/44.1k/48k 可配） | `AUDIO_FRAME`（通道 2） | PC → `PcmConvert` 转设备格式 → `NAudio WasapiOut` 写 `CABLE Input`（VB-CABLE）→ 系统应用从 `CABLE Output` 录音 |
| 扬声器 | PC `WasapiLoopbackCapture` 默认输出设备（float/int）→ PCM16 48k stereo 重采样 | `AUDIO_FRAME`（通道 3） | 手机 `AudioTrack` 48k stereo 播放（可被 `set_speaker_config` 协商为 44.1k） |
| 控制 | 任一端 | `CONTROL`（通道 0） | 切镜头、闪光灯、改分辨率/帧率/采样率、音量、请求关键帧 |
| 统计 | 任一端 | `STATS`（通道 0） | 显示 FPS、码率、丢帧、RTT（心跳往返）、队列积压 |

---

## 3. Android 端设计

### 3.1 兼容策略（Android 6.0 / API 23 为真实约束）

- 语言与框架：Java 原生 + Android framework View；**不使用 AndroidX / Kotlin / CameraX / MLKit / 协程 / java.time / java.util.Base64 / String.join 等 API 26+ 能力**。唯一第三方库为 zxing core（纯 Java 扫码）。
- 相机：
  - **Camera1**：API 23 起可用，作为全部设备的基础与回退；`setPreviewCallbackWithBuffer` + `addCallbackBuffer` 双缓冲；`YuvImage.compressToJpeg` 直接输出 JPEG，不旋转像素（rotation/mirror 由 PC 显示时应用），大幅降低手机 CPU。
  - **Camera2**：`INFO_SUPPORTED_HARDWARE_LEVEL != LEGACY` 时启用；`ImageReader(YUV_420_888)` 按 rowStride/pixelStride 正确转换为 NV21 再压 JPEG；闪光灯用 `CameraManager.setTorchMode`。
  - 自动选择：非 LEGACY → Camera2，LEGACY → Camera1；用户可在设置强制 Camera1/Camera2；启动失败自动回退另一引擎并记入日志。
- 音频：`AudioRecord`（MIC，单声道 PCM16，20ms 块）、`AudioTrack`（流式，旧构造器，兼容 API 23）；低版本不触碰 `NotificationChannel`、`startForeground` 类型参数（API 29+ 才带类型），`PendingIntent` 使用 API 23 可用的 `FLAG_IMMUTABLE`。
- 前台服务：`BridgeService` 声明 `foregroundServiceType="camera|microphone|mediaPlayback"`（targetSdk 34 要求 API 29+ 时传入对应类型掩码），启动后 5 秒内 `startForeground`，确保 Android 6 及现代系统后台存活；声明并请求 `CAMERA`、`RECORD_AUDIO`（API 33+ 追加 `POST_NOTIFICATIONS`）。
- Wi-Fi：持有 `WifiManager.MulticastLock` 以接收 UDP 广播，并在采集时持有 `WifiLock`。

### 3.2 关键类（包 `com.dianxing.phonebridge`）

| 包/类 | 职责 |
|-------|------|
| `protocol.FrameCodec` / `Messages` / `Protocol` | 24 字节大端帧读写（粘包/半包）、JSON 消息构造与解析 |
| `net.BridgeConnection` | dialer/listener 角色、读线程+写线程、有界队列、握手/PIN 重试、心跳、超时、重连 |
| `net.Discovery` | UDP 47810 probe 广播 / announce 监听与应答 |
| `media.CameraController` + `Camera1Streamer` + `Camera2Streamer` | 统一相机接口、引擎选择与回退 |
| `media.MicStreamer` | AudioRecord 采集与 20ms 分块 |
| `media.SpeakerPlayer` | AudioTrack 播放与抖动队列 |
| `service.BridgeService` + `engine.BridgeEngine` | 前台服务 + 协议状态机编排（通道启停、CONTROL 处理、统计） |
| `ui.MainActivity` / `ui.QrScanActivity` | 首页（连接、预览、三开关、参数、状态、日志）与扫码配对 |
| `util.Prefs` / `Log` / `NetworkUtils` | 设置持久化、环形日志、本机网络信息 |

---

## 4. Windows 端设计

### 4.1 工程

| 工程 | 目标框架 | 内容 |
|------|----------|------|
| `PhoneBridge.Core` | `net8.0` | FrameCodec、消息 DTO、PhoneBridgeServer/PhoneSession、Discovery（Responder/Client）、设置模型、日志 |
| `PhoneBridge.Audio` | `net8.0-windows` | PcmConvert、VirtualMicOutput、SystemAudioLoopback（NAudio 2.2.1） |
| `PhoneBridge.Video` | `net8.0-windows` | SoftcamVirtualCamera（P/Invoke）、SoftcamRegistration、JpegFrameDecoder |
| `PhoneBridge.Desktop` | `net8.0-windows` (WPF) | 完整桌面 UI、托盘、设置、日志、自启动 |
| `PhoneBridge.TestHost` | `net8.0-windows` | 无 UI 服务端宿主，供自动化联调脚本驱动 |
| `PhoneBridge.Tests` | `net8.0` | xunit 单元测试 |

### 4.2 虚拟设备实现与真实边界

| 设备 | 实现 | 用户侧如何“变成”系统设备 | 前置条件 | UI 如何展示真实状态 |
|------|------|---------------------------|----------|---------------------|
| 虚拟摄像头 | `softcam.dll`（tshino/softcam，MIT，DirectShow 滤镜） | 注册 DLL 后，DirectShow 应用中会出现设备名 “DirectShow Softcam”（已用 `ffmpeg -list_devices` 实测确认）；PhoneBridge 创建实例并逐帧 `scSendFrame`（BGR24） | 点击“注册虚拟摄像头”（UAC 提权执行 `softcam_installer.exe register`） | 驱动加载状态、输出尺寸、`scIsConnected`（是否有应用正在使用）、失败原因 |
| 虚拟麦克风 | NAudio `WasapiOut` 写入 VB-CABLE 渲染端点（`CABLE Input` / Pack45 的 `CABLE Input (VB-Audio Virtual Cable)`，自动匹配评分：`CABLE Input` > `VB-Audio Virtual Cable` > 避开 16ch） | Windows 应用选择录音设备 `CABLE Output`（VB-CABLE）即可听到/采集手机麦克风 | 用户自行安装免费的 VB-CABLE 驱动 | 目标设备名、是否输出中、电平、未检测到时的明确提示与下载链接 |
| 系统声音回传 | NAudio `WasapiLoopbackCapture` 捕获默认输出设备 | 手机扬声器播放（AudioTrack） | 无 | 捕获格式、是否捕获中、电平、发送码率 |

**明确的边界**：
- 普通 TCP 音频流不会自动成为 Windows 系统麦克风；只有写入虚拟声卡（`CABLE Input`）并被应用从 `CABLE Output` 选择时，才成为系统麦克风。
- OBS Virtual Camera 的帧通道由 OBS 进程独占，第三方无法直接喂帧；因此 PhoneBridge 不声称支持“驱动 OBS Virtual Camera”，而是采用 softcam DirectShow 滤镜作为“PhoneBridge 虚拟摄像头”，OBS 可在“视频捕获设备”中直接选用它。
- 未安装 VB-CABLE / 未注册 softcam 时，UI 如实显示“未就绪”，不会伪造成功状态。

### 4.3 线程模型（Windows）

- TCP accept 线程（Core）→ 每会话 1 个读线程 + 1 个写线程（有界队列 BlockingCollection）→ 心跳/统计定时器。
- 视频帧：读线程解析 → 事件 → UI 线程节流渲染（≤30fps）+ 虚拟摄像头后台串联（JPEG 解码 → BGR24 → `scSendFrame`，与 UI 解耦，避免 UI 阻塞丢帧）。
- 音频：WASAPI Loopback 回调线程 → 转换/重采样 → 20ms 分块入发送队列；接收线程 → VirtualMicOutput `BufferedWaveProvider`。
- 停止采集时不在 WASAPI 回调线程内停止录音，避免死锁。

### 4.4 安全设计

- 仅监听局域网/本机：不向公网映射端口；无云端交互、无遥测。
- 连接 PIN：监听方（默认 Windows）可配置；首次运行自动生成随机 4 位 PIN；同连接最多 5 次尝试后断开；`busy` 拒绝并发第二设备。
- 断开立即停止全部采集/发送/播放并释放资源。
- 二维码内容仅包含局域网 IP、端口、PIN、设备 ID，不包含其他隐私。
- 不采集与功能无关的个人数据。

---

## 5. 进程与目录（运行期数据）

| 位置 | 内容 |
|------|------|
| `%APPDATA%\PhoneBridge\settings.json` | Windows 端设置（端口、PIN、分辨率、采样率、虚拟设备、托盘、自启动等） |
| `%APPDATA%\PhoneBridge\devices.json` | 历史设备列表 |
| `%APPDATA%\PhoneBridge\logs\phonebridge-yyyyMMdd.log` | 日志 |
| Android `SharedPreferences("phonebridge")` | 手机端设置与 `deviceId` |

---

## 6. 构建与测试

- 原子构建脚本见 `scripts/`，详解见 `docs/BUILD.md`。
- 测试：
  1. Java JVM 单元测试（帧编解码、消息往返）；
  2. C# xunit 单元测试（帧编解码、消息、PCM 转换、握手 PIN 状态机、STREAM_STATE 幂等）；
  3. 自动化端到端联调：`scripts/test/sim_phone.py`（模拟 Android 拨号方，真实发送 JPEG/PCM、接收回传音频）对接 `PhoneBridge.TestHost`（与 Desktop 相同的 Core/Audio/Video 后端），实测 FPS、码率、RTT、音视频通道确认与虚拟设备状态，报告写入 `docs/test-reports/`。
- 实机（Android 6.0 手机 + Windows 电脑）测试步骤与结果记录见 `docs/TEST_REPORT.md` 与 `docs/COMPATIBILITY.md`。
