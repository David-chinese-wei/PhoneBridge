# Android 6.0（API 23）兼容性报告

- 项目：PhoneBridge Android Client（`com.dianxing.phonebridge`，版本 1.0.0）
- 构建配置：`minSdk 23` / `targetSdk 34` / `compileSdk 34` / Build-Tools 34.0.0
- 语言与依赖：Java 8 语法、Android Framework（无 AndroidX / Kotlin / CameraX / MLKit / OkHttp / 协程）；唯一运行时第三方库为 `com.google.zxing:core:3.5.3`（纯 Java 二维码解码）
- 报告日期：2026-12-26

## 1. 结论摘要

| 检查项 | 结果 | 证据 |
|--------|------|------|
| APK 最低系统版本写入正确 | ✅ 通过 | `aapt2 dump badging app-release.apk` → `sdkVersion:'23'`，`targetSdkVersion:'34'` |
| Android 6.0 约束下编译 | ✅ 通过 | `gradle assembleDebug assembleRelease` 成功（release APK 约 330 KB，已签名） |
| JVM 协议单元测试 | ✅ 31 / 31 通过 | `FrameCodecTest` + `MessagesTest`（帧头金样字节、半包/粘包、异常分支、各消息 JSON 往返） |
| API 23 静态兼容扫描 | ✅ 0 个未保护的高版本 API | `scripts/test/check_android_compat.py`：扫描 20 个 Java 文件，未保护命中 0（详见 `docs/test-reports/android-compat-scan.json`） |
| 高版本 API 均带 `Build.VERSION.SDK_INT` 保护 | ✅ 通过 | `NotificationChannel` 仅在 `SDK_INT >= 26` 分支使用；`startForeground(id, notif, type)` 仅在 `SDK_INT >= 29` 分支使用 |
| Android 6.0 真机安装与运行 | ⚠️ **未验证** | 当前环境没有 Android 6.0 真机或模拟器（`adb devices` 为空、无 AVD/系统镜像），见 §5 实机验证清单 |

> 结论：代码层面已按 Android 6.0 真实约束编写并通过编译、单元测试与静态扫描；**真机行为（相机/麦克风/播放/厂商 ROM 后台策略）尚未在本机实测**，需要按 §5 在 Android 6.0 手机上执行验证。本报告不把未验证项写成已通过。

## 2. Android 6.0（API 23）关键约束与实现策略

