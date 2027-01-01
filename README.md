# PhoneBridge

**点星科技 · 免费开源 · 本地互联 · 手机与电脑外设共享**

> ## ⚠️ 项目状态：半成品（WIP / 公开测试版）
>
> 本仓库是**开发中的半成品**，公开用于学习、交流与测试，**不是稳定可用的成品**，请勿用于生产或关键场景。
>
> - 核心链路（摄像头 / 麦克风 / 扬声器）已能跑通；多链路分流、蓝牙 RFCOMM、双向音量、延迟优化等仍在调试中，行为可能变化。
> - 已知问题：高负载下延迟偏高、极端网络抖动仍可能造成音频欠载、音量同步偶发不一致、部分界面仍在调整。
> - 不提供任何明示或默示担保（包括适销性、特定用途适用性）。使用风险自负；远程控制、关机等操作请谨慎。
> - 安装包见本仓库 **Releases**（`v1.2.26`：Windows Setup.exe + Android APK，驱动已内置），源码在 `main` 分支。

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

协议：**PhoneBridge Core Protocol v1**（`protocol/protocol.md`），帧版本化、通道复用、心跳/超时/自动重连、PIN 配对、幂等状态同步。

---

## 更新日志

> 所有正式发布的版本均在此按时间倒序记录；GitHub Releases 对应版本的正文同步提供 App 内「关于 → 检查更新 / 完整日志」可读的更新说明。

### 1.2.26（2027-01-01）

- **手机端界面整理（风格不变，归类更清楚、去掉重复项）**：
  - **总览**：只保留「电脑实时概览（摘要）+ 桌面小工具 + 连接电脑」。移除与监控页重复的「系统状态」大卡；桌面小工具只保留两个独立小工具（翻页时钟、音乐播放器）并铺满宽度，其余入口统一走右侧导航。
  - **监控**：补齐 GPU 使用率与磁盘活动（原分流页「PC 性能」里的数据），CPU/GPU/内存/网络/存储/电脑信息/连接质量全部集中在这一页。
  - **遥控**：去掉与总览、监控重复的连接统计（RTT、运行时长、发送、收发字节）；保留电脑媒体控制、系统音量、电脑快捷操作与自定义快捷槽位。默认快捷槽位不再重复「文件管理 / 系统设置」（这两个仍在应用启动器里）。
  - **应用**：移除与「遥控 → 电脑快捷操作」重复的「电源操作」卡片，只保留应用启动器，并加一行说明引导到遥控页；锁定/睡眠/重启/关机只在遥控页出现一次。
  - **分流**：改为单列可滚动布局，只保留「三通道启用 + 分流策略 + 链路并行状态」；移除重复的「链路组合 · 多选并行」（统一在「总览 → 连接电脑」的链路卡片里多选）与「PC 性能」（已迁到监控页）。
  - **设置**：设备与应用信息中的版本号不再写死（之前一直显示 1.2.10），改为读取当前安装版本。
- **修复右侧导航切页后内容停在旧页 / 半页的问题**：原因有两个——一是平滑滚动在慢设备上被打断后会停在两页之间；二是页面内的输入框（IP/PIN）保持焦点，分页容器为了把焦点控件滚回可见区域会把页面拉回旧页。现在导航切页改为瞬时对齐，切页前清掉焦点并收起键盘，同时禁止分页容器为焦点自动滚动。实测 8 个页面连续切换都能立即显示对应内容。

### 1.2.25（2027-01-01）

- **修复打开 Windows 系统相机后虚拟摄像头掉帧、整机卡顿**：Windows 11 虚拟摄像头媒体源之前每次收到样本请求都会立刻复制并回一帧；FrameServer / 相机实际请求频率远高于 30fps，导致它满速重复转换同一帧，单进程就吃掉 1~1.5 个 CPU 核。现在媒体源按真实帧到达节奏等待（新帧未到最多等 33ms，新帧一到立即返回），并修复了媒体源停止时接收线程的退出与资源释放。实测打开 Windows 相机时：FrameServer 从约 150% 降到约 4%，WindowsCamera 从约 107% 降到约 5%，PhoneBridge 从约 113% 降到约 24%；虚拟摄像头保持约 30fps 输出，界面延迟从约 680ms 降到 1~5ms。
- **DirectShow softcam 无人观看时不再空转送帧**：只有确有 DirectShow 消费者连接时才做 BGRA→RGB24 转换和共享内存拷贝；仅使用 Windows 11 虚拟摄像头（MF 通道）时不再浪费这份 CPU。
- **电脑端预览降载**：PhoneBridge 窗口最小化或离开概览页时停止刷新预览；被 Windows 相机等窗口盖住（非激活）时预览降到约 10fps，重新激活立刻恢复 30fps；预览缩放从高开销的 HighQuality 改为 Linear。
- **音乐播放器对照两张参考图重做**：
  - 风格 A「磨砂渐变」：左侧自适应圆角封面（无暗角），下方白色细条波形与极细进度线；右侧「曲名 — 歌手」大标题、居中歌词区（当前句用封面主色高亮）、时间与扁平的上/下曲/播放键；背景用封面的两组主色生成透亮的网状渐变。去掉了参考图里没有的 `NOW PLAYING` 卡片、圆底按钮、静音按钮和英文标题。
  - 风格 B「黑胶唱片」：左侧带哑光托盘的大黑胶，圆形封面面积更大并随播放持续旋转（暂停停在当前角度）；右侧曲名、歌手、居中歌词区，底部为极细进度线与扁平播放键；背景为封面综合色调压暗去饱和后的深色哑光渐变。
  - 两套风格都只保留左上角返回与右上角低干扰的「切换风格」，不显示收藏按钮；切换选择会记住；播放/暂停、上/下一首与进度拖动反控电脑端仍然可用。
  - 注：歌词源暂未接入，歌词区目前按参考图排版显示占位文字（风格 A 用封面主色高亮当前句，风格 B 用白色），后续接入歌词可直接沿用同一排版。

