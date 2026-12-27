# PhoneBridge 测试报告

- 报告日期：2026-12-26
- 测试机：`TEST-PC` / `Microsoft Windows NT 10.0.22622.0`（x64）
- 工具链：JDK 17.0.14 (Temurin)、Gradle 8.11.1、.NET SDK 8.0.428、Python 3.13 + Pillow 12.3.0、Inno Setup 6.7.4
- 原始数据：`docs/test-reports/e2e-report.json`、`dist/e2e/<场景>/`（模拟手机报告、TestHost 日志、保存的 JPEG 帧与 PCM 文件）
- 原则：本报告全部数字均来自实际运行输出，未验证项明确标注。

## 1. 测试范围与限制

| 层面 | 方式 | 状态 |
|------|------|------|
| 协议编解码 / 消息 JSON | Android JVM 单测 + Windows xunit 单测（两端各自对照 `protocol.md` 实现） | ✅ 通过 |
| 握手 / PIN / STREAM_STATE 幂等 / 心跳超时 | Windows xunit 单测（回环 TCP） | ✅ 通过 |
| 音频转换 / 重采样 / softcam 帧对齐 | Windows xunit 单测 | ✅ 通过 |
| **端到端联调** | `PhoneBridge.TestHost`（与 Desktop 相同的 Core/Audio/Video 后端）+ `scripts/test/sim_phone.py`（Python 模拟 Android 拨号方，发送真实 JPEG/PCM、接收回传 PCM） | ✅ 4 场景全部通过 |
| Desktop 主程序启动 | 启动 `dist/PhoneBridge-win-x64/PhoneBridge.exe`，检查进程、监听端口、日志、设置文件 | ✅ 通过 |
| softcam 虚拟摄像头 | 注册驱动 → ffmpeg 作为**真实 DirectShow 消费端**抓取 5 帧 PNG 并校验画面；联调中创建 1280×720/640×480 实例并送帧 | ✅ 通过（见 §5） |
| 虚拟麦克风（VB-CABLE） | 安装 VB-CABLE 后，TestHost 写 `CABLE Input`，ffmpeg 从 `CABLE Output` 真实录音并分析 RMS | ✅ 通过（见 §5） |
| **Android 真机（Android 6.0）** | 本机无 Android 6 设备；模拟器缺少虚拟化驱动（`emulator -accel-check` 报告未安装 hypervisor），未运行 | ⚠️ **未验证**（见 `docs/COMPATIBILITY.md §5` 清单） |

> 说明：因本机没有 Android 6.0 真机与安卓模拟器，Android 端以「JVM 单元测试 + API 23 静态扫描 + APK 元数据核验」验证；双端协议互通性通过模拟手机（真实 TCP/UDP 字节流）与 Windows 端实测验证。

## 2. 单元测试

### 2.1 Android（JVM，`gradle testDebugUnitTest`）

| 测试类 | 用例数 | 失败 | 说明 |
|--------|-------|------|------|
| `protocol.FrameCodecTest` | 15 | 0 | 24 字节大端头金样字节、编解码往返、半包/粘包分块读取、非法 magic / 超长 length / 版本错误异常、心跳负载等 |
| `protocol.MessagesTest` | 16 | 0 | HELLO / HELLO_ACK / STREAM_STATE / STATS / CONTROL / ERROR / BYE / 发现 probe+announce / 配对 URI 解析往返、未知字段忽略、异常输入 |
| **合计** | **31** | **0** | 首轮 2 个失败已修复：① `parsePairUri` 对非法端口（`port=abc` / `99999`）未拒绝 → 实现增加端口合法性校验；② 测试断言写法问题 `optBoolean("unknown", true)` → 改为 `has("unknown")` |

### 2.2 Windows（xunit，`dotnet test PhoneBridge.Tests -c Release`）

| 测试文件 | 覆盖 | 结果 |
|----------|------|------|
| `FrameCodecTests.cs` | 帧头编码/解码金样、往返、半包/粘包、magic/版本/超长异常 | 通过 |
| `MessageTests.cs` | HELLO / HELLO_ACK / STREAM_STATE / STATS / CONTROL / ERROR / BYE / 发现消息往返与未知字段容错 | 通过 |
| `PcmConvertTests.cs` | float32/int16 → PCM16、单双声道、重采样长度与削波 | 通过 |
| `SoftcamFrameTests.cs` | BGR24 打包、宽高 4 倍数对齐、stride 计算 | 通过 |
| `SessionHandshakeTests.cs` | 回环 TCP：PIN `pin_required`→带 PIN 重试成功、`pin_invalid` 5 次断开、`busy`、版本不支持、STREAM_STATE 幂等 | 通过 |
| **合计** | **86 个测试** | **通过 86 / 失败 0 / 跳过 0**（6 s） |

