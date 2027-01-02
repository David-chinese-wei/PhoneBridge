# ⚠️ 已作废：PhoneBridge 交接说明（1.2.36 → 1.2.37，Moonlight + Sunshine 全量替换）

> **2027-01-02 18:35 用户决定：彻底去除「手机操控电脑桌面」功能，本方案（融合 Moonlight + Sunshine）已全部移除，本文档仅作历史记录，切勿再按 §3 / §7 执行 Sunshine 启动、PIN 配对、串流验收等任何步骤。**
>
> 已落地移除（活跃仓库 `E:\新项目文件夹\手机外设互联app-github`）：
> - Android：删 `android/moonlight/` 整模块、`page_screen.xml`、右侧「投屏」导航（现 9 项）、`MainActivity` 入口与状态、`BridgeEngine`/`BridgeConnection`/`Messages`/`Protocol`/`Prefs` 中全部 `screen_*` 旧投屏与反控协议代码；还原 `settings.gradle`/`app/build.gradle`/`AndroidManifest.xml` 的 Moonlight 依赖与 desugaring。
> - Windows：删 `SunshineService.cs`、设置页 Sunshine 配对卡片与定时器、`BridgeEngine.Sunshine`、`Session.SendScreenFrame`/`_screenQueue`/`ScreenStreamRequested`、Core 协议 `ScreenFrame`/`Screen` 与 screen 注释、`build-windows.ps1` 内置 sunshine 逻辑；删 `dist/PhoneBridge-win-x64/sunshine`。
> - 验证：Android `assembleRelease` + 97 单测全过，APK 938 KB 已装 Redmi Pro 真机（导航 9 项、无投屏入口，Wi-Fi 实连 RTT 38.0 ms / CPU 78% 任务管理器同源正常）；Windows 编译 + 147 单测全过，桌面端启动正常监听 47811，便携版 zip 122.5 MB 与 Inno Setup 安装包 83.9 MB 均已重建完成。
> - 保留：1.2.36 米家智能家居、多链路并行/分流/音量同步/PDH/键盘映射、虚拟摄像头、触控板/键盘等全部外设功能。

---

> 交接时间：2027-01-02
> 活跃仓库：`E:\新项目文件夹\手机外设互联app-github`（`E:\pb-build`、`E:\phonebridge-build-link` 都是指向它的 junction）
> 旧目录 `E:\新项目文件夹\手机外设互联app` 停留在 1.0.0，**不要在这里构建**。

---

## 1. 本次任务背景（用户诉求）

用户对旧自研投屏不满意（"太难用"），明确要求：

- 走 7890 代理去 GitHub 找**成熟的电脑控制开源项目**，**全量替换**旧投屏；
- 必须支持：反控（点击 / 拖动 / 长按右键 / 双指滚动）、**双指缩放只缩放本地视图且绝不能被识别成点击**、**全屏按钮**、**虚拟鼠标**、**扩展屏 / 第三块显示器（标注测试功能）**；
- 投屏页、分流页 UI 不能再"硬撑满"，要符合手机端信息层级；
- 电脑端 UI 与反控手感要改进；
- 硬约束：Android 纯 framework Java（**禁 AndroidX / Kotlin / CameraX**）、minSdk 23 真兼容 Android 6.0、数据必须真实、中文注释、快速交付、少问多做。

**用户已选定方案：Moonlight + Sunshine 全量替换**，并接受合入 GPL-3.0 客户端（合入后客户端需按 GPL 开源）。

---

## 2. 已完成（本次会话落地，均在未提交工作区）

### 2.1 调研与产物下载（走代理 / 国内镜像）

下载目录 `E:\phonebridge-tools\moonlight-sunshine\`：

| 文件 | 说明 |
| --- | --- |
| `Sunshine-lite.zip` | 36.3 MB，Sunshine v2026.914.233613（`SunshineStream/Sunshine`，C++，GPL-3.0） |
| `moonlight.apk` | 10.6 MB，Moonlight Android v12.2（从清华 F-Droid 镜像 `com.limelight_315.apk` 取得） |
| `moonlight-src.zip` + `src\moonlight-android-12.2\` | Moonlight v12.2 源码 |
| `sunshine\Sunshine\` | 已解压的载体（含 `sunshine.exe`、`assets`、`scripts`、`tools`） |
| `gdl.ps1` / `pdl.ps1` / `sdl.ps1` | 分块并行 + 断点续传下载脚本（GitHub 直连 TLS 失败时用 `https://ghproxy.net/<原始URL>`） |