### 1.2.24（2027-01-01）

- **修复 Windows 11 虚拟摄像头 `IMFVirtualCamera.Start` 返回 0x80070005 拒绝访问**：Frame Server 以 LocalService 身份加载媒体源，当用户把 PhoneBridge 安装在个人目录（如 `C:\Users\...`）时，服务账号默认无法读取目录中的 DLL。Setup 现在会给安装目录授予 LocalService 只读/执行权限，Windows 11 相机虚拟摄像头可直接启动，无需手动改权限。
- 其余驱动与安装内容保持 1.2.23：官方 VB-CABLE 基础版驱动已内置并自动安装，触控板驱动、DirectShow softcam 与 Windows 11 虚拟摄像头注册均自动执行；安装包仍只需一个 Setup.exe 和一个 APK。

### 1.2.23（2027-01-01）

- **彻底修复「麦克风被扬声器放出来」**：1.2.22 依赖的软件回声消除没有覆盖虚拟麦克风 120ms 预缓冲，导致开麦时自己的声音仍会混进电脑声音回传。Windows 11（build 20348+）现改用系统原生的**进程回环**捕获系统声音，并排除 PhoneBridge 自身进程树——手机麦克风只写入 CABLE Output 虚拟麦克风，不会再出现在电脑→手机的声音回传里，麦克风和扬声器可以同时开启。
- **旧系统安全兜底**：Windows 10 等不支持进程回环的系统，若默认输出是 VB-CABLE 且麦克风开启，会自动暂停这一路系统声音回传，宁可暂时不回传也绝不把麦克风播回来；关闭麦克风后恢复正常。
- **麦克风灵敏度提升**：手机端采集增加 2 倍固定增益+限幅，继续使用 VOICE_COMMUNICATION 的硬件回声消除/降噪，更轻的说话声更容易被电脑识别。
- **安装包真正一体化**：PhoneBridge-Setup.exe 内置并自动静默安装/注册 VB-CABLE 基础版驱动（官方原包未修改，来源 www.vb-cable.com，Donationware）、虚拟触控板驱动、DirectShow softcam 虚拟摄像头注册，以及 Windows 11「PhoneBridge Camera」媒体源 COM 注册。用户只需要一个 Setup.exe + 一个 APK，不再需要另外下载驱动。
- 发布页只保留 Windows 安装程序与 Android APK 两个安装文件；源码、便携目录仍保留在仓库用于开发。

### 1.2.22（2027-01-01）

- **扬声器 / 麦克风跑不满的真正根因（已定位并修复）**：VB-CABLE 回环的软件回声消除原先在 WASAPI 采集线程上跑 48kHz × 4096 阶 NLMS。实测打开麦克风后，回环块率从 50 块/秒掉到约 41 块/秒，扬声器 PCM 只能到约 1.2Mbps、听起来断续。现改为 24kHz 抽取域 × 2048 阶（仍覆盖约 85ms 回声延迟），计算量降约 4 倍：麦克风+扬声器同时开启时回环回到 48~51 块/秒，扬声器约 1.5~1.6Mbps、麦克风 44.1kHz 单声道约 704kbps（标称 705.6kbps）。
- **麦克风与扬声器可同时开启**：移除「开麦就硬静音回传」的互斥逻辑；默认输出为 VB-CABLE 时靠优化后的回声消除避免手机麦克风被回传，若把 Windows 默认输出改为真实扬声器/耳机则彻底不走回声消除。
- **修复多链路状态回环 / 重连竞态**：对端 STREAM_STATE 只应用、不再原样回发；电脑/手机都以主链路作为通道状态权威，副链路迟到帧不再覆盖主链路。修复电脑重启或三链路重连时扬声器/WASAPI 每秒被启停几十次、麦克风实际没启动但界面显示开启的问题。
- **音频统计不再虚高/虚低**：PC 端多链路同一时刻的视频/音频码率取各链路最大值而不是相加（帧只会走一条链路）；手机端按链路汇总发送统计，主链路没分到音频也不会显示 0。
- **扬声器延迟回落**：启动预缓冲 120ms → 60ms、队列上限 800ms → 320ms，减少「越听越慢」和拖拽感。
- **音乐播放器重做（两套可切换风格，无收藏按钮）**：
  - 风格 A「磨砂渐变」：左下大圆角封面、封面取色渐变背景、右侧曲名/歌手/歌词占位/波形/控制；
  - 风格 B「黑胶唱片」：封面嵌在唱片中心、播放时持续旋转、深色封面取色背景；
  - 右上角「切换风格」，选择持久化到本地设置。
  - Windows 系统媒体会话现在会读取专辑封面（Thumbnail），压成最长边 320px 的 JPEG，通过 `media_state` 新增的 `cover` / `coverHash` 字段回传（变化时或每 5 秒补发，手机端仅在哈希变化时解码）；无封面时背景回退品牌绿。
  - 歌词暂无可用的系统来源，先显示「歌词暂未接入」，不伪造歌词内容。

### 1.2.21（2026-12-31）

