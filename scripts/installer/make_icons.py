#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从唯一图标源生成全平台一致的 PhoneBridge 应用图标。

统一图形：深色圆角底 + 蓝青「手机 ↔ 电脑」连接图案（与 make_icon.py 完全相同）。
产出：
  - scripts/installer/phonebridge.ico / phonebridge.png（Inno Setup 安装包与源图）
  - windows/PhoneBridge.Desktop/Assets/phonebridge.ico（WPF 主窗口图标）
  - android/app/src/main/res/mipmap-*/ic_launcher.png、ic_launcher_round.png
  - android/app/src/main/res/drawable/ic_launcher_foreground.png、ic_launcher_background.xml
  - android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml、ic_launcher_round.xml
  - linux/icons/hicolor/<size>/apps/phonebridge.png（Linux 桌面图标）

用法：python3 scripts/installer/make_icons.py
"""
import os
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from make_icon import render  # noqa: E402

from PIL import Image, ImageDraw  # noqa: E402


def write(path, data=None):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    return path


def make_circle(base, size):
    """生成圆形裁切版（Android round launcher）。"""
    img = base.resize((size, size), Image.LANCZOS)
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).ellipse([0, 0, size - 1, size - 1], fill=255)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out


def main():
    base = render(512)
    installer_dir = os.path.join(ROOT, "scripts", "installer")
    ico_path = os.path.join(installer_dir, "phonebridge.ico")
    png_path = os.path.join(installer_dir, "phonebridge.png")
    write(ico_path)
    base.save(ico_path, format="ICO", sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
    base.resize((256, 256), Image.LANCZOS).save(png_path, format="PNG")

    # Windows WPF 主界面
    win_ico = os.path.join(ROOT, "windows", "PhoneBridge.Desktop", "Assets", "phonebridge.ico")
    write(win_ico)
    base.save(win_ico, format="ICO", sizes=[(16, 16), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])

    # Android 传统 mipmap（API 23-25）
    res = os.path.join(ROOT, "android", "app", "src", "main", "res")
    densities = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    for name, size in densities.items():
        d = write(os.path.join(res, "mipmap-" + name, "ic_launcher.png"))
        base.resize((size, size), Image.LANCZOS).save(d, format="PNG")
        d = write(os.path.join(res, "mipmap-" + name, "ic_launcher_round.png"))
        make_circle(base, size).save(d, format="PNG")

    # Android 自适应图标（API 26+），前景与 Windows/Linux 使用同一张图
    fg = write(os.path.join(res, "drawable", "ic_launcher_foreground.png"))
    base.resize((256, 256), Image.LANCZOS).save(fg, format="PNG")
    bg = write(os.path.join(res, "values", "ic_launcher_background.xml"))
    with open(bg, "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n'
                '<resources>\n'
                '    <color name="ic_launcher_background">#0B1626</color>\n'
                '</resources>\n')
    adaptive = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@color/ic_launcher_background" />\n'
        '    <foreground android:drawable="@drawable/ic_launcher_foreground" />\n'
        '</adaptive-icon>\n'
    )
    for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
        p = write(os.path.join(res, "mipmap-anydpi-v26", name))
        with open(p, "w", encoding="utf-8") as f:
            f.write(adaptive)

    # Linux hicolor 图标
    for size in (48, 64, 128, 256):
        p = write(os.path.join(ROOT, "linux", "icons", "hicolor", f"{size}x{size}", "apps", "phonebridge.png"))
        base.resize((size, size), Image.LANCZOS).save(p, format="PNG")

    print("统一图标已生成（Windows / Android / Linux 共用同一图形）")


if __name__ == "__main__":
    main()