> 网络经验：直连 GitHub 与 7890 代理都极慢/易断，最终用 `ghproxy.net` 前缀 + 4 路 4MB 分块并行才拿到完整包；Moonlight APK 走清华 F-Droid 镜像秒下。

### 2.2 Android：新增 `:moonlight` 库模块（改动核心）

- `android/settings.gradle`：`include ':moonlight'`，仓库加 `jitpack.io`。
- `android/moonlight/build.gradle`：`com.android.library`，namespace `com.limelight`，**compileSdk 35 / minSdk 23 / targetSdk 35**，Java 17 + `coreLibraryDesugaring`。
  - 依赖：`bouncycastle 1.85.2/1.85`、`jcodec 0.2.5`、`okhttp 4.12.0`（**不是上游的 5.5.0**）、`jmdns 3.6.3`、`ShieldControllerExtensions 1.0.1`、`desugar_jdk_libs 2.1.5`。
  - 用 `defaultConfig.buildConfigField "String","APPLICATION_ID","\"com.dianxing.phonebridge\""`（库模块不自动生成该字段，`PosterContentProvider` 要用）。
- `android/moonlight/src/main/AndroidManifest.xml`：手写精简清单，只保留 Moonlight 的 Activity/Service/Provider，**PcView 去掉 LAUNCHER 入口**（避免桌面出现第二个图标），应用级属性交给主清单。
- `android/moonlight/src/main/java` + `res`：从 v12.2 源码整份拷贝（`com/limelight/**`，含 `binding/input/touch/{TouchContext,AbsoluteTouchContext,RelativeTouchContext}.java`、`virtual_controller` 等）。
- `android/moonlight/src/main/jniLibs/`：**从官方 APK 里提取**的预编译原生库
  - `arm64-v8a/libmoonlight-core.so`（4.88 MB）
  - `armeabi-v7a/libmoonlight-core.so`（3.21 MB）
  - 因此**不需要 NDK 30 编译 JNI**（本机只有 NDK 27.2，无法满足上游 ndkVersion 30）。
- `android/app/build.gradle`：`implementation project(':moonlight')`、`coreLibraryDesugaring`、`packaging.resources.excludes` 去掉 BouncyCastle 冲突的 `META-INF/versions/9/OSGI-INF/MANIFEST.MF` 等。
- `android/app/src/main/AndroidManifest.xml`：`application` 增加 `android:networkSecurityConfig="@xml/network_security_config"`（Moonlight 库内资源），以便访问 Sunshine 的自签名 https 管理页。

### 2.3 对 Moonlight 源码做的 5 处必要补丁（compileSdk 35 下编译通过）

1. `com/limelight/Game.java` `setMetaKeyCaptureState()`：`LayoutParams.setKeyboardCaptureEnabled` 与 `VERSION_CODES_FULL.BAKLAVA_1` 属 API 36.1，改为 **反射调用 + SDK_INT>=36 判断**，失败回退原三星 `SemWindowManager` 分支。
2. `com/limelight/Game.java` `setProducerThrottlingEnabled`：API 37 方法，改为 `SDK_INT>=37` 时反射调用。
3. `com/limelight/PosterContentProvider.java`：依赖 `BuildConfig.APPLICATION_ID`，由上面 `buildConfigField` 提供。
4. `com/limelight/nvstream/http/NvHTTP.java`：okhttp 5 的 `.fastFallback(false)` 在 4.12 无此方法 → 换成 `.retryOnConnectionFailure(false)`。
5. `com/limelight/binding/input/KeyboardTranslator.java`：`KEYCODE_F13..F24`（326~337）、`KEYCODE_PRINT`（323）为 API 36 新增 → 直接用数值常量。

> 踩坑：本机 AGP 8.7.3 的 aapt2 **无法解析 `android-36` 平台的 `android.jar`**（`Zip: didn't find signature at start of lfh, offset=15828428` / `failed to open APK: Invalid offset`）。`android-34/35` 正常。所以库模块一律 **compileSdk 35**，别再加回 36（`android.suppressUnsupportedCompileSdk` 已从 `gradle.properties` 移除）。

### 2.4 手机端：投屏页改为 Moonlight 入口