| 领域 | API 23 限制 / 风险 | PhoneBridge 的处理 |
|------|--------------------|--------------------|
| 相机 | Camera2 在旧机常为 LEGACY；CameraX 要求更高 minSdk 与 AndroidX | **Camera1 为兼容基线**（`Camera1Streamer`：`setPreviewCallbackWithBuffer` + 双缓冲、`YuvImage.compressToJpeg` 输出 JPEG，不旋转像素，只上报 rotation/mirror 元数据）；**Camera2 仅作增强**（`Camera2Streamer`，`INFO_SUPPORTED_HARDWARE_LEVEL != LEGACY` 时启用，`ImageReader(YUV_420_888)` 按 rowStride/pixelStride 正确转 NV21）；引擎选择「自动 / 强制 Camera1 / 强制 Camera2」，启动失败自动回退另一引擎并记日志 |
| 音频采集 | 无 AAudio / Oboe；不得依赖 Android 10+ 的音频采集特性 | `AudioRecord`（MIC，PCM16，单声道，16000/44100/48000 Hz 可配，20 ms 分块）；`NoiseSuppressor`/AEC 仅在设备支持时启用，失败忽略 |
| 音频播放 | 高版本 `AudioTrack.Builder` 之外需兼容旧机 | `SpeakerPlayer` 使用 API 23 可用的 `AudioTrack` 流式构造；默认 48000 Hz 立体声，初始化失败回退 44100 Hz 立体声；音量用 `setVolume` |
| 前台服务 | Android 6 无通知渠道概念；Android 12+ 才要求 FGS 类型；Android 14 要求声明类型 | `BridgeService` 声明 `foregroundServiceType="camera|microphone|mediaPlayback"` 并声明对应 `FOREGROUND_SERVICE_*` 权限；`startForeground` 在启动后立即调用（<5 s）；`SDK_INT >= 29` 才传类型掩码，`SDK_INT >= 26` 才创建 `NotificationChannel`，低版本用旧版 `Notification.Builder` |
| 运行时权限 | API 23 首次引入运行时权限；API 33+ 才有通知权限 | 使用 `Activity.requestPermissions`（API 23+）申请 `CAMERA`、`RECORD_AUDIO`；`SDK_INT >= 33` 追加 `POST_NOTIFICATIONS`；未授权不崩溃，给出引导 |
| `PendingIntent` | API 31+ 强制可变性标志；`FLAG_IMMUTABLE` 自 API 23 起可用 | 统一使用 `PendingIntent.FLAG_IMMUTABLE`（或 `FLAG_UPDATE_CURRENT | FLAG_IMMUTABLE`） |
| 网络 | 明文 HTTP 限制（API 28+）不适用于裸 TCP/UDP；UDP 广播在部分 ROM 上需要 MulticastLock | 使用原生 `Socket`/`ServerSocket`/`DatagramSocket`；发现与监听模式下持有 `WifiManager.MulticastLock`；采集期间持有 `WifiLock` |
| Wi-Fi 信息 | `WifiManager.getConnectionInfo()` 高版本废弃但在 API 23 可用 | 通过 `NetworkInterface` 枚举 IPv4/广播地址（`NetworkUtils`），兼容性更好 |
| Java API | `java.time`、`java.util.Base64`、`String.join`、`List.of/Map.of`、`Stream`、`Map.getOrDefault/computeIfAbsent/forEach`、`Objects.requireNonNullElse` 等均为 API 24+/26+ | 全部禁用：用 `System.currentTimeMillis()`、`android.util.Base64`、`TextUtils.join`/手写拼接、普通循环与 `HashMap`、`Build.VERSION.SDK_INT` 守卫。静态扫描 0 命中 |
| 通知渠道 | API 26+ | 见前台服务行；`BridgeService` 中 `NotificationChannel` 使用位于 `if (Build.VERSION.SDK_INT >= 26 && nm != null)` 块内 |
| 二维码 | MLKit 需 Google Play 服务与较高版本 | `zxing:core` 纯 Java 解码；`QrScanActivity` 用 Camera1 预览回调抓帧解码 QR；无 Google Play 服务依赖 |
| 存储/其他 | 不需要外部存储权限 | 设置仅用 `SharedPreferences`；日志在内存环形缓冲（200 条）；不采集个人数据 |

## 3. 静态检查详情

```text
$ python scripts/test/check_android_compat.py android/app/src/main/java --json docs/test-reports/android-compat-scan.json
Android API 23 兼容性静态扫描
扫描文件数: 20
未保护的高版本 API 命中: 0
```

扫描规则覆盖：`java.time`、`java.util.Base64`、`String.join`、`List/Map/Set.of`、`java.util.function`、`java.util.stream`、`Map/Collection` 默认方法、`Objects.requireNonNullElse`，以及需要 `SDK_INT` 保护的 `NotificationChannel`、三参数 `startForeground`、`startForegroundService`、`setTooltipText`、带 flags 的 `registerReceiver` 等。

人工复核要点：
- `service/BridgeService.java`：`NotificationChannel` 的使用被 `if (Build.VERSION.SDK_INT >= 26 && nm != null)` 包裹；`startForeground(id, notif, types)` 被 `if (Build.VERSION.SDK_INT >= 29)` 包裹。
- `Camera2Streamer` 仅使用 API 21+ 的 `android.hardware.camera2`，并只在非 LEGACY 设备上被选中。
- `QrScanActivity` 使用 Camera1（`android.hardware.Camera`），不依赖 CameraX/MLKit。

## 4. APK 元数据核验（release）