- **修复帧率档位被自己限死**：Camera1 的节流从 `nextFrameNs = now + interval` 改为相位累进 `nextFrameNs += interval`（落后时对齐现在）。以前 20fps 输入选 15fps 时会把可用帧成对跳过，只剩 ~10fps；现在 15fps 档能稳定跑到 ~15fps，30fps 档不再被节流误伤。
- **性能趋势 CPU 与任务管理器同源**：PDH 计数器由 `% Processor Time` 改为任务管理器实际显示的 `% Processor Utility`，避免趋势数字与任务管理器不一致。

### 1.2.20（2026-12-31）

- **回退 1.2.18 的「USB 在线时所有通道强制只走 USB」调度**：该改动让三链路同时在线时相机/麦克风/扬声器出现异常（数据有到达但界面无画面/无处理），恢复 1.2.17 已验证的评分调度（多链路并存仍保留，Wi-Fi/蓝牙不再被 USB 占用阻塞）。
- 保留 1.2.18 的音频预缓冲、麦克风回声硬静音、触控板相对移动/平滑；保留 1.2.19 的「仅单选 USB 才弹未就绪引导」——无 USB 时 Wi-Fi/蓝牙仍可独立连接。

### 1.2.19（2026-12-31）

- **三条链路独立可用（不再依赖 USB/adb）**：移除“只要勾选了 USB，USB 未就绪就弹引导拦住 Wi-Fi/蓝牙连接”的门控——只有**仅选 USB** 时才弹 USB 未就绪引导；选了 Wi-Fi / 蓝牙的组合会立即连接，USB 不在时 Wi-Fi/蓝牙照常独立连接，USB 在后台重试。
- 配合 1.2.18 的 USB 优先调度：USB 一旦恢复 ACTIVE 自动切回 USB；断掉后自动回退 Wi-Fi/蓝牙。
- 修复后手机端 1.2.19 的预览页见「扫码连接电脑」按钮（1.2.18 已加，但当时手机未成功安装）。

### 1.2.18（2026-12-31）

- **音频预缓冲加大（扬声器 / 麦克风）**：扬声器启动水位 40ms → 120ms（队列上限 6 → 40 块，≈800ms）；虚拟麦克风 Watermark 预缓冲 60ms → 120ms，最大缓冲 260ms → 800ms；麦克风播放队列 24 → 200。宁可晚几十毫秒，也不在数据尚未到齐时边下边播导致欠载咔咔。
- **禁止麦克风被扬声器回放**：默认输出为 VB-CABLE 时回环里会混入虚拟麦克风；现在麦克风通道开启期间直接不发送这一路回环（硬静音），不再依赖会残留的 NLMS 回声消除。关闭麦克风后扬声器照常回传。
- **触控板相对移动修复**：手指抬起后清空上一手势的原始坐标状态（以前没清 → 下一次落指第一帧拿旧位置做差，光标会跳一大段）；单指位移改用带浮点残差的速度自适应平滑（参考 One Euro Filter 思路），抑制抖动又不丢慢速移动；移动上报 14ms → 8ms。
- **链路优先级**：USB 在线时控制/音频/视频只走 USB；无 USB 时 Wi-Fi 与蓝牙同级参与调度（不再三条链路同时在线时把视频丢到高抖动的 Wi-Fi/蓝牙）。

### 1.2.17（2026-12-31）

- **修复 1.2.16「所有连接方式都连不上」**：
  - Windows 服务端把同一条 `NetworkStream` 的读/写包进同一个 `BufferedStream`，读缓冲有预读时写入抛 `Cannot write to a BufferedStream...` → 握手成功后立刻 `send_failed` 无限重连。改为独立的读/写缓冲（`DuplexBufferedStream`）。
  - 蓝牙 RFCOMM 的 `HandleStreamAsync` 在 `session.Run()` 后立即返回，调用方 `finally` 把还在用的流/socket 释放 → 握手后 6–43ms `connection_lost`。改为等 `WaitForClosedAsync()` 会话真正结束才返回。
- **Android 相机帧率修复（USB 11fps → 提升）**：Camera1 显式设置 preview fps range（30/24/15）；4 个相机回调缓冲直接交给编码线程（去除回调中的 1.4MB 复制）；H.264 编码输入用 3 块复用缓冲（每帧 `new byte[1.4MB]` → 0 分配）。
- **音量完全双向同步**：手机音量键/音量面板改为调 Android **系统媒体音量**（STREAM_MUSIC），电脑音量变化也直接改手机系统媒体音量（不再只调 App 内 AudioTrack 增益）；不再要求扬声器通道已开启才同步。
- **触控板点击修复**：左/右按键发送专用 button 包（不携带假触点）→ PC 端 `SendInput` 一次 DOWN+UP；点击不再把光标拉到屏幕固定位置，也不会长按不抬。触控板表面单指轻点仍按手势识别。
- **多链路操作简化**：总览三张链路卡恢复多选（Wi-Fi / USB / 蓝牙 任意组合），点选后即按新组合连接/自动重连；「链路组合」页的链路按钮点击后立即应用，不再需要再点「应用」。
- 修复 `TransformBgra32` 180° 旋转未翻转像素（2 个单测）。
- `.gitignore` 之前误把 CppWinRT 的 `cppwinrt.exe` 隐藏，新克隆无法编 VCam；已纳入仓库。
### 1.2.16（2026-12-31）