- `android/app/src/main/res/layout/page_screen.xml` **整页重写**：标题「电脑投屏 · Moonlight 串流」+ `测试功能` 徽标 + 连接状态 pill + 入口卡片（`▶ 打开 Moonlight 串流` / `串流设置`）+ 使用步骤卡片，**按内容自然高度、不硬撑满**。
- `MainActivity.java`：
  - 删除旧投屏字段与方法块，新增 `bindScreenPage()`（跳 `com.limelight.PcView` / `com.limelight.preferences.StreamSettings`）与 `refreshScreenStatus()`；
  - `onPcScreenFrame(...)` 改为**直接回收帧**（旧协议若还来帧不显示）；
  - 去掉 `scrFullscreen` / `updateScreenRail` / `maybeShowScreenTip` / 旧 `onBackPressed` 全屏分支。
- 删除 `android/.../ui/ScreenTouchView.java`（旧自研触摸/虚拟鼠标视图）。

### 2.5 电脑端：内置 Sunshine + 配对卡片

- 新增 `windows/PhoneBridge.Desktop/Services/SunshineService.cs`：
  - 定位 `程序目录\sunshine\sunshine.exe`（也支持 `sunshine\Sunshine\` 与环境变量 `PHONEBRIDGE_SUNSHINE_DIR`）；
  - 首次启动自动 `sunshine.exe --creds <user> <随机密码>` 生成 Web 管理凭据，存 `%APPDATA%\PhoneBridge\sunshine-auth.json`；补写 `config\sunshine.conf`（`port = 47989`、`origin_web_ui_allowed = lan`）；
  - `Start()` / `Stop()`（含按 exe 路径清理残留 sunshine 进程）/ `RefreshAsync()`（`GET https://127.0.0.1:47990/api/pin`，Basic Auth，忽略自签名证书）/ `SubmitPinAsync()`（`POST /api/pin {pairing_id, pin, name}`）；
  - `PendingPairings` 就是 Sunshine 返回的待配对设备列表，**状态全部来自真实进程与真实 HTTP**。
