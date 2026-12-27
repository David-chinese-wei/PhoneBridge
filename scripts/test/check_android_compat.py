#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Android 6.0 (API 23) 兼容性静态扫描。

扫描 android/app/src/main/java 下全部 Java 源码，检查常见的高版本 API：
  - 确定为 API 24+/26+ 的 Java/Android API（无 SDK_INT 保护即报 ERROR）
  - 需要人工确认已用 Build.VERSION.SDK_INT 保护的 API（报 REVIEW 并列出上下文）

用法：
  python check_android_compat.py <android/app/src/main/java> [--json out.json]
退出码：存在 ERROR 时为 1，否则 0。
"""
import json
import os
import re
import sys

# (正则, 起始 API, 说明, 是否允许在 SDK_INT 保护块内出现)
RULES = [
    (r"\bimport\s+java\.time\.", 26, "java.time (API 26)", False),
    (r"\bimport\s+java\.util\.Base64\b|\bjava\.util\.Base64\.", 26, "java.util.Base64 (API 26)", False),
    (r"\bString\.join\s*\(", 26, "String.join (API 26)", False),
    (r"\bList\.of\s*\(|\bMap\.of\s*\(|\bSet\.of\s*\(", 30, "集合工厂 List.of/Map.of/Set.of (API 30)", False),
    (r"\bimport\s+java\.util\.function\.", 24, "java.util.function (API 24)", False),
    (r"\bimport\s+java\.util\.stream\.|\.stream\s*\(\s*\)", 24, "java.util.stream (API 24)", False),
    (r"\.getOrDefault\s*\(|\.computeIfAbsent\s*\(|\.putIfAbsent\s*\(|\.removeIf\s*\(|\.merge\s*\(|\.forEach\s*\(", 24, "Map/Collection 默认方法 (API 24)", False),
    (r"\bObjects\.requireNonNullElse", 30, "Objects.requireNonNullElse (API 30)", False),
    (r"\bNotificationChannel\b", 26, "NotificationChannel (API 26)", True),
    (r"startForeground\s*\([^;]*,[^;]*,[^;]*\)", 29, "三参数 startForeground (API 29)", True),
    (r"\.setForegroundServiceBehavior\s*\(|startForegroundService\s*\(", 26, "startForegroundService (API 26)", True),
    (r"getSystemService\s*\(\s*[A-Za-z0-9_]+\.class\s*\)", 23, "getSystemService(Class) (API 23)", False),
    (r"\bRequestNetwork|\bNetworkSpecifier", 99, "忽略", False),
    (r"\.setTooltipText\s*\(", 26, "View.setTooltipText (API 26)", True),
    (r"registerReceiver\s*\([^;]*,[^;]*,[^;]*\)", 33, "带 flags 的 registerReceiver (API 33)", True),
    (r"\bMediaCodec\b", 16, "忽略", False),
    (r"\.setColorFilter\s*\([^,)]*\)", 24, "单参数 setColorFilter (API 24)", True),
    (r"\bProcess\.myPid\b", 99, "忽略", False),
]
RULES = [r for r in RULES if r[3] != 99]

def scan_file(path):
    findings = []
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        lines = f.readlines()
    # 计算每个 SDK_INT 判断块的近似范围：从 if (Build.VERSION.SDK_INT >= X) 行到与之配对的右花括号
    guard_ranges = []  # (start_line, end_line)
    for i, line in enumerate(lines):
        if re.search(r"Build\.VERSION\.SDK_INT\s*>=\s*\d+", line) or re.search(r"Build\.VERSION\.SDK_INT\s*<\s*\d+", line):
            depth = 0
            started = False
            for j in range(i, min(i + 400, len(lines))):
                depth += lines[j].count("{") - lines[j].count("}")
                if "{" in lines[j]:
                    started = True
                if started and depth <= 0:
                    guard_ranges.append((i + 1, j + 1))
                    break
            else:
                guard_ranges.append((i + 1, i + 1))
    forbidden_import_re = re.compile(r"^import\s+(java\.time\.|java\.util\.Base64\b|java\.util\.function\.|java\.util\.stream\.)")
    for ln, line in enumerate(lines, start=1):
        stripped = line.strip()
        if stripped.startswith("//") or stripped.startswith("*"):
            continue
        # 单纯 import 一个高版本类（如 NotificationChannel）不会在低版本触发校验错误，只要实际使用处有 SDK_INT 保护；
        # 因此 import 行只对禁止引入的包（java.time / Base64 / stream / function）报错。
        is_import = stripped.startswith("import ")
        for pat, api, desc, can_guard in RULES:
            if is_import and can_guard and not forbidden_import_re.search(stripped):
                continue
            if re.search(pat, line):
                guarded = any(a <= ln <= b for (a, b) in guard_ranges)
                if can_guard and guarded:
                    continue
                findings.append({
                    "file": os.path.basename(path),
                    "line": ln,
                    "api": api,
                    "desc": desc,
                    "guarded": guarded,
                    "code": stripped[:160],
                })
    return findings

def main():
    if len(sys.argv) < 2:
        print("usage: check_android_compat.py <src_dir> [--json out.json]")
        sys.exit(2)
    src = sys.argv[1]
    out = None
    if "--json" in sys.argv:
        out = sys.argv[sys.argv.index("--json") + 1]
    files = []
    for root, _, names in os.walk(src):
        for n in names:
            if n.endswith(".java"):
                files.append(os.path.join(root, n))
    files.sort()
    all_findings = []
    for p in files:
        all_findings.extend(scan_file(p))
    errors = [f for f in all_findings if not f["guarded"]]
    print("Android API 23 兼容性静态扫描")
    print("扫描文件数: %d" % len(files))
    print("未保护的高版本 API 命中: %d" % len(errors))
    for f in all_findings:
        tag = "REVIEW" if f["guarded"] else "ERROR "
        print("  [%s] %s:%d  %s  | %s" % (tag, f["file"], f["line"], f["desc"], f["code"]))
    if out:
        with open(out, "w", encoding="utf-8") as fp:
            json.dump({"files": len(files), "findings": all_findings, "errors": len(errors)}, fp, ensure_ascii=False, indent=2)
    # API 23 可用性说明
    print("说明: API 23 可用但需注意——getSystemService(Class) 为 API 23 新增；PendingIntent.FLAG_IMMUTABLE 为 API 23 新增；")
    print("      AudioRecord/AudioTrack/Camera2 为 API 21+；startForeground(id, notif, type) 需 API 29+ 且已用 SDK_INT 保护。")
    sys.exit(0 if not errors else 1)

if __name__ == "__main__":
    main()