- **修复总览链路误连与闪断风暴（USB 强制拉起 Wi-Fi / 主链路来回跳）**：
  - 删除 `BridgeEngine.connect()` 中「USB 为主且检测到 Wi-Fi 地址就自动把 Wi-Fi 加入链路组合」的隐式逻辑，连接过程不再篡改用户勾选的链路集合；默认链路组合改为单条 Wi-Fi。
  - 总览页三张链路卡改为**单选互斥、点击即连接**：点 Wi-Fi 只连 Wi-Fi，点 USB 只连 USB，点蓝牙只连蓝牙；需要多链路并行时到「多链路」配置页显式勾选组合，并改为点「应用」即时断开重连生效。
  - 修复「握手成功几十毫秒即被关闭 → 清零重连计数 → 永远 1000ms 无限闪断」的死循环：新增连续闪断统计与指数退避（1/2/4/8/15s + 抖动），连续 6 次短时断开自动暂停该链路重连并给出明确提示；只有稳定在线超过 10 秒才复位退避。主链路增加粘滞，在线时不再被更高优先级链路抢占，消除「当前主链路=USB/Wi-Fi」来回跳。
  - 修复点击蓝牙卡时未选配对电脑就先发起连接导致 `bt_no_device` 闪退的问题：先选配对设备再自动连接。
- **USB 新设备兼容性与首次授权引导（含免 ADB 直连）**：
  - USB 面板新增实时诊断：后台探测 `127.0.0.1:47811` ADB 隧道与手机 RNDIS「USB 网络共享」网卡，显示「已就绪 / 未建立」及具体解决步骤；点 USB 卡或「连接」时若两条路径都未就绪，弹出可操作引导（打开开发者选项 / 开启 USB 网络共享 / 一键改用 Wi-Fi），不再「无任何反应」。
  - 新增**免 ADB 的 USB 网络共享直连**模式：开启手机「USB 网络共享」后由 RNDIS 网卡自动推导电脑网关 IP（如 `192.168.42.1` / `192.168.137.1`），也可手动指定；链路仍按 USB 处理，无需 adb reverse、无需 USB 调试授权。
  - 针对 USB 3.2 Gen2 手机接 USB 3.2 Gen1 电脑口识别异常的情况，明确提示换 USB 2.0 口/数据线或改用 Wi-Fi/蓝牙，避免整个软件不可用。
- **电脑端左上角品牌图标统一 3A**：Windows WPF 主窗口左上角由旧「PB」文字块替换为 3A 荧光绿底墨黑桥扣图标，Linux 顶栏同步加入 3A 图标；窗口/任务栏图标仍为同一图形源。
- 同步产出 Android / Windows 10·11 / Linux 全平台 **1.2.16** 安装包。

### 1.2.15（2026-12-31）

- **键盘快捷键槽位与自定义组合键（参考「自定义键盘(可定义组合键)」交互）**：
  - 键盘页新增一排**一键快捷键槽位**：预置 `Ctrl+A / Ctrl+C / Ctrl+V / Ctrl+X / Ctrl+Z / Ctrl+Shift+Esc / Shift+Win+S / Alt+F4`，点击即发组合键，无需先点亮修饰键再用输入法打字；另预留 **6 个空白自定义槽位**。
  - 点空白槽位或**长按任意槽位**打开自定义编辑器：多选 Ctrl / Shift / Alt / Win 修饰键 + 从 A–Z、0–9、F1–F12、Esc/Tab/Enter/方向键等主键网格中点选，实时预览组合名，支持保存、删除槽位与恢复默认预设；槽位本地持久化，重启不丢。
  - 同时修复「点亮修饰键 + 手机输入法打字」的组合键触发：取提交文本首个 ASCII 字母/数字（兼容中文输入法一次提交 `"c "` 或先结束组合态），并加 150ms 同键去重，避免重复触发。
  - 快捷键不弹软键盘即可使用，保持「点击才调出键盘」；同步产出 Android / Windows 10·11 / Linux 全平台 **1.2.15** 安装包。

### 1.2.14（2026-12-31）

- **彻底移除码率硬上限，按所选分辨率/帧率跑满链路实际能力**：
  - 删除 `H264Encoder.chooseBitrate` 的 24Mbps 与自适应控制器的 40Mbps 固定封顶（仅保留 `int` 类型溢出保护），不再出现「设定上限后实际速率只跑到上限百分之几」的问题；起步码率提高到约 `0.40 bit/pixel`（720p30 ≈ 11Mbps、1080p30 ≈ 25Mbps），给 VBR 硬编留足余量。
  - 自适应探测重构为**无上限 AIMD + 产出饱和检测**：无拥塞时持续乘性上调目标码率，不设「实测达到目标百分之几」的限速门槛；出现积压/丢帧/高 RTT 时退让到贴近实测吞吐，只给音频与控制帧留少量余量；连续上调后实测吞吐不再增长时动态停在饱和点，链路转好后继续上探。
  - 拥塞丢帧改为**只统计当前视频承载链路**，避免蓝牙等其它链路丢帧误压 Wi-Fi / USB 视频码率；`linkSnapshots().maxMbps` 改名 `refMbps` 并明确其仅为选路打分权重、不是带宽上限。
  - 「速率探测」日志增加饱和轮次，便于确认编码器产出是否已到顶；新增单测验证起步码率无 24Mbps 封顶且无整数溢出。
  - 同步产出 Android / Windows 10·11 / Linux 全平台 **1.2.14** 安装包。

### 1.2.13（2026-12-31）

