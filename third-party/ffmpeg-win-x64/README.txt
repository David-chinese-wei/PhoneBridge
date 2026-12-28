Windows 构建所需的 FFmpeg 原生解码库（avcodec-63.dll / avutil-61.dll / swscale-10.dll）体积较大，不直接放进源码仓库。

获取方式（任选其一）：
1) 运行仓库自带脚本：powershell -ExecutionPolicy Bypass -File scripts/fetch-third-party.ps1
2) 手动下载 GitHub Release v1.2.1 中的附件 PhoneBridge-third-party-deps.zip，解压到仓库根目录（保持目录结构）。

解压后这些 DLL 会被 PhoneBridge.Desktop.csproj 自动复制到程序根目录（H.264 硬编解码所需）。
LICENSE-FFmpeg-LGPL.txt 已随本目录一并保留。