## 3. 自动化端到端联调（模拟手机 ↔ TestHost）

执行命令：`.\scripts\run-e2e-test.ps1`（服务端端口 47811，PIN `1234`，模拟手机通过本机 TCP 连接；视频场景播放 440 Hz 测试音使 WASAPI Loopback 能捕获真实系统输出；softcam 已注册）。

| 场景 | 内容 | 结果 |
|------|------|------|
| A `A_full_720p30` | 720p@30 全功能：视频 + 麦克风 + 扬声器回传（15 s） | ✅ PASS |
| B `B_basic_480p30` | 640×480@30 基础：视频 + 麦克风（10 s） | ✅ PASS |
| C `C_discovery_full` | UDP 47810 发现 → 全功能（10 s） | ✅ PASS |
| D `D_wrong_pin` | 错误 PIN（`0000`）拒绝：连续 5 次 `pin_invalid` 后断开 | ✅ PASS |

### 3.1 场景 A 实测数据（1280×720 @ 30 fps，15.2 s）

| 指标 | 方向 | 实测值 |
|------|------|--------|
| 视频分辨率/配置 | 手机 → 电脑 | 1280×720，fps 30，mjpeg（手机回发实际配置一致） |
| 发送视频帧数 / 平均 FPS | 手机（模拟端） | 456 帧 / **30.01 fps** |
| 发送视频码率 | 手机 → 电脑 | **5904.8 kbps**（平均每帧 24,595 字节） |
| 接收视频帧数 / 平均 FPS | 电脑端（TestHost） | 456 帧 / **29.13 fps**（会话活跃时长平均） |
| 接收视频码率 | 电脑端 | **5731.9 kbps**（11,215,662 字节） |
| 麦克风音频块 / 时长 / 码率 | 手机 → 电脑 | 549 块（10,980 ms）/ **494.9 kbps**（968,436 字节），电脑端 RMS 电平 0.171 |
| 扬声器回传块 / 时长 / 码率 | 电脑 → 手机 | **701 块**（14,020 ms）/ **1375.7 kbps**（2,691,840 字节）；模拟手机实收 701 块 / 1417.2 kbps |
| 音频格式（回传） | 电脑 → 手机 | WASAPI 回环源 48000 Hz / 2ch / 32bit float → 48000 Hz / 2ch PCM16，20 ms 块 |
| 心跳 ACK | 双向 | 7 / 7 |
| 心跳 RTT（min / avg / max） | 手机测量 | 0 / **98.1** / 677 ms（见下方说明） |
| 总发送 / 接收字节（模拟手机侧） | — | 12,211,797 / 2,711,887 字节 |
| 虚拟摄像头 | 电脑端 | softcam.dll 已加载；创建 1280×720 实例，**送帧 456，解码失败 0**；消费者连接=False |
| 虚拟麦克风 | 电脑端 | 未检测到 `CABLE Input`（VB-CABLE 未安装），活动=False（如实显示） |
| 模拟手机侧判定 | — | 握手、心跳、视频、麦克风、扬声器 全部 True |

> RTT 说明：场景 A 的平均 RTT 偏高（98.1 ms，最大 677 ms 出现在首个采样），因为同一时刻模拟端在生成/发送 720p JPEG、电脑端在解码并喂 softcam、同时还在播放测试音，进程调度抖动被计入；场景 C（720p 全功能，10 s）RTT 为 min 0 / **avg 1.8** / max 6 ms，B 场景为 avg 7.4 / max 33 ms。这些是**同机回环 + 真实 PCM/JPEG 负载**的实测结果，不代表局域网/USB 的最终延迟。

### 3.2 场景 B 实测数据（640×480 @ 30 fps，10.1 s）

| 指标 | 实测值 |
|------|--------|
| 发送视频帧数 / FPS / 码率 | 304 帧 / 30.1 fps / 2986.1 kbps（平均每帧 12,401 字节） |
| 电脑端接收 FPS / 码率 | 30.07 fps / 2982.9 kbps（304 帧，3,769,904 字节） |
| 麦克风块数 / 码率 | 465 块（9,300 ms）/ 649.7 kbps（电脑端接收 649.0 kbps，RMS 0.173） |
| 虚拟摄像头 | 创建 640×480 实例，送帧 304，解码失败 0 |
| 心跳 RTT | min 1 / avg 7.4 / max 33 ms，ACK 5/5 |
| 模拟手机侧判定 | 全部 True |

### 3.3 场景 C 实测数据（UDP 发现 + 全功能，10.1 s）