- **传输速率全面优化（Wi-Fi / USB2.0 重点，不设人为带宽上限）**：
  - **H.264 码率无上限自适应探测（AIMD）**：按当前分辨率/帧率对应的基准码率起步，每 1.5 秒依据实测发送速率、队列积压、丢帧增量与 RTT 乘性上调探测链路真实容量，出现拥塞时乘性退让；仅保留 40Mbps 防溢出护栏，不做业务限速，USB / Wi-Fi 能跑多高跑多高，稳态下自然为音频与控制帧预留约 10~15% 余量。支持通过 `MediaCodec.setParameters(KEY_BIT_RATE)` 在编码运行中动态调速，兼容 Android 6.0。
  - **发送/接收 IO 吞吐优化**：Android 帧头与负载分离写入消除每帧整帧内存拷贝；TCP 输出加 64KB 缓冲并按延迟策略刷出（控制/音频立即刷出，视频在队列排空或 8ms 时刷出），发送缓冲提升至 512KB；电脑端接收缓冲提升至 2MB 并加 64KB 缓冲流，大幅减少 24 字节帧头带来的系统调用。
  - **拥塞判定修复**：视频队列容量提升至 10 帧，拥塞阈值放宽至 8 帧、RTT 滞回放宽至 1500ms，且按具体链路（而非主会话）读取队列水位，避免 USB/Wi-Fi 稍有波动就丢 P 帧并反复请求 IDR 导致吞吐塌缩。
  - **速率诊断日志**：每 3 秒输出一次视频承载链路的实测 kbps、自适应目标码率、视频/音频积压、丢帧增量与 RTT，便于定位瓶颈在采集编码端还是链路传输端。
  - 同步产出 Android / Windows 10·11 / Linux 全平台 **1.2.13** 安装包。

### 1.2.12（2026-12-31）

- **三端应用图标统一为「荧光绿桥扣」方案（3A）**：
  - Android 端 `mipmap-*`（mdpi / hdpi / xhdpi / xxhdpi / xxxhdpi，含圆形图标）、自适应图标背景 `#C9F36A` 与透明前景全部替换为新版桥扣图形，解决 Android 1.2.11 仍显示旧「手机 + 箭头」图标的问题；Windows 10/11 与 Linux 保持同一套图标，**Android / Windows 10·11 / Linux 三端图标完全一致**。
  - 图形为荧光青柠绿（`#C9F36A`）圆角底 + 墨黑（`#0D1611`）双开口环与中央横梁，呼应 App 内荧光绿品牌色，在 16–64px 小尺寸下仍保持清晰辨识度。
  - 同步更新 Android / Windows / Linux 版本号与安装包，全平台统一 **1.2.12**。

### 1.2.11（2026-12-31）

- **Linux 桌面客户端正式上线，Android / Windows 10 / Windows 11 / Linux 全平台同步**：
  - 新增 `linux/PhoneBridge.Linux`（.NET 8 + Avalonia），复用 `PhoneBridge.Core` 的会话、UDP 发现、H.264/Opus 协议与触控板/键盘引擎；多链路连接总览页、蓝牙服务状态、输入后端状态、设置与运行日志均可在桌面查看。
  - Linux 蓝牙通过原生 `AF_BLUETOOTH / BTPROTO_RFCOMM` 监听，并尽力用 `sdptool` / BlueZ D-Bus 注册 SPP 与自定义 UUID 的 SDP 记录；触控板与键盘沿用 `/dev/uinput` → X11 XTest 自动降级（deb 包附带 `99-phonebridge-uinput.rules` udev 规则）。
  - 同步产出 **AppImage / deb / tar.gz** 三种 Linux 安装包；Windows 10/11 共用同一份 Setup exe，Android APK 独立发布，全平台统一 **1.2.11**。
- **蓝牙协议 4.2–5.4 兼容与能力协商**：
  - `HELLO` / `HELLO_ACK` 新增向后兼容的 `bluetoothInfo`（`minSpec=4.2`、`spec` 本机控制器版本、`transport=br-edr`、`profile=spp`、`maxFrameBytes`、`encrypted`），旧客户端省略字段时按 4.2 基线运行，不破坏既有握手。
  - Windows 读取本机蓝牙适配器规范版本并注入 `PhoneBridgeServer.LocalBluetoothInfoProvider`；Android 声明 4.2 兼容基线并据协商结果限制蓝牙帧大小、保留加密/非加密回退；Linux 从 `hciconfig` / `bluetoothctl` 读取版本并上报。
  - 同步更新 [protocol/protocol.md](protocol/protocol.md) §13 蓝牙 RFCOMM 章节。
- **总览首页多链路连接区域重做（解决「反人类」交互）**：
  - 常驻 **Wi-Fi / USB / 蓝牙三路链路状态带**，在线、连接中、重连中、未启用、失败原因一目了然，点击卡片即可直接勾选/取消参与链路，不再需要「保存并重连」二次确认。
  - 底部单一「连接」按钮按当前状态自动切换（连接 / 断开 / 监听 / 停止监听），标签与按钮位置恒定；点击链路不再跳系统设置或悄悄断开已有会话，在线方式胶囊实时同步 `Wi-Fi + USB + 蓝牙` 组合。

### 1.2.10（2026-12-31）

- **总览页整理，消除混乱与跳动**：
  - Wi-Fi / USB / 蓝牙 / 监听四种连接方式统一放在同一行标签中，不再把「监听」单独放在右上角；标签文字固定、样式仅在选中状态变化时更新。
  - 右列「连接电脑」改为定高卡片：标题、标签、面板、底部「连接」按钮与状态行位置恒定；切换标签只改变中间面板内容，发现电脑列表限高并内部滚动，不再把底部按钮顶上顶下。
  - 左列三张卡片（电脑实时监控 / 系统状态 / 桌面小工具）随屏高填充并垂直居中，左右两列对齐；统一「电脑 · 实时监控」「在线链路」等中文文案。
