# PhoneBridge 安装包汇总（binaries 分支）

本分支统一存放**所有历史与当前安装包**，不包含源码（源码在 `main` 分支）。
最新版本同时上传到 GitHub Releases，供手机 App「关于 → 检查更新」在线升级读取。

## android/（Android 客户端 APK）

| 文件 | 版本 | 说明 |
|---|---|---|
| `PhoneBridge-1.2.5.apk` | **1.2.5（最新，手机端热修）** | 修复键盘分页自动弹出并常驻软键盘的问题：进键盘页默认收起，点击中央区域/候选框/「调出键盘」才弹出；返回键或「收起键盘」立即收起；配套电脑端仍用 1.2.4 即可 |
| `PhoneBridge-1.2.4.apk` | 1.2.4 | 触控板 UI 重制（左侧工具栏/灵敏度折叠/旋转/左键右键），新增「键盘」分页直接调用手机默认输入法 + 电脑特殊键与修饰键；支持虚拟触控板驱动与自动降级。`versionCode 7`，支持 Android 6.0+ |
| `PhoneBridge-1.2.3.apk` | 1.2.3 | 触控板初版、链路假连接与零数据修复 |
| `PhoneBridge-1.2.1.apk` / `PhoneBridge-1.2.0.apk` / `PhoneBridge-1.1.0.apk` | 历史版本 | 历史存档 |

## windows/（Windows 安装程序）

| 文件 | 版本 | 说明 |
|---|---|---|
| `PhoneBridge-Setup-1.2.4.exe` | **1.2.4（最新）** | Inno Setup 安装包（约 86 MB），自带并默认自动安装 UMDF2 虚拟精确式触控板驱动（含卸载清理与签名证书自动导入），自包含 .NET 运行时、FFmpeg H.264 解码、官方 ADB 与 softcam |
| `PhoneBridge-Setup-1.2.3.exe` / `PhoneBridge-Setup-1.2.0.exe` / `PhoneBridge-Setup-1.1.0.exe` | 历史版本 | 历史存档 |

## 安装提示

1. 1.2.4 与 1.2.3 使用完全相同的 APK 证书签名（SHA-256 `9f:61:6b:a2…`），可直接覆盖安装升级。
2. Windows 触控板驱动使用项目自签名证书：安装包默认勾选自动导入 `Root` 与 `TrustedPublisher`（可取消勾选则不装驱动，自动降级鼠标/原生模式）。驱动尚未在 Windows 真机逐一手势实测，如遇到兼容问题可在设置页「卸载驱动」或重启后回退鼠标模拟模式。
3. Android 12 及以上首次启动请允许「附近设备 / 蓝牙」权限；使用「关于 → 下载更新」时如系统提示请允许「安装未知应用」。
