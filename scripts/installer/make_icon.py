#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成 PhoneBridge 应用图标 (windows/assets/phonebridge.ico) 与 Android 风格 PNG。

纯 Pillow 绘制：深色圆角底 + 蓝青渐变 "PB" 连接图形。
用法：python make_icon.py <输出.ico>
"""
import os
import sys
from PIL import Image, ImageDraw


def lerp(a, b, t):
    return int(a + (b - a) * t)


def render(size):
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    r = size // 6
    # 背景圆角方块（深蓝渐变）
    bg = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    bd = ImageDraw.Draw(bg)
    for y in range(size):
        t = y / max(1, size - 1)
        c = (lerp(6, 16, t), lerp(11, 30, t), lerp(20, 52, t), 255)
        bd.line([(0, y), (size, y)], fill=c)
    mask = Image.new("L", (size, size), 0)
    md = ImageDraw.Draw(mask)
    md.rounded_rectangle([0, 0, size - 1, size - 1], radius=r, fill=255)
    img.paste(bg, (0, 0), mask)
    d = ImageDraw.Draw(img)

    # 渐变描边
    bw = max(2, size // 32)
    for i in range(bw):
        t = i / max(1, bw - 1)
        col = (lerp(34, 59, t), lerp(211, 130, t), lerp(238, 246, t), 255)
        d.rounded_rectangle([i, i, size - 1 - i, size - 1 - i], radius=r, outline=col, width=1)

    # 两个相连的圆角设备块（手机 + 电脑）
    u = size / 100.0
    # 手机
    d.rounded_rectangle([24 * u, 22 * u, 46 * u, 78 * u], radius=5 * u, fill=(34, 211, 238, 255))
    d.rounded_rectangle([28 * u, 30 * u, 42 * u, 68 * u], radius=2 * u, fill=(8, 18, 34, 255))
    # 电脑
    d.rounded_rectangle([54 * u, 32 * u, 80 * u, 60 * u], radius=3 * u, fill=(59, 130, 246, 255))
    d.rounded_rectangle([58 * u, 36 * u, 76 * u, 56 * u], radius=1.5 * u, fill=(8, 18, 34, 255))
    d.rounded_rectangle([60 * u, 60 * u, 74 * u, 64 * u], radius=1 * u, fill=(59, 130, 246, 255))
    # 连接线（青→蓝）
    for x in range(int(46 * u), int(54 * u)):
        t = (x - 46 * u) / max(1.0, 8 * u)
        col = (lerp(34, 59, t), lerp(211, 130, t), lerp(238, 246, t), 255)
        d.line([(x, 45 * u), (x, 51 * u)], fill=col)
    d.ellipse([47 * u, 45 * u, 53 * u, 51 * u], fill=(230, 241, 255, 255))
    return img


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else "phonebridge.ico"
    os.makedirs(os.path.dirname(os.path.abspath(out)), exist_ok=True)
    base = render(256)
    base.save(out, format="ICO", sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
    png = os.path.splitext(out)[0] + ".png"
    base.save(png)
    print("icon written:", out, png)


if __name__ == "__main__":
    main()