- **连接状态与模式显示纠错**：
  - 修正纯蓝牙模式在监控页被误显示为「监听」的问题（`MODE_TEXTS` 补齐蓝牙项并修正索引上限）。
  - 总览右上角新增在线方式胶囊，「在线链路」与胶囊实时同步所有在线链路组合（如 `Wi-Fi + USB`），不再依赖 PC 统计包更新。
- **统一连接操作**：蓝牙面板移除与底部重复的绿色主连接按钮，Wi-Fi / USB / 蓝牙均由底部「连接」执行；切到「蓝牙」标签且未选设备时自动弹出已配对设备选择器，同时保留「蓝牙附加链路」开关以与 Wi-Fi/USB 并行。
- **更新日志补全**：补齐 1.0.0 ~ 1.2.11 每个版本的更新摘要；补写 GitHub Release `v1.2.9` 的空日志，并修正 App 内残留的旧版本号文本。

### 1.2.9（2026-12-30）

- **修复蓝牙链路「直接不可用」（Windows 11 + Android 6.0 重点兼容）**：
  - 电脑端 `BluetoothRfcommServer` 重写：绑定保护级别回退时重建 `StreamSocketListener`（旧版在同一半绑定 listener 上重试导致整个蓝牙服务启动失败）；同时注册 **PhoneBridge 自定义 UUID + 标准 SPP UUID `00001101-...`** 两套 SDP 服务，并开启无线电可被发现广播；启动前检查本机蓝牙适配器与开关状态。
  - 手机端 `BridgeConnection.bluetoothConnect()` 重写：改为按需逐个创建候选 socket，依次尝试加密/非加密（`createInsecureRfcommSocketToServiceRecord`）的自定义 UUID 与 SPP UUID，最后反射通道 1~4 兜底；Android 6.0 上无输入/显示能力的 Windows 蓝牙适配器不再因 secure link key 认证失败而连不上；单候选超时从 8s 降为 5s，蓝牙失败退避拉长避免线程堆积；提前校验系统配对状态并给出明确原因。
  - 新增蓝牙主链路模式：蓝牙面板可一键以纯蓝牙主链路连接（不再被 Wi-Fi 主机地址校验拦截），也可把蓝牙作为 Wi-Fi/USB 之外的并行附加链路。
- **消除「蓝牙静默不可用」与多链路只显示一个的排查盲区**：
  - 电脑端概览页「设备与连接」新增 **蓝牙服务状态行**，直接显示就绪 / 部分就绪 / 启动失败原因（如未开蓝牙、无适配器、SDP 绑定失败）。
  - 手机端蓝牙面板显示最近一次蓝牙失败原因与配对提示；连接失败弹窗改为蓝牙专属文案，不再误报「请检查 IP、端口与网络」。
  - 双端版本统一升级 **1.2.9**（Android `versionCode 12`，APK 签名指纹不变可覆盖安装；Windows Setup exe / 便携包同步更新）。

### 1.2.8（2026-12-30）

- **修复帧率从初代约 20fps 掉到 3~4fps 的核心瓶颈**（重点适配 Windows 11 + Android 6.0 / API 23 老机，如红米 Pro）：
  - 根因 1：Camera2 在采集回调线程逐字节调用 `ByteBuffer.get()` 做 UV 交错（720p 每帧约 46 万次 JNI 调用），单帧转换耗时约 200ms；H.264 编码器又用逐字节 `ByteBuffer.put()` 给 MediaCodec 喂帧（每帧上百万次 JNI 调用）。现已全部改为「整行批量读写 + 纯 Java 数组处理」。
  - 根因 2：Surface 零拷贝硬编优先——Camera2 非 LEGACY 设备直接把画面输出到 `MediaCodec.createInputSurface()`（相机 → 硬编无 CPU 像素拷贝，参考 scrcpy `CameraCapture` / Grafika），双 target 失败自动退回单编码 Surface target，再退回字节 NV12（优先显式 `COLOR_FormatYUV420SemiPlanar`，兼容联发科 Android 6.0 编码器），最终兜底 MJPEG。
  - 根因 3：H.264 多链路跳动与关键帧风暴——旧版 `pendingVideo >= 4` 就跨链路切视频，PC 收到另一链路帧又抢占主视频源并 flush 解码器，陷入「丢帧→flush→等 IDR」死循环；同时每次丢帧新建线程刷 `requestKeyFrame`。现改为视频链路强粘滞 + 队列满只丢当前 P 帧（新 IDR 到达才清旧队列）+ 关键帧请求 500ms 限频合并 + PC 区分「解码器正常缓冲」与「真实解码错误」，不再因 `dec=0` 误清解码器。
  - 背压控制：手机端 Socket 发送缓冲从 2MB 降为 256KB，MJPEG 发送队列限 2 帧最新优先，编码器开启 100ms 自动补帧（`REPEAT_PREVIOUS_FRAME_AFTER`），GOP 2s 并支持按需 IDR。