```text
package: name='com.dianxing.phonebridge' versionCode='1' versionName='1.0.0' compileSdkVersion='34'
sdkVersion:'23'
targetSdkVersion:'34'
uses-permission: INTERNET, ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE, CHANGE_WIFI_MULTICAST_STATE,
                 CAMERA, RECORD_AUDIO, FOREGROUND_SERVICE, FOREGROUND_SERVICE_CAMERA,
                 FOREGROUND_SERVICE_MICROPHONE, FOREGROUND_SERVICE_MEDIA_PLAYBACK,
                 POST_NOTIFICATIONS, WAKE_LOCK
launchable-activity: com.dianxing.phonebridge.ui.MainActivity
uses-feature-not-required: android.hardware.camera, android.hardware.microphone
```

- `uses-feature` 将 camera / microphone 声明为非必需，避免无相机设备无法安装；`MainActivity` 固定竖屏。
- 签名：APK 使用工程自带测试密钥 `android/keystore/phonebridge.keystore` 签名（可安装、可升级同签名版本；非应用商店发布密钥）。

## 5. Android 6.0 真机验证清单（待执行）

当前环境无 Android 6.0 设备（`adb devices` 为空，未安装 Android 6 系统镜像），以下项目**尚未实测**，需在 Android 6.0 手机上按步骤验证：

1. **安装与启动**：`adb install -r dist/android/PhoneBridge-1.0.0-release.apk`；检查桌面图标、启动不崩溃、竖屏布局正常（深色科技风）。
2. **权限流程**：首次进入弹出相机/麦克风权限（Android 6 为安装后运行时授权）；拒绝后提示重新授权；二次进入已授权不重复弹窗。
3. **前台服务与通知**：点击连接后出现常驻通知；按 Home 键 / 锁屏后连接保持；在 MIUI/EMUI/ColorOS 上按 README 建议锁定后台并关闭电池优化。
4. **Wi-Fi 发现与连接**：与电脑同一 Wi-Fi，发现列表出现电脑；输入电脑端 PIN 连接成功；错误 PIN 提示 `pin_invalid`。
5. **USB 连接**：开启 USB 调试；电脑端执行 `adb -s <serial> reverse tcp:47811 tcp:47811`（Desktop 自动执行）；手机切到 USB 模式连接 `127.0.0.1:47811`。
6. **摄像头（Camera1 回退）**：打开摄像头开关，电脑预览出现画面（方向正确）；切前后摄、开闪光灯；720p/30fps 实测 FPS 与码率显示合理。
7. **摄像头（Camera2 路径）**：若设备为非 LEGACY（多数 Android 6 机为 LEGACY，自动走 Camera1），强制 Camera2 测试；失败时应自动回退 Camera1 并在日志记录。
8. **麦克风**：打开麦克风开关，电脑端显示电平；安装 VB-CABLE 后会议软件选择 `CABLE Output` 能听到手机声音。
9. **扬声器**：电脑播放音乐，手机端打开扬声器开关能听到回传声音，音量滑杆生效；切换播放 44.1k/48k 无异常。
10. **断线与重连**：关闭电脑端或断开 Wi-Fi，手机 10 秒内显示断开并自动重连（1/2/3/5s 退避）；关闭自动重连后不重试。
11. **长时间运行**：连续运行 ≥30 分钟，观察内存（`adb shell dumpsys meminfo com.dianxing.phonebridge`）无持续增长，无 ANR/崩溃。

## 6. 已知限制（与 Android 6 相关）

- 蓝牙传输：v1 未实现（仅保留扩展位）。研究结论：Android 6 上蓝牙 RFCOMM/SPP 吞吐不足以承载 MJPEG 视频，经典蓝牙音频（SCO）延迟高且为 8/16 kHz 单声道，不适合作为高清视频/音乐回传通道；按任务书「不得影响前三项核心功能」，蓝牙未纳入 v1。
- 摄像头 JPEG 压缩质量固定约 70，未提供 UI 调节（可后续在 `CameraCallback`/编码处扩展）。
- 手机端在 `rotation`/`mirror` 以元数据形式发送，电脑端负责旋转/镜像；若第三方直接读取原始 JPEG 需自行处理。
- 低端机 720p/30fps 可能受 CPU 限制掉帧（应用按队列丢旧帧保持低延迟，统计中可见 dropped 计数）。
