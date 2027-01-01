# PhoneBridge Core Protocol v1

PhoneBridge Core Protocol（以下简称 PBCP）是 PhoneBridge Android Client 与 PhoneBridge Windows Client 之间唯一的通信协议。
本文件是规范文本（normative），`message-schema.json` 为对应的消息结构定义。

- 协议版本：`1`
- 字节序：所有整数均为**大端序（Big-Endian）**，除非特别说明（音频 PCM 采样为小端序）。
- 文本编码：JSON 负载统一 UTF-8，无 BOM。
- 传输端口：
  - **TCP 47811**：单条 TCP 连接复用全部数据通道（CONTROL / VIDEO / MICROPHONE / SPEAKER / HEARTBEAT）。
  - **UDP 47810**：局域网设备发现（广播 / 单播应答）。
- 角色：
  - **监听方（listener）**：在 TCP 47811 上 `listen/accept` 的一端（默认是 Windows 客户端）。
  - **拨号方（dialer）**：主动 `connect` 的一端（默认是 Android 客户端）。
  - 协议本身对两端对称：握手总是「拨号方发 HELLO，监听方回 HELLO_ACK」，之后的会话完全对称。
  - 可选模式：Android 可在设置中切换为「电脑连接手机（监听模式）」，此时 Android 作为 listener、Windows 作为 dialer（用于 Windows「手动 IP 配对」或 `adb forward`）。

---

## 1. 帧格式（Frame）

所有经 TCP 传输的数据都被封装为帧。帧头固定 **24 字节**，随后是 `length` 字节的负载。

```
 偏移  长度  字段        说明
 0     4     magic       固定 ASCII "PBRG" = 0x50 0x42 0x52 0x47
 4     1     version     协议版本，固定 1
 5     1     type        消息类型（见 §2）
 6     1     channel     通道号（见 §3）
 7     1     flags       标志位（见下）
 8     4     seq         uint32 序号，同一连接内同一通道独立递增，从 0 开始
 12    4     length      uint32 负载字节数，0 <= length <= 8388608 (8 MiB)
 16    8     timestamp   int64 微秒（Unix epoch），无意义时为 0
 24    N     payload     负载
```

**flags 位定义**

| 位 | 名称 | 说明 |
|----|------|------|
| 0x01 | KEYFRAME | 视频关键帧（MJPEG 每帧都是关键帧，因此 VIDEO 帧恒为 1） |
| 0x02 | JSON | 负载为 UTF-8 JSON 文本（HELLO/HELLO_ACK/STREAM_STATE/STATS/CONTROL/ERROR/BYE 必须置位） |
| 0x04–0x80 | 保留 | 必须置 0，接收方忽略未知位 |

**解析规则**

- `magic != "PBRG"` → 协议错误，立即断开连接。
- `version != 1` → 发送 `ERROR{code:"version_unsupported"}` 后断开。
- `length > 8388608` → 协议错误，立即断开。
- 未知 `type` 或未知 JSON 字段 → **忽略该帧并继续**（前向兼容），但必须按 `length` 正确跳过负载。
- 单条连接上帧不允许交错；接收方必须按帧顺序读取。

---

## 2. 消息类型（type）

| type | 名称 | 通道 | 负载 | 方向 | 说明 |
|------|------|------|------|------|------|
| 0x01 | HELLO | CONTROL | JSON | 拨号方 → 监听方 | 握手请求 |
| 0x02 | HELLO_ACK | CONTROL | JSON | 监听方 → 拨号方 | 握手应答 |
| 0x10 | STREAM_START | CONTROL | JSON | — | v1 保留，不发送（由 STREAM_STATE 承担） |
| 0x11 | STREAM_STOP | CONTROL | JSON | — | v1 保留，不发送 |
| 0x12 | STREAM_STATE | CONTROL | JSON | 双向 | 通道启停状态与配置（唯一权威状态） |
| 0x20 | VIDEO_FRAME | VIDEO | 二进制 | 手机 → 电脑 | 一帧 JPEG 图像 |
| 0x21 | AUDIO_FRAME | MICROPHONE / SPEAKER | 二进制 | 麦克风：手机 → 电脑；扬声器：电脑 → 手机 | PCM16LE 音频块 |
| 0x30 | STATS | CONTROL | JSON | 双向 | 每秒一次的性能统计 |
| 0x40 | CONTROL | CONTROL | JSON | 双向 | 控制命令（切换摄像头、改分辨率等） |
| 0x50 | HEARTBEAT | HEARTBEAT | 二进制 8 字节 | 双向 | 心跳（发送方 Unix 毫秒时间戳，int64 BE） |
| 0x51 | HEARTBEAT_ACK | HEARTBEAT | 二进制 8 字节 | 双向 | 原样回显心跳负载 |
| 0x60 | ERROR | CONTROL | JSON | 双向 | 错误通知 |
| 0x61 | TOUCHPAD | CONTROL | 二进制（触点帧） | 手机 → 电脑 | 手机触控板触点流（见 §6.3） |
| 0x62 | KEYBOARD | CONTROL | 二进制（键盘帧） | 手机 → 电脑 | 电脑键盘文本/按键事件（见 §6.4） |
| 0x7F | BYE | CONTROL | JSON | 双向 | 优雅关闭连接 |