- **修复多通道卡顿与连接方式显示**：
  - 电脑端「设备与连接」新增 **Wi-Fi / USB / 蓝牙 三路状态徽标**（绿色为在线、标注主链路），「连接方式」同时显示所有在线链路组合（如 `Wi-Fi + USB`），不再只显示单一连接方式。
  - 手机总览「连接电脑」卡片重做：Wi-Fi / USB / 蓝牙 按钮固定文字只切换面板，不再因文字变化跳动、不再点击就自动断开重连或清掉对方链路组合、不再一点蓝牙就跳到系统设置；蓝牙面板提供链路开关、App 内已配对设备选择与显式「去系统设置配对」小按钮。
- **键盘与触控板借鉴开源项目增强兼容性**：
  - 键盘（参考 KDE Connect `KeyInputConnection` 与开源远程输入实践）：补 `finishComposingText` 语音/手写输入兜底；`IME_FLAG_NO_FULLSCREEN` 横屏不强制全屏输入框；Windows 端注入 `SendInput` Unicode 时临时 `ImmAssociateContext` 解绑前台窗口中文输入法上下文并在结束后恢复，避免中文被输入法吞字/改写，部分发送失败自动补发。
  - 触控板：确认触控事件已按最新状态单帧合并 + 定间隔发送（与 `galaxy-trackpad` 一致），电脑端优先 VHF 用户态精确触控板驱动（`VhfUm.dll` 桥接 `vhf.sys`，非内核直调），降级 Win11 原生注入 / SendInput。

### 1.2.7（2026-12-30）

- **应用内更新日志可读性**：`formatNotes` 自动把 Markdown 排成干净的中文格式（去掉 `#`、`*` 等符号），新增「完整日志」按钮，点击或直接点击日志正文可打开大窗口滚动查看全部内容，并可直接点「下载更新」。
- **全新应用图标**：改为墨绿黑底 + 荧光绿「触控板 + 鼠标指针」图标，含圆角/圆形/自适应图标适配。
- **主页入口更显眼**：顶栏新增荧光绿文字按钮「触控板 / 键盘」，点一下直接打开触控板与键盘模块。
- **键盘点击才弹出**：进入键盘分页默认不弹软键盘，点中间提示卡片才调出手机默认输入法，点「收起键盘」或按返回键立即收起，不再一直挂着。
- **字体兼容**：修复键盘图标字符在部分手机字体下显示为小方框的问题（`versionCode 10`；Windows 端继续配合 1.2.4）。

### 1.2.6（2026-12-30）

- **更换全新应用图标**：由蓝色「手机连显示器」图标换成墨绿黑 + 荧光绿「触控板 + 鼠标指针」新图标（含圆角、圆形与自适应图标适配）。
- **顶栏新增显眼入口按钮「触控板 / 键盘」**：取代原先无文字的小圆图标，一眼可见、一点直达。
- 包含 1.2.5 的全部键盘修复（`versionCode 9`）；附手机当电脑触控板 + 键盘的完整上手说明。

### 1.2.5（2026-12-30）

- **手机端热修复：键盘改为点击才弹出**（`versionCode 8`），解决 1.2.4 进入键盘分页一直挂软键盘的问题：
  - 进入「键盘」分页不再自动弹软键盘，方便直接使用 Esc / Ctrl 组合 / 方向键 / F1–F12 功能键。
  - 点击中间提示卡片、右上角「调出键盘」或底部候选框才调出手机默认输入法；点「收起键盘」或按返回键立即收起，并清掉输入框焦点与未提交拼音候选，切页、旋转、切后台回来不会自动弹回。
  - 返回键顺序：先收键盘 → 再回触控板分页 → 再退出；切回触控板或前台时自动收起键盘并释放触点与修饰键防卡键。
- Windows 端无需重装，继续配合 1.2.4。

### 1.2.4（2026-12-30）

- **虚拟触控板驱动 + 自动安装器 + 安装包自带**：
  - 自研 UMDF2 用户态驱动 `PhoneBridgeTP.dll` 配合 Windows 内置 VHF（`vhf.sys`）模拟标准 Precision Touchpad，**无需内核 `.sys`、无需关 Secure Boot、无需开启测试签名**；INF 已修复纯声明式并通过微软官方 `Inf2Cat` 校验（Errors: None），`.dll` 与 `.cat` 由项目自签名证书签名（私钥仅存开发机，仓库只放公钥 `.cer`）。
  - 新增独立自动安装程序 `PhoneBridge.TouchpadDriver.exe`：支持图形窗口与 `--install`/`--uninstall`/`--repair`/`--status`/`--silent` 命令行，非管理员自动 UAC 提权，自动导入证书到 `LocalMachine\Root` 和 `TrustedPublisher`、创建/复用 root 设备并绑定驱动；卸载时自动移除设备节点、`oem*.inf` 驱动包与精确匹配指纹的证书。
  - Inno 安装包新增默认勾选的「安装虚拟触控板驱动」任务（安装时自动执行、卸载时自动清理），开始菜单附带「触控板驱动管理」；便携包同样附带 `touchpad-driver/` 四件套与一键安装/卸载 `.bat`。
  - 电脑端 `TouchpadEngine` 重写自动降级链并修复两个关键 bug：旧版 `CreateSyntheticPointerDevice2(PT_TOUCHPAD)` 句柄未赋给 `_device` 导致原生模式失效、以及 Windows 10 未按 `Build >= 22000` 拦截误用 Win11 原生 API。
- **原生输入法电脑键盘**：新增协议消息 `0x62 KEYBOARD`（8 字节小端头 + UTF-8 文本或 VK 键码 + mods），双端按码点安全分片；`ImeEditText` 拦截 `InputConnection` 只把 `commitText` 已提交文本发到电脑，不重复、不丢字。断开连接自动 `ReleaseAll` 防卡键。
- 双端协议/应用版本统一升级 **1.2.4**（Android `versionCode 7`，APK 证书指纹与 1.2.3 完全一致，可直接覆盖安装）。