- `BridgeEngine.cs`：注入 `_sunshine` 并暴露 `Sunshine` 属性；**删除旧自研投屏全部代码**（`_screenStreamer`、`_screenTouchEnabled`、`_screenMode`、注入串行化、`OnSessionScreenStreamRequested`、`StopScreenStreaming`、`SendScreenState`、`HandleScreenTouch` 等）。
- 删除 `Services/ScreenStreamer.cs`、`Services/TouchInjector.cs`、`Services/ExtendDisplayWindow.cs`。
- `Pages/SettingsPage.xaml` / `.xaml.cs`：旧「投屏（测试）」卡片整块替换为「投屏 · Moonlight + Sunshine（测试）」：启动 / 停止 / 打开 Sunshine 管理页 / 待配对列表 / 配对码输入 + 提交配对；1.5 秒轮询真实状态。
- `scripts/build-windows.ps1`：发布目录自动解压内置 `sunshine\`（优先 `E:\phonebridge-tools\moonlight-sunshine\Sunshine-lite.zip`，否则 `third-party\sunshine\Sunshine-Windows-AMD64-lite.zip`）。

### 2.6 已产出并验证的产物

- **Android**：`assembleRelease` 成功，APK 15.8 MB（`android\app\build\outputs\apk\release\app-release.apk`）。已装到 **Redmi Pro（Android 6.0，`WGIBCICQV4AQUKUG`）**，实测：
  - 新「投屏」页布局正常（标题、测试徽标、状态 pill、入口卡片、使用步骤、底部提示均无截断/错位）；
  - 点「▶ 打开 Moonlight 串流」成功进入 `com.limelight.PcView`，页面显示「在你的本地网络中搜索串流主机PC…」，**无崩溃**（`logcat` AndroidRuntime 无 E）。
- **Windows**：`build-windows.ps1` 成功，便携版已含 `sunshine\`（`assets/scripts/tools/sunshine.exe/zlib1.dll`），`PhoneBridge-1.2.36-win-x64-portable.zip` 157.8 MB。新版 PhoneBridge 已启动，主窗口标题「PhoneBridge · 点星科技」。

---

## 3. 下一步必须做的（按顺序）

### P0 端到端联调（当前最大缺口）

1. 电脑端打开新「设置 → 投屏 · Moonlight + Sunshine」卡片，点「启动 Sunshine」，确认：
   - `sunshine\config\credentials` 与 `%APPDATA%\PhoneBridge\sunshine-auth.json` 生成；
   - 状态变「运行中 · 串流端口 47989 · 管理页 https://localhost:47990」；
   - Sunshine 首次启动会编译着色器，需要 10–20 秒，此时应显示「正在启动 Sunshine…」而不是报错。
2. 手机 Moonlight（PcView）里确认能自动发现主机（mDNS）或点 `+` 手动填 `192.168.31.36`；发起配对后电脑端卡片应出现待配对项，填入手机上的 4 位配对码 →「提交配对」。
3. 配对成功后选 `Desktop` 串流，逐项验收用户硬要求：
   - 单指点击 / 拖动反控、长按右键、双指上下滑滚动；
   - **双指缩放只缩放本地画面，且不会被识别成点击**（Moonlight `TouchContext` 原生行为，需实测确认）；
   - 全屏切换、虚拟鼠标模式切换；
   - **虚拟显示器 / 扩展屏（标注"测试功能"）**——Sunshine 侧需在 `sunshine.conf` 或 Web UI 启用虚拟显示，实测后决定是否补默认配置。
4. 记录真实数据（分辨率 / 帧率 / 码率 / 延迟），不要写估算值。

### P1 收尾与清理

5. **版本号**：当前 `android/app/build.gradle` 仍是 `versionCode 39 / versionName 1.2.36`。合入 Moonlight 属大改动，建议升 **1.2.37（versionCode 40）**，并同步 `ProtocolConstants.AppVersion`、`scripts/*.ps1`、`PhoneBridge.iss` 中的版本串。
6. **Java 端旧投屏死代码**：`android/.../engine/BridgeEngine.java`（约 124 处 screen 引用）、`net/BridgeConnection.java`（5 处）、`protocol/Messages.java`（28 处）仍保留旧 `screen_*` 协议实现，现在已无 UI 使用。编译通过但建议清理，避免后续误用；清理后同步删掉 PC 端 `Messages.cs` 里对应命令（若已删需复查一致性）。
7. **重启 Inno Setup 安装包**：`dist\PhoneBridge-Setup-1.2.36.exe` 时间戳早于本次改动，需重跑 `scripts\build-installer.ps1`（或 `build-all.ps1`），确认安装包内也带 `sunshine\` 目录（`PhoneBridge.iss` 已按 `dist\PhoneBridge-win-x64\*` 打包，理论上自动包含，但要验证体积/文件清单）。
8. **GPL 合规**：合入 Moonlight（GPL-3.0）后，客户端整体需按 GPL 分发。建议在仓库根加 `LICENSE`/`README` 的第三方声明段，Release 说明里注明 "Includes Moonlight Android (GPL-3.0) and Sunshine (GPL-3.0)"，并附源码获取方式。
9. 分流页（`page_links.xml` 已改）再走一遍真机确认：不硬撑满、信息层级正常。

### P2 发布

10. 构建 APK / Setup / 便携版 / 源码包；
11. Redmi Pro + K60 至尊版（`6LKNGYUWQKDITK4P`）双机真机验证（Android 6.0 必须仍可安装运行，minSdk 23 未变）；
12. 走 GitHub REST API 发布（**git push 直连与代理都 TLS 失败**）：
    - 模板脚本 `E:\phonebridge-tools\push-gh-1.2.35.ps1`（复制成 1.2.37 版改 `$tag`、版本串、附件名）；
    - 要点：以**远端 `refs/heads/main` 的 sha** 作 `base_tree`/`parents`（远端 main 由 API 创建，sha 与本地不同）；源码包用本地 HEAD 的 `git archive`；
    - 仓库 `David-chinese-wei/PhoneBridge`，PAT 见脚本内；
    - 最后 `robocopy` 同步到 `C:\Users\Administrator\自己的软件\PhoneBridge`。

---

## 4. 环境与命令速查

```powershell
# 工具链
$env:JAVA_HOME='E:\phonebridge-tools\jdk17\jdk-17.0.14+7'
$env:ANDROID_HOME="$env:LOCALAPPDATA\Android\Sdk"
$env:GRADLE_USER_HOME='E:\phonebridge-tools\gradle-home'
$gradle='E:\phonebridge-tools\gradle\gradle-8.11.1\bin\gradle.bat'

# Android 构建（必须用 ASCII junction 路径，中文路径会导致单测 ClassNotFoundException）
& $gradle -p 'E:\pb-build\android' --console=plain assembleRelease
# 产物：E:\pb-build\android\app\build\outputs\apk\release\app-release.apk

# 只编译 Moonlight 模块（改库内源码后快速验证）
& $gradle -p 'E:\pb-build\android' --console=plain :moonlight:compileReleaseJavaWithJavac

# Windows 构建（必须先杀进程；pwsh7 运行，PS5.1 读中文 UTF-8 会乱码）
Get-Process PhoneBridge -ErrorAction SilentlyContinue | Stop-Process -Force
& pwsh -NoProfile -File 'E:\phonebridge-build-link\scripts\build-windows.ps1'
& pwsh -NoProfile -File 'E:\phonebridge-build-link\scripts\build-installer.ps1'
# 产物：E:\phonebridge-build-link\dist\

# 设备
& 'D:\platform-tools\adb.exe' devices      # Redmi Pro WGIBCICQV4AQUKUG / K60 6LKNGYUWQKDITK4P
```

调试小抄：
- 唤醒/解锁：`input keyevent 224` → `input keyevent 82`（必要时 `input swipe 540 1400 540 400 150`）；`svc power stayon usb`。
- 截图要缩到 720~900 宽 JPG 再读，1080×1920 PNG 直接读会被压缩得看不清。
- 右侧导航是按 `layout_weight` 均分的 10 项（总览/监控/预览/快捷键/设置/日志/分流/进程/投屏/米家），点击坐标按 `navRail` 顶部起算，别照抄旧坐标。
- `uiautomator dump` 在本机 MIUI 上偶发 `could not get idle state`，失败就等 1 秒重试。

---

## 5. 关键文件清单

| 路径 | 作用 |
| --- | --- |
| `android/moonlight/build.gradle` | 合入的 Moonlight 库模块配置（compileSdk 35 的原因写在注释里） |
| `android/moonlight/src/main/AndroidManifest.xml` | 精简清单，PcView 无 LAUNCHER |
| `android/moonlight/src/main/jniLibs/arm64-v8a/libmoonlight-core.so` | 从官方 APK 提取的预编译 JNI |
| `android/app/src/main/res/layout/page_screen.xml` | 新投屏页（入口卡片，自然高度） |
| `android/app/src/main/java/.../ui/MainActivity.java` | `bindScreenPage()` / `refreshScreenStatus()` |
| `windows/PhoneBridge.Desktop/Services/SunshineService.cs` | Sunshine 启动/停止/配对（真实 HTTP API） |
| `windows/PhoneBridge.Desktop/Pages/SettingsPage.xaml(.cs)` | 新的「投屏 · Moonlight + Sunshine」卡片 |
| `scripts/build-windows.ps1` | 内置 `sunshine\` 到便携版 |
| `E:\phonebridge-tools\moonlight-sunshine\` | 调研产物与下载脚本（未入库） |

---

## 6. 已知风险 / 注意事项

1. **不要再把库模块 compileSdk 改回 36**：本机 aapt2 解析不了 `android-36/android.jar`（除非换 AGP 或修复 SDK）。
2. **okhttp 不要升回 5.x**：`okhttp-android` 会传递引入 AndroidX 并强制 compileSdk 37。
3. Moonlight 是 GPL-3.0，合入即传染整个客户端；Release 与 README 必须体现。Sunshine 同为 GPL-3.0，作为独立进程随包分发，需附源码获取说明。
4. Sunshine 首次启动慢（着色器编译），UI 必须有"正在启动"态，否则用户会以为失败。
5. 旧 `win-x64` 便携目录里若有上次实验残留的 Sunshine 进程（`sunshine.exe`），会占 47984/47989/47990 端口导致新实例起不来；`SunshineService.Stop()` 已按 exe 路径清理，手动调试时也要注意。
6. 本次所有改动**尚未 commit / push**（工作区 dirty）：`M` 二十余个文件、`?? android/moonlight/`、`?? item_mijia_device.xml`、`?? page_mijia.xml`、`?? MiJiaService.cs`、`?? SunshineService.cs`，另有 4 个删除文件。接手后先 `git status` 确认，再分两笔提交更清晰：
   - 第一笔：1.2.36 米家 + 投屏 v2 工作区既有改动；
   - 第二笔：Moonlight + Sunshine 全量替换（1.2.37）。

---

## 7. 待办清单（Todo）

> 接手后按此逐项推进；已完成项保留作进度记录。

### 已完成（本次会话）

- [x] 走 7890 代理 / 国内镜像调研并下载 Sunshine v2026.914.233613 与 Moonlight Android v12.2（APK + 源码）
- [x] 新增 `:moonlight` 库模块并合入 Moonlight Java 源码 + res + 精简清单
- [x] 从官方 APK 提取 `libmoonlight-core.so`（arm64-v8a / armeabi-v7a）到 jniLibs，免 NDK30 编译
- [x] 修补 Moonlight 源码 5 处 API 36/37 符号与 okhttp 4.12 兼容问题，compileSdk 35 编译通过
- [x] 手机端投屏页重写为 Moonlight 入口卡片（测试徽标 / 状态 pill / 使用步骤 / 底部提示），删除 `ScreenTouchView.java`
- [x] 电脑端新增 `SunshineService.cs`（启动/停止/凭据/待配对查询/提交 PIN），设置页投屏卡片替换为 Sunshine 配对卡片
- [x] 删除电脑端旧自研投屏代码：`ScreenStreamer.cs` / `TouchInjector.cs` / `ExtendDisplayWindow.cs` 及 `BridgeEngine.cs` 内全部 screen 逻辑
- [x] `build-windows.ps1` 自动内置 `sunshine\` 到便携版，便携版 zip 已产出（157.8 MB）
- [x] Android Release APK 构建成功（15.8 MB），Redmi Pro 真机验证：新投屏页显示正常、点入口进入 Moonlight `PcView` 无崩溃
- [x] 编写本交接文档并同步到主工作目录

### 待做（按优先级）

- [ ] **P0-1** 电脑端实机点「启动 Sunshine」，确认 `config\credentials`、`sunshine-auth.json` 生成，状态变为「运行中 · 串流端口 47989」
- [ ] **P0-2** 手机 Moonlight 自动发现（mDNS）或手动填 `192.168.31.36` 发起配对，电脑端卡片出现待配对项，填 4 位 PIN 点「提交配对」成功
- [ ] **P0-3** 配对后选 Desktop 串流，逐项验收：单指点击/拖动反控、长按右键、双指滚动、双指缩放只缩放本地且不误判点击、全屏、虚拟鼠标
- [ ] **P0-4** 验证虚拟显示器 / 扩展屏（标注测试功能），按需在 `sunshine.conf` 或 Sunshine Web UI 启用虚拟显示
- [ ] **P0-5** 记录真实串流数据（分辨率 / 帧率 / 码率 / 延迟），不写估算值
- [ ] **P1-1** 版本号升到 1.2.37（versionCode 40），同步 `ProtocolConstants.AppVersion`、`scripts/*.ps1`、`PhoneBridge.iss`
- [ ] **P1-2** 清理 Java 端旧投屏死代码（`BridgeEngine.java` / `BridgeConnection.java` / `Messages.java` 的 `screen_*` 协议实现）
- [ ] **P1-3** 重跑 `build-installer.ps1` 生成带 `sunshine\` 的 Inno Setup 安装包（当前 `PhoneBridge-Setup-1.2.36.exe` 是旧产物）
- [ ] **P1-4** GPL-3.0 合规：仓库加 LICENSE / 第三方声明，Release 说明注明 Moonlight + Sunshine（GPL-3.0）
- [ ] **P1-5** 分流页（`page_links.xml`）真机复查：不硬撑满、信息层级正常
- [ ] **P2-1** 分两笔本地 commit：1.2.36 既有改动；1.2.37 Moonlight + Sunshine 全量替换
- [ ] **P2-2** 构建 APK / Setup / 便携版 / 源码包四件套
- [ ] **P2-3** Redmi Pro（Android 6.0）+ K60 至尊版（`6LKNGYUWQKDITK4P`）双机真机验证
- [ ] **P2-4** 走 GitHub REST API 发布 v1.2.37（复制 `push-gh-1.2.35.1.2.36` 模板改版本串；以远端 `refs/heads/main` sha 为 base；四附件上传；robocopy 同步安装目录）