所有 CONTROL 类消息的 `channel` 字段填 `0`，`timestamp` 填 `0`（HEARTBEAT 的 `timestamp` 也填 0，时间戳在负载里）。
`VIDEO_FRAME` 的 `timestamp` 填该帧采集时刻（Unix 微秒）。`AUDIO_FRAME` 的 `timestamp` 填该块**首采样**的采集时刻（Unix 微秒）。

---

## 3. 通道（channel）

| 值 | 名称 | 方向 | 负载 |
|----|------|------|------|
| 0 | CONTROL | 双向 | JSON 控制消息 |
| 1 | VIDEO | 手机 → 电脑 | JPEG 帧 |
| 2 | MICROPHONE | 手机 → 电脑 | PCM16LE，手机麦克风采集 |
| 3 | SPEAKER | 电脑 → 手机 | PCM16LE，电脑系统声音回传（WASAPI Loopback 捕获） |
| 4 | HEARTBEAT | 双向 | 8 字节心跳 |

每个通道的 `seq` 独立计数，从 0 开始，每发一帧 +1（uint32 回绕）。

---

## 4. 握手与会话生命周期

### 4.1 建立连接

1. 拨号方与监听方建立 TCP 连接（端口 47811）。
   - Wi-Fi：Android 连接 Windows 局域网 IP:47811。
   - USB（`adb reverse`）：Windows 执行 `adb -s <serial> reverse tcp:47811 tcp:47811`，Android 连接 `127.0.0.1:47811`。
   - USB（`adb forward`，Android 监听模式）：Android 监听 0.0.0.0:47811，Windows 执行 `adb -s <serial> forward tcp:47811 tcp:47811` 后连接 `127.0.0.1:47811`。
2. 拨号方发送 `HELLO`（type=0x01，flags=JSON）。
3. 监听方校验：
   - `protocol != 1` → 回 `HELLO_ACK{ok:false, code:"version_unsupported"}` 并断开。
   - 当前已有活动会话 → 回 `HELLO_ACK{ok:false, code:"busy"}` 并断开（v1 单设备）。
   - 监听方配置了连接 PIN（非空）且 `hello.pin != 配置的 PIN` → 回 `HELLO_ACK{ok:false, code:"pin_required"（pin 为空）或 "pin_invalid"（pin 不匹配）}`。该连接允许重试，最多 5 次，超过后监听方断开。
   - 校验通过 → 回 `HELLO_ACK{ok:true, ...}`，生成 `sessionId`，会话进入 **ACTIVE**。
4. 进入 ACTIVE 后：
   - 双方立即各发送一次 `STREAM_STATE`（每个通道一条，state 默认 `"off"`，或拨号方把本地已开启的通道直接置为 `"on"`）。
   - 双方每 **2 秒** 发送一次 `HEARTBEAT`；收到 `HEARTBEAT` 必须回 `HEARTBEAT_ACK`（原样 8 字节）。
   - 双方各自维护 `lastReceiveTime`；**10 秒**内未收到对方任何帧 → 判定断线，关闭连接。
   - 拨号方负责自动重连：断线后 1s、2s、3s、5s（此后固定 5s）重试，直到用户主动断开或关闭自动重连。
   - 监听方断线后回到 LISTENING 状态等待新连接。
5. 优雅关闭：任一方可发送 `BYE{reason}` 后关闭 socket；收到 `BYE` 立即清理会话并关闭。

### 4.2 HELLO 负载