### 1.2.3（2026-12-30）

- **修复「已连接但零数据 / 手机开硬件开关电脑不响应」核心回归**（详情见提交说明与测试）。
- **修复 Lint 检出的真机隐患**：补充 `BLUETOOTH_SCAN` 权限声明与运行时权限检查（Android 12+ 蓝牙连接不再因权限抛 SecurityException）；修复 Android 6.0（API 23）上 APK 更新下载调用 API 24 `getContentLengthLong` 崩溃的问题；修复 Turkish 等系统语言下 `toLowerCase()` 区域化导致链路名解析异常。
- **修复 PC 选择 60 fps 被手机拒绝**的问题（`set_video_config` 帧率校验放宽到 5–120 fps）。
- **修复 H.264 解码误判**：SPS/PPS 参数集包不再计为解码失败，等待关键帧期间丢弃孤立 P 帧并主动请求 IDR。
- **新增触控板模块**：实现与算法参考并移植自开源项目 [Galaxy Trackpad](https://github.com/sansiuchicom/galaxy-trackpad)（MIT License，原版权保留于 `third-party/LICENSES/MIT-galaxy-trackpad.txt`），网络传输与 UI 为本项目原生集成。

### 1.2.1（2026-12-29，含 1.2.0 性能与连接改造）

- **Android 1.2.1 UI 修复**：开关改为白色圆头更清晰；多链路并行状态卡改为三张等宽卡片同屏显示，按真实连接状态显示「已连接 / 连接中 / 重连中 / 等待接入 / 未连接 / 未启用」，修复速率重复累加与「○ 连接中」误报。
- **顶栏新增「关于」入口**：内置点星科技商标、版本号、开发者信息（开发者 small-star-wei · 邮箱 xwei88390@gmail.com · 开发团队 点星科技）、在线检查更新 + 一键下载安装（GitHub Releases API 自动限流兜底网页通道，无更新不误报）。
- **视频（1.2.0）**：MediaCodec H.264 硬件编码替代 JPEG 软压（自动回退 MJPEG），Windows 端 FFmpeg 解码 + 并行旋转/镜像；调度器 USB 参考带宽 200Mbps / Wi-Fi 80Mbps，支持 60fps。
- **音频（1.2.0）**：Wi-Fi 独立 UDP + Opus 音频通道（端口 47812）消除 TCP 队头阻塞，虚拟麦水位迟滞缓冲消除断字。
- **多链路（1.2.0）**：修复监听模式 Wi-Fi 链路被主会话抢占、拒绝第 2 条连接的问题；补齐蓝牙权限与自动配对设备选择；Wi-Fi 发现改用真实来源 IP；安装包自动配置 Windows 防火墙规则与内置官方 ADB。
- 附件：`PhoneBridge-1.2.1.apk` + `PhoneBridge-Setup-1.2.0.exe`；全部安装包统一放在 `binaries` 分支。

### 1.0.0（2026-12-27，公开测试版 v1.0.0-beta.1）

- 首个公开测试版（半成品 / WIP，commit `1e91367`）：Android 6.0+（API 23）与 Windows 10/11 本地互联原型，手机摄像头 / 麦克风 / 扬声器共享给电脑，含反控与多链路调度（Wi-Fi / USB / 蓝牙）。
- **多链路并行**：Wi-Fi、USB（adb reverse）、蓝牙 RFCOMM 可同时在线；`HELLO.link`、`link_plan`、`link_status` 见 [protocol/protocol.md](protocol/protocol.md) §13。Android 端已配对电脑蓝牙可在「分流」页点击 MAC 框选择。
- **通道 × 链路调度**：video / microphone / speaker 可各自选择允许链路，相机可分配更高额度；`audio_priority` 过载时优先音频。默认视频只走 Wi-Fi+USB，不把 720p 视频塞进蓝牙。
- **双向音量同步**：手机/电脑任一端调音量都会同步另一端；手机物理音量键与 Windows 键盘音量键（Ctrl+Shift+↑/↓/M）均可映射。
- **性能指标**：优先使用 Windows PDH 计数器（与任务管理器同源）：CPU、内存、GPU、磁盘、网络；失败时回退 Win32。
- **虚拟摄像头**：Windows 端 DirectShow Softcam，可在 OBS / Zoom / Teams / 浏览器中选用；Windows 11 虚拟摄像头需在设置页点击注册。
- 手机端「分流」页重做为三通道激活中心，六页布局压缩为一屏不裁切。
- 已知问题：高负载下延迟偏高、扬声器音频可能卡顿、音量同步偶发不一致、多链路分流仍在调试；不提供任何明示或默示担保。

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

- **Android**：只需安装 `PhoneBridge-1.2.26.apk`（支持 Android 6.0 及以上）。也可在 App 顶栏「关于」中一键检查并下载更新。
- **Windows 10 / Windows 11**：只需运行 `PhoneBridge-Setup-1.2.26.exe`。安装器已内置 ADB、H.264 解码库、.NET 运行时、虚拟触控板驱动与安装器、DirectShow softcam、Windows 11 虚拟摄像头媒体源，以及官方 VB-CABLE 基础版驱动包；安装过程会自动安装/注册这些组件，无需再手动下载驱动。VB-CABLE 安装后如未立即生效，重启一次电脑即可。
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