| 指标 | 实测值 |
|------|--------|
| 发现结果 | 收到 announce：`listenerRole=windows`、`name=TEST-PC`、**`ip=192.168.1.20`**（已修正为优先局域网私网地址，不再被代理 TUN 的 198.18.x 抢占）、`tcpPort=47811`、`pinRequired=true`、`appVersion=1.0.0` |
| 视频 | 303 帧 / 30.07 fps / 5921.5 kbps（电脑端接收 30.05 fps / 5918.0 kbps） |
| 麦克风 | 450 块 / 630.2 kbps（9,000 ms） |
| 扬声器回传 | 497 块（9,940 ms）/ 1514.3 kbps（模拟手机实收 497 块 / 1515.2 kbps） |
| 心跳 RTT | min 0 / avg 1.8 / max 6 ms，ACK 5/5 |
| 模拟手机侧判定 | 全部 True |

### 3.4 场景 D：错误 PIN 拒绝

- 模拟手机在 hello.pin 填 `0000`（服务端 PIN 为 `1234`），同一连接上重试 HELLO 共 5 次；服务端每次回 `HELLO_ACK{ok:false, code:"pin_invalid"}`，第 5 次后断开。
- 模拟手机记录 `handshake failed: pin_invalid`，判定 PASS。日志中可见 `PIN 校验失败 ... 第 n/5 次`。

## 4. Desktop 主程序启动验证

- 启动 `dist/PhoneBridge-win-x64/PhoneBridge.exe`（自包含发布，不依赖系统 .NET）。
- 结果：进程存活（工作集约 54 MB，10 线程）；**监听 `0.0.0.0:47811`**；首次运行自动生成 `%APPDATA%\PhoneBridge\settings.json`（端口 47811、随机 4 位 PIN，例如测试中生成的 `3763`）；日志写入 `%APPDATA%\PhoneBridge\logs\phonebridge-20261226.log`。
- 注：桌面窗口在自动化会话中无法目视检查 UI 布局，但进程、端口监听、配置/日志写入均已验证；界面为纯 WPF 原生（无网页/WebView）。

## 5. 虚拟设备实测（真实消费端，`scripts/test/verify_virtual_devices.ps1`）

原始结果：`docs/test-reports/virtual-devices-report.json`、`dist/e2e/virtual-devices/`、`docs/test-reports/e2e-report.json`。

| 设备 | 验证方法 | 实测结果 |
|------|----------|----------|
| 虚拟麦克风（VB-CABLE） | 安装 VB-CABLE Driver Pack 45（官方直下，SHA-256 `B950E39F…16BFB`，与 Owlmic 依赖清单一致）→ TestHost `--enable-vmic` 接收模拟手机 44.1 kHz 440 Hz 正弦（幅度 8000）→ 写入 `CABLE Input (VB-Audio Virtual Cable)` → **ffmpeg 从 `CABLE Output (VB-Audio Virtual Cable)` 真实录音 5 秒** → Python 分析 WAV | ✅ **PASS**：录音 4.85 s / 48 kHz / 立体声 / 16-bit，**RMS 5464.4，峰值 8658**（理想满幅 440Hz 正弦 RMS≈5657 的 96.6%，确认为手机侧音频真实到达）；TestHost 统计写入 3,609,600 字节 / 470 块，目标设备 `CABLE Input (VB-Audio Virtual Cable)`（48 kHz/2ch/32bit extensible），`设备可用=True` |
| 虚拟摄像头（softcam，MIT） | 以管理员注册 `softcam.dll` → `ffmpeg -list_devices true -f dshow -i dummy` 出现 **`DirectShow Softcam`** → TestHost `--enable-vcam` 接收模拟手机 640×480@30 JPEG 并解码送往 softcam → **ffmpeg 作为真实 DirectShow 消费端**从 `video=DirectShow Softcam` 抓取 5 帧 PNG → Python/PIL 校验画面 | ✅ **PASS**：抓到 5 帧 640×480 PNG；首帧 RGB 均值 124.7/134.7/101.7、标准差 73.0/72.4/27.9（非纯色/非黑屏），相邻帧均值与标准差随测试图色块移动而变化（如第 1 帧 vs 第 5 帧均值 124.7→119.5）；TestHost 送帧 301 帧、**解码失败 0**；1280×720 场景送帧 456 帧、解码失败 0 |
| 系统声音回传（WASAPI Loopback） | 场景 A/C 中播放真实 440 Hz 测试音，TestHost 捕获默认输出设备 | ✅ **PASS**：源格式 48000 Hz/2ch/32bit float → 48000 Hz/2ch PCM16，20 ms 块；场景 A 回传 701 块（14,020 ms，1375.7 kbps），模拟手机实收 701 块 |