```json
{
  "protocol": 1,
  "role": "android",
  "deviceId": "android-3f2a9c1b7d4e5f60",
  "name": "Redmi Note 9",
  "model": "Redmi Note 9",
  "osVersion": "6.0.1",
  "sdk": 23,
  "appVersion": "1.2.4",
  "pin": "1234",
  "capabilities": { "video": ["mjpeg"], "mic": true, "speaker": true },
  "config": {
    "video":   { "width": 1280, "height": 720, "fps": 30, "format": "mjpeg" },
    "mic":     { "sampleRate": 44100, "channels": 1, "format": "pcm_s16le" },
    "speaker": { "sampleRate": 48000, "channels": 2, "format": "pcm_s16le" }
  }
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| protocol | int | 是 | 固定 1 |
| role | string | 是 | `"android"` 或 `"windows"` |
| deviceId | string | 是 | 持久化唯一 ID：`android-<16位hex>` / `windows-<16位hex>` |
| name | string | 是 | 用户可见设备名 |
| model | string | 否 | 设备型号 |
| osVersion | string | 否 | 系统版本字符串 |
| sdk | int | 否 | Android API Level（仅 android） |
| appVersion | string | 是 | 客户端版本，如 `1.1.0` |
| pin | string | 否 | 拨号方填写的 PIN，未填为空串 |
| capabilities | object | 是 | `video`: 支持的视频编码数组（v1 仅 `"mjpeg"`）；`mic`/`speaker`: bool |
| config | object | 是 | 本端**期望**的初始流配置（见 §5） |

### 4.3 HELLO_ACK 负载

成功：

```json
{
  "protocol": 1,
  "ok": true,
  "serverId": "windows-a1b2c3d4e5f60718",
  "name": "DESKTOP-ABC",
  "sessionId": "6f1c2a3e-5b7d-4a90-9e21-0c3d4e5f6071",
  "pinRequired": true,
  "serverTimeMs": 1798265236000,
  "config": {
    "video":   { "width": 1280, "height": 720, "fps": 30, "format": "mjpeg" },
    "mic":     { "sampleRate": 44100, "channels": 1, "format": "pcm_s16le" },
    "speaker": { "sampleRate": 48000, "channels": 2, "format": "pcm_s16le" }
  }
}
```

失败：`{"protocol":1,"ok":false,"code":"pin_invalid","message":"PIN 不正确"}`

| code | 含义 | 拨号方动作 |
|------|------|-----------|
| pin_required | 需要 PIN 但 hello.pin 为空 | 提示用户输入 PIN，可在同一连接重发 HELLO |
| pin_invalid | PIN 错误 | 提示重新输入，可重试（最多 5 次） |
| version_unsupported | 协议版本不支持 | 不再重试，提示升级 |
| busy | 监听方已有活动会话 | 断开，稍后重连 |
| rejected | 监听方拒绝 | 断开，提示用户 |

握手阶段（收到 HELLO_ACK 之前）双方都不得发送 HEARTBEAT / STATS / 媒体帧。

### 4.4 会话保活与统计

- `HEARTBEAT` 负载：8 字节大端 int64 = 发送方 Unix 毫秒时间戳。接收方以 `HEARTBEAT_ACK` 原样回显。收到 ACK 的一方计算 `rttMs = now - echoedTimestamp`。
- `STATS`（type=0x30，每秒 1 次）：

```json
{
  "fps": 29.4,
  "videoKbps": 2310.5,
  "audioKbps": 705.6,
  "droppedVideo": 0,
  "droppedAudio": 2,
  "rttMs": 8.2,
  "mediaQueueMs": 0
}
```

| 字段 | 说明 |
|------|------|
| fps | 本端最近 1 秒实际发送的视频帧率（不发视频时为 0） |
| videoKbps | 本端最近 1 秒发送的视频码率（kilobit/s，1 kbit = 1000 bit） |
| audioKbps | 本端最近 1 秒发送的音频码率（只统计本端发出的 AUDIO_FRAME） |
| droppedVideo / droppedAudio | 本端因队列拥塞丢弃的帧/块累计数 |
| rttMs | 本端测得的心跳往返延迟，未知为 0 |
| mediaQueueMs | 本端待发送媒体队列的积压时长估计（毫秒），未知为 0 |

---

## 5. 流状态与配置（STREAM_STATE）

**STREAM_STATE 是 v1 唯一的通道启停控制消息**，任一端都可以发送，语义为「我希望该通道处于 state 状态，配置为 config」。

**统一处理规则（两端必须一致实现，避免回环风暴）：**

1. 会话进入 ACTIVE 后，拨号方与监听方各自立即发送三条 STREAM_STATE（video / microphone / speaker，`state:"off"`，或本地已开启的通道直接为 `"on"` + 实际 config）。
2. 收到 STREAM_STATE 时，把请求与**本地当前实际状态**比较：
   - 若 channel、state、config 全部一致 → 不回复（幂等）。
   - 否则应用请求（设备可能无法满足，则取最接近的实际配置）→ 把**实际生效的** state + config 通过 STREAM_STATE 回发一次。
3. 本地 UI 切换、本地出错导致实际状态变化 → 主动发送 STREAM_STATE（实际值）。
4. `state:"off"` 不需要 config；`state:"on"` 必须携带 config。

负载：

```json
{ "channel": "video", "state": "on", "config": { ... } }
```

| 字段 | 说明 |
|------|------|
| channel | `"video"` / `"microphone"` / `"speaker"` |
| state | `"on"` 或 `"off"`；`"off"` 时 config 可省略 |
| config | 见下表，`"on"` 时必填 |

### 5.1 video（手机 → 电脑）

```json
{ "width":1280, "height":720, "fps":30, "format":"mjpeg", "rotation":0, "mirror":false }
```

- `width`/`height`：JPEG 图像原始尺寸（手机传感器方向）。常用 640×480、1280×720。
- `fps`：相机预览回调目标帧率（15 / 24 / 30）。
- `format`：v1 固定 `"mjpeg"`。
- `rotation`：电脑显示前需要**顺时针**旋转的角度（0/90/180/270），由手机根据传感器方向给出。JPEG 像素本身不做旋转（手机省 CPU）。
- `mirror`：是否水平镜像（前置摄像头通常为 true），电脑显示时应用。
- 手机启动摄像头后回发 STREAM_STATE 告知**实际**宽高/帧率/rotation/mirror（设备可能不支持请求值，选最接近的）。
- 电脑可通过 `CONTROL{command:"set_video_config", width, height, fps}` 请求变更；手机会重启摄像头并回发新的 STREAM_STATE。若视频为 off，手机仅记录期望值，下次开启时生效。

### 5.2 microphone（手机 → 电脑）

```json
{ "sampleRate":44100, "channels":1, "format":"pcm_s16le" }
```

- 手机 `AudioRecord` 采集；`sampleRate` ∈ {16000, 44100, 48000}，`channels` 固定 1。
- 每块 `AUDIO_FRAME` 固定 **20ms**：`sampleRate/50` 个采样（16kHz→320 采样 640B；44.1kHz→882 采样 1764B；48kHz→960 采样 1920B）。
- 电脑通过 `CONTROL{command:"set_mic_config", sampleRate}` 请求变更。

### 5.3 speaker（电脑 → 手机）

```json
{ "sampleRate":48000, "channels":2, "format":"pcm_s16le" }
```

- 电脑用 WASAPI Loopback 捕获系统默认输出，转换为 `sampleRate/channels` 的 PCM16LE 后每 20ms 发送一块 `AUDIO_FRAME`（通道 SPEAKER）。
- 默认 `48000/2`。手机若无法以该配置初始化 `AudioTrack`，会以 `CONTROL{command:"set_speaker_config", sampleRate, channels}` 请求（如 44100/2），并回发 STREAM_STATE 确认。
- 手机音量由 `CONTROL{command:"set_speaker_volume", volume:0.0~1.0}` 或手机本地 SeekBar 调节（本地调节不回传）。

### 5.4 通道状态机（每端独立维护）

```
OFF --(本地或对端 STREAM_STATE on)--> STARTING --> ON
ON  --(本地或对端 STREAM_STATE off)--> OFF
ON/STARTING --(通道出错，如相机被占用)--> OFF，并发送 ERROR 与 STREAM_STATE{state:"off", reason}
```

- 视频/麦克风由手机采集发送；扬声器由电脑采集发送。电脑不会因为收到 STREAM_STATE{speaker,on} 而产生矛盾：它启动 WASAPI 捕获并开始发 AUDIO_FRAME；手机收到后初始化 AudioTrack 播放。
- 任一端断开连接时，所有通道立即回到 OFF，停止采集/播放/发送（释放相机与麦克风）。

---

## 6. 控制命令（CONTROL, type=0x40）

```json
{ "command": "set_video_config", "width": 640, "height": 480, "fps": 30 }
```

| command | 发送方 | 参数 | 处理方行为 |
|---------|--------|------|-----------|
| set_video_config | 电脑 | width:int, height:int, fps:int | 手机记录期望配置；若视频 on 则重启相机并回发 STREAM_STATE |
| switch_camera | 电脑/手机 | 无 | 手机切换前后摄像头；若视频 on 则重启相机并回发 STREAM_STATE |
| set_camera | 电脑 | facing: "front"/"back" | 同 switch_camera，但指定朝向 |
| set_torch | 电脑/手机 | on: bool | 手机开关闪光灯（不支持则回 ERROR{code:"unsupported"}） |
| set_mic_config | 电脑 | sampleRate: int | 手机若麦克风 on 则重启采集并回发 STREAM_STATE |
| set_speaker_config | 手机 | sampleRate:int, channels:int | 电脑调整回传音频格式并回发 STREAM_STATE |
| set_speaker_volume | 电脑 | volume: 0.0~1.0 | 手机设置 AudioTrack 音量 |
| request_keyframe | 电脑 | 无 | 手机立即发送下一帧（MJPEG 下无特殊处理） |

收到未知 command：忽略并记日志。收到参数不合法的 command：回 `ERROR{code:"bad_command"}`。


### 6.3 触控板（TOUCHPAD, type=0x61，channel=0，timestamp=0）

负载为版本 1 小端二进制触点帧（总长 `3 + 8 * count`）：

| 偏移 | 长度 | 字段 | 说明 |
|---|---|---|---|
| 0 | 1 | version | 固定 `1` |
| 1 | 1 | kind | 固定 `1`（触点帧） |
| 2 | 1 | count | 当前触点数 `0..5`（抬起全部手指时发送 `count=0` 的空帧） |
| 3.. | 8×count | contacts | 每项：`int32 LE id` + `uint16 LE x` + `uint16 LE y`，其中 `x, y` 为 `0..65535` 对应归一化坐标 `0..1` |

电脑端 `TouchpadEngine` 按以下优先级自动识别并降级（无需用户手动选模式）：

1. **Windows 10（Build ≥ 19041）/ Windows 11 虚拟精确触控板驱动模式**：优先连接本安装包自带的 UMDF2 + 系统 VHF 驱动 `PhoneBridgeTP.dll`（`IOCTL_PBTP_ATTACH` 挂载归属当前句柄的虚拟触控板），将原始归一化坐标封装为 35 字节 PTP Input Report（Report ID 1）经 `IOCTL_PBTP_SUBMIT` 提交，原生支持五指触控、双指滚动/捏合缩放、轻点点击与系统手势。
2. **Windows 11 原生注入模式**（无驱动且 `Build ≥ 22000`）：调用 `CreateSyntheticPointerDevice2(PT_TOUCHPAD)` + `InjectSyntheticPointerInput`（Windows 10 不支持该 API，自动跳过）。
3. **鼠标模拟回退**（Windows 10 无驱动或上述失败）：`SendInput` 鼠标相对移动、滚轮与左/右键点击。
4. **Linux**：优先 `/dev/uinput` 虚拟鼠标（Wayland/X11 通用），无权限时降级 X11 XTest。
5. **macOS**：本期明确不支持，直接忽略触控帧，不报错不闪退。

### 6.4 电脑键盘（KEYBOARD, type=0x62，channel=0，timestamp=0）

负载为版本 1 小端键盘帧（固定 8 字节头 + 可选 UTF-8 文本）：

| 偏移 | 长度 | 字段 | 说明 |
|---|---|---|---|
| 0 | 1 | version | 固定 `1` |
| 1 | 1 | kind | `1`=Text（UTF-8 提交文本）、`2`=KeyDown、`3`=KeyUp、`4`=KeyTap（按下并立即抬起） |
| 2 | 1 | mods | 修饰键位掩码：bit0 Ctrl(1)、bit1 Shift(2)、bit2 Alt(4)、bit3 Win(8)（KeyTap 时先按下 mods → 主键 → 逆序释放） |
| 3 | 1 | reserved | 固定 `0` |
| 4 | 4 | vkCode | `int32 LE` Windows 虚拟键码 VK（如 `VK_BACK=0x08`、`VK_RETURN=0x0D`、`0x43`='C'；Text 帧填 `0`） |
| 8 | N | textUtf8 | 仅 `kind=1`：UTF-8 编码文本，单帧 ≤ 2048 字节，长文本由发送端按 Unicode 码点安全分片（不拆代理对） |

- 中文/emoji 文本通过 Windows `SendInput` 的 `KEYEVENTF_UNICODE` 逐 UTF-16 code unit 注入，无需切换电脑输入法；换行符 `\r`/`\n` 自动转为 `VK_RETURN`。
- 手机键盘页直接调用系统默认输入法，只发送 IME `commitText` 确认的文本，候选组合过程不上屏电脑。
- Linux 键盘同样走 `uinput` → `X11 XTest` 降级；macOS 不支持。
- 配置命令：`{"command":"touchpad_config","enabled":true,"cursorSensitivity":1.5,"scrollSensitivity":1.0,"pinchSensitivity":1.0}` 与 `{"command":"keyboard_config","enabled":true}`。

---

## 7. 错误与关闭

`ERROR`（type=0x60）：

```json
{ "code": "camera_in_use", "message": "摄像头被其他应用占用" }
```

常见 code：`camera_failed`、`camera_permission_denied`、`camera_in_use`、`mic_failed`、`mic_permission_denied`、`speaker_failed`、`unsupported`、`bad_command`、`version_unsupported`、`protocol_error`。

`BYE`（type=0x7F）：`{"reason":"user_disconnect"}`。收到后停止所有通道并关闭连接，不再发送任何帧。

---

## 8. 设备发现（UDP 47810）

负载为 UTF-8 JSON 文本（单个 UDP 包一条 JSON）。

**探测（probe）** — 手机/电脑向局域网广播（255.255.255.255 及各网卡子网广播地址），每 1.5 秒一次，直到发现目标：

```json
{ "pb": "discover", "protocol": 1, "kind": "probe", "role": "android", "deviceId": "android-3f2a9c1b7d4e5f60" }
```

**宣告/应答（announce）** — 处于监听状态的一端收到 probe 后**单播**回复给来源地址；同时每 2 秒向 255.255.255.255:47810 广播一次：

```json
{
  "pb": "discover", "protocol": 1, "kind": "announce",
  "listenerRole": "windows",
  "serverId": "windows-a1b2c3d4e5f60718",
  "name": "DESKTOP-ABC",
  "ip": "192.168.1.20",
  "tcpPort": 47811,
  "pinRequired": true,
  "appVersion": "1.2.4"
}
```

- `ip` 为监听方认为的本机局域网地址（取默认路由出口地址）。
- 发现端按 `serverId` 去重，6 秒未收到新 announce 视为下线。
- 接收广播时 Android 端应持有 `WifiManager.MulticastLock`（`createMulticastLock("phonebridge")`），并允许 UDP 广播。
- 发现仅用于局域网；不向公网发送。

---

## 9. 二维码配对

电脑端（监听模式）生成二维码，内容为 URI 字符串：

```
phonebridge://pair?ip=192.168.1.20&port=47811&pin=1234&id=windows-a1b2c3d4e5f60718&name=DESKTOP-ABC
```

- `pin` 为空时省略。
- `name` 需 URL 编码（UTF-8）。
- Android 扫码后解析出 ip/port/pin/name，填入连接表单并自动发起连接。

---

## 10. 音频/视频负载补充规定

1. `VIDEO_FRAME` 负载即完整 JPEG 文件字节（以 `FF D8` 开头，`FF D9` 结尾），不做二次封装。
2. `AUDIO_FRAME` 负载即裸 PCM16LE 交错采样，无额外头；采样率/声道数取自对应通道最新的 STREAM_STATE config。
3. 发送端背压策略：
   - 视频：待发送队列上限 2 帧，超出则丢弃最旧的一帧并累加 `droppedVideo`（保持低延迟）。
   - 音频：待发送队列上限 6 块（120ms），超出则丢弃最旧块并累加 `droppedAudio`。
4. 接收端播放策略：扬声器/虚拟麦克风使用带缓冲队列；设备不可用时继续接收但丢弃，并在 UI 明确展示「未输出」。

---

## 11. 版本兼容原则

- 主版本（frame.version）不匹配 → 直接拒绝（`version_unsupported`）。
- 同一主版本内的新增字段、新增 type、新增 command → 接收方必须忽略而非报错。
- 任何破坏性变更必须提升 `version` 并更新本文件。

---

## 12. 示例：一次完整会话（Wi-Fi）

```
Android                                  Windows
   |  UDP broadcast probe (47810)  ...      |  (监听 UDP 47810)
   |  <-- announce {ip,port,pinRequired} -- |
   |  TCP connect 192.168.1.20:47811        |
   |  --> HELLO {deviceId,name,pin,config}  |
   |  <-- HELLO_ACK {ok:true,sessionId}     |
   |  <-- STREAM_STATE video off ---------- |
   |  --> STREAM_STATE video off            |
   |  --> HEARTBEAT  (每 2s)                |
   |  <-- HEARTBEAT_ACK / HEARTBEAT         |
   |  <-- STREAM_STATE video on {1280x720}  |  （用户在电脑上打开摄像头模块）
   |  --> STREAM_STATE video on {actual}    |
   |  --> VIDEO_FRAME (JPEG) ×30/s          |  → 预览 + softcam 虚拟摄像头
   |  <-- STREAM_STATE microphone on        |
   |  --> AUDIO_FRAME(MICROPHONE) ×50/s     |  → CABLE Input (VB-CABLE) 虚拟麦克风
   |  <-- STREAM_STATE speaker on           |
   |  <-- AUDIO_FRAME(SPEAKER) ×50/s        |  （WASAPI Loopback 捕获系统声音）
   |  --> STATS / <-- STATS                 |
```

---

## 13. 多链路 / 调度 / 反控 / 任务管理器同源扩展（2026-12-26 ~ 12-27，向后兼容）

本节记录 v1 的新增可选字段与 CONTROL 命令。旧端可忽略未知字段；未知 command 按 §6 忽略。

### 13.1 多链路握手
- `HELLO` 新增可选 `link`: `"wifi" | "usb" | "bt"`（拨号方声明本次 TCP/RFCOMM 连接对应的链路）。
- `HELLO_ACK` 可用同名 `link` 回显。
- 服务端按链路管理多个会话：**同一链路的新会话替换旧会话；不同链路可同时并行**（Wi-Fi / USB / 蓝牙 RFCOMM）。
- 蓝牙 RFCOMM 使用 SDP UUID `a4f8e1b0-7c2d-4e35-9a10-6b5c0d8e2f41`，并同时广播标准 SPP UUID `00001101-0000-1000-8000-00805f9b34fb`；Windows/Linux 侧为 RFCOMM 服务端，Android 侧按需尝试加密/非加密（secure / insecure）自定义 UUID、SPP UUID 及 RFCOMM 通道 1~4。RFCOMM 上复用同一套帧格式与 HELLO/PIN 握手。
- 参考带宽（仅用于调度打分）：wifi 20 Mbps、usb 30 Mbps、bt 1.2 Mbps。

### 13.1.1 蓝牙 4.2–5.4 协议兼容与能力协商（v1.2.11，向后兼容）
- **兼容基线**：Bluetooth **4.2**（BR/EDR + SPP RFCOMM）。BLE-only 设备不支持（SPP 依赖 BR/EDR）；目标设备为 5.0~5.4 时自动向下兼容 4.2 基线。
- `HELLO` / `HELLO_ACK` 新增可选 `bluetooth` 对象，旧端忽略未知字段；仅 `link == "bt"` 时填充：
  ```json
  "bluetooth": {
    "minSpec": "4.2",
    "spec": "4.2",
    "transport": "br-edr",
    "profile": "spp",
    "uuid": "a4f8e1b0-7c2d-4e35-9a10-6b5c0d8e2f41",
    "maxFrameBytes": 1013,
    "encrypted": true
  }
  ```
  - `spec`：本机控制器规范版本。Windows 读取 `BluetoothAdapter.BluetoothMajorVersion/MinorVersion`（常见 5.4）；Android API < 31 无法读取控制器规范，保守声明 `4.2`。
  - `maxFrameBytes`：单帧建议上限，固定按 4.2 老栈保守值 `1013` 字节；帧格式仍为流式 8 字节头 + payload，由 RFCOMM 链路层分片重组，无需改帧编码。
- **保护级别回退**：服务端优先 `BluetoothEncryptionWithAuthentication`，失败后重建 `StreamSocketListener` 并回退 `BluetoothEncryptionAllowNullAuthentication`（兼容无输入/显示能力的 Windows 适配器与 Android 6.0 Just Works 配对）。
- 音频在蓝牙链路上协商启用 Concentus Opus（48kHz/1ch），与蓝牙规范版本无关；BT 4.2 老链路因带宽有限默认禁止承载 H.264 视频。

### 13.2 新增 CONTROL 命令

| command | 发送方 | 参数 | 行为 |
|---|---|---|---|
| set_pc_volume | 手机 → 电脑 | volume: 0.0~1.0 | 设置电脑系统主音量（手机音量→电脑） |
| media_key | 手机 → 电脑 | key: play_pause / next / prev / stop / mute | 电脑发送媒体键 |
| media_seek | 手机 → 电脑 | positionMs: int | 电脑媒体会话定位 |
| pc_action | 手机 → 电脑 | action, target? | 电脑快捷/电源操作：lock / show_desktop / task_manager / sleep / shutdown / restart / screenshot / explorer / settings / alt_tab / run / launch；launch 的 target: browser / vscode / blender / terminal / explorer / settings |
| volume_key | 手机 → 电脑 | key: up / down / mute / set:<0..1> | 调整电脑系统音量（±5% 步进），随后由 set_speaker_volume 同步回手机 |
| media_state | 电脑 → 手机 | 见 13.3 | 约 400–800 ms 推送一次，用于手机媒体/音量 UI |
| pc_stats | 电脑 → 手机 | 见 13.3 | 约 1 s 推送一次（优先 PDH 任务管理器同源计数器） |
| link_plan | 手机 → 电脑 | 见 13.4 | 双端 ChannelScheduler 应用分流计划 |
| link_status | 电脑 → 手机 | 见 13.4 | 约 1 s 推送各链路/通道实时统计 |
| pc_screenshot | 手机 → 电脑 | 无 | 请求电脑全屏截图（主屏），电脑以 screenshot_data 回传 |
| screenshot_data | 电脑 → 手机 | id, mime, width, height, data(base64 JPEG) 或 error | 电脑截屏结果；手机解码后保存到相册 Pictures/PhoneBridge |
| clipboard | 双向 | text | 剪贴板文本同步：手机复制 → 电脑剪贴板；电脑复制 → 手机剪贴板（两端均做回环抑制） |

### 13.3 media_state / pc_stats 字段
`media_state`：`volume`(0..1) `level`(0..1) `playing`(bool) `title` `artist` `positionMs` `durationMs` `hasSession` `coverHash` `cover`（可选）。
`cover` 为当前曲目专辑封面的 JPEG base64（Windows 端从系统媒体会话 Thumbnail 读取并压到最长边 320px）。为控制体积，PC 仅在封面哈希变化或每 5 秒补发一次时携带 `cover`；手机端收到 `coverHash` 变化才重新解码，未携带 `cover` 时沿用上一张。`coverHash=none` 表示无封面，随后的 `cover=""` 会清空旧封面。

`pc_stats`：`cpuPercent` `memUsedMb` `memTotalMb` `uptimeSec` `netDownKbps` `netUpKbps` `diskFreeGb` `diskTotalGb` `cpuFreqMhz` `cpuLogical` `pcName` `osCaption`，
新增：`gpuPercent` `diskActivePercent` `diskReadKbps` `diskWriteKbps` `activeNicName` `memCommitMb` `memCommitLimitMb` `statsSource`。

### 13.4 link_plan / link_status
`link_plan`（手机→电脑，手机本机也应用同一份）：
```json
{
  "command": "link_plan",
  "audio_priority": true,
  "routes": {
    "video":      { "links": ["wifi", "usb"], "quota": 85 },
    "microphone": { "links": ["wifi", "usb"], "quota": 15 },
    "speaker":    { "links": ["wifi", "usb"], "quota": 15 }
  },
  "link_mbps": { "wifi": 20, "usb": 30, "bt": 1.2 }
}
```
- `routes.*.links`：允许该通道使用的链路集合（可多选，空集按全部处理）；`quota`：0..100，相机可调高。
- `audio_priority=true` 时，音频队列积压（pendingAudio ≥ 4）则跳过/丢弃视频帧，优先保障麦克风与扬声器。
- 默认策略：视频/麦克风/扬声器走 Wi-Fi+USB；蓝牙(1.2Mbps)默认不承载视频；需要时可在手机上手动改。
- 调度器打分使用 `link_mbps` + 当前 pending 数 + quota，并对低速链路加基罚（视频 `+600/mbps`、音频 `+30/mbps`），避免空闲时把视频随机分到蓝牙。

`link_status`（电脑→手机）：
```json
{ "command": "link_status", "audio_priority": true,
  "links": [ { "Link": "usb", "DisplayName": "有线 USB", "RemoteEndPoint": "127.0.0.1:…", "Active": true, "TxKbps": 0, "MaxMbps": 30, "TotalBytes": 0, "PendingControl": 0, "PendingAudio": 0, "PendingVideo": 0, "DroppedVideo": 0, "DroppedAudio": 0, "RttMs": 0 } ],
  "channels": [ { "Channel": "video", "AllowedLinks": ["wifi","usb"], "Quota": 85, "SentFrames": 0, "SentBytes": 0, "Dropped": 0, "UsedLinks": [] } ] }
```
（字段名为 C# 对象序列化后的 PascalCase，手机端解析时忽略大小写。）