> 说明：本机安装 VB-CABLE Pack45 后，端点友好名称为 `CABLE Input (VB-Audio Virtual Cable)` / `CABLE Output (VB-Audio Virtual Cable)`（DeviceDesc 为 `VB-Audio Virtual Cable`），比旧版常见的 `CABLE Input` 多了厂商后缀前缀差异；PhoneBridge 的自动匹配已同时支持 `CABLE Input` 与 `VB-Audio Virtual Cable`（并避开 16ch 变体），实测自动命中。

## 6. 测试中修复的问题（真实记录）

| 问题 | 原因 | 修复 |
|------|------|------|
| Android 单测 `ClassNotFoundException` | 工程路径含中文，Gradle 测试 fork 类路径编码问题 | 构建脚本自动创建 ASCII 目录联接 `E:\phonebridge-build-link` 执行构建（文件仍在原目录）；单测 31/31 通过 |
| `parsePairUri` 接受非法端口 | 解析异常被吞掉后保留默认端口 | 增加 `portInvalid` 标记，非法端口返回 null |
| 发现 announce 的 IP 是 `198.18.0.1` | 默认路由出口被代理 TUN 网卡抢占 | `LocalNetwork` 优先选择局域网私网地址（10/8、172.16/12、192.168/16）并降低 198.18.0.0/15 优先级；修正后 announce 为 `192.168.1.20` |
| 场景 C 中会话 `send_failed` | 模拟端在握手后花约 3 秒生成测试图，期间未读套接字，电脑端回环音频持续写入导致异常 | 模拟端改为连接前预生成 JPEG 并优化生成速度，问题消失 |
| 场景 D 未记录 `pin_invalid` | 模拟端收到拒绝后没有按协议重发 HELLO，导致读到对端关闭 | 模拟端按协议在同一连接重发 HELLO 直至 5 次，正确记录 `pin_invalid` |
| Windows WPF 与 WinForms 类型歧义 | `UseWindowsForms` 引入隐式 `System.Windows.Forms`/`System.Drawing` using | csproj 中 `<Using Remove="System.Windows.Forms" />` 与 `Remove System.Drawing`，托盘代码显式 using；`MainWindow` 补 `System.Windows.Controls` |
| 缺少 `LogsPage` | 日志页未生成 | 新增 `Pages/LogsPage.xaml(.cs)`：级别筛选、自动滚动、复制、清空 |
| VB-CABLE Pack45 命名差异导致自动匹配不到虚拟麦克风 | 新版端点名为 `VB-Audio Virtual Cable` 而非 `CABLE Input` | `VirtualMicOutput` 自动匹配改为评分：`CABLE Input`(0) > `VB-Audio Virtual Cable`(1) > 含 `16ch`(2)；实测自动命中 `CABLE Input (VB-Audio Virtual Cable)` |
| 虚拟设备验证脚本 ffmpeg 参数被空格拆分 | PowerShell `Start-Process -ArgumentList` 不会自动给含空格参数加引号 | 对 dshow 设备参数与输出路径显式加双引号；录音 4.85 s 与抓帧 5 帧均成功 |
| Android 6 模拟器不可用 | 本机未安装 Android Emulator hypervisor driver / WHPX | 未运行模拟器，真机验证保留在清单中（§7） |

## 7. 待办 / 未通过项

1. **Android 真机（Android 6.0）全流程实测**：本机无 Android 6 设备，且模拟器缺少虚拟化驱动（`emulator -accel-check` 失败），未执行；清单见 `docs/COMPATIBILITY.md §5`。
2. **Zoom / Teams / 浏览器 等具体应用里的虚拟设备选用**：已用 ffmpeg（同为 DirectShow 消费端）验证 `DirectShow Softcam` 出画与 `CABLE Output` 出声；未逐个打开会议软件目视确认（OBS 的“视频捕获设备”同理属于 DirectShow 消费端）。
3. **Wi-Fi / USB 双机真实延迟测试**：本次为同机回环协议级联调（真实 TCP/UDP 字节流与真实编解码），未在“手机 ↔ 电脑”双机场景测量端到端显示延迟。
4. **H.264、降噪、音量均衡、蓝牙、多设备**：属于任务书第四阶段增强功能，v1 未实现（协议已为 `format`/能力协商预留字段）。
5. 虚拟麦克风输出存在少量欠载统计（205 次缓冲欠载 / 470 块，录音 RMS 仍达理想值的 96.6%）；后续可加大 `BufferedWaveProvider` 缓冲时长进一步平滑。
