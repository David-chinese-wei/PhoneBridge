#!/usr/bin/env python3
"""Mirror SDK/WDK header directories to lowercase names and lowercase #include paths.

Windows SDK headers mix filename case (Windows.h, DriverSpecs.h, WinUser.h) and Linux
filesystems are case-sensitive. Flat-mirroring into a build-only directory with all
filenames and include directives lowercased makes clang's case-sensitive lookup exact.
"""
import os
import re
import shutil
import sys

INC_RE = re.compile(r'(#\s*(?:include|import)\s*)([<"])([^>"]+)([>"])', re.I)

def convert_include(m):
    pre, q1, path, q2 = m.groups()
    norm = path.replace('\\', '/').lower()
    return f"{pre}{q1}{norm}{q2}"

def mirror(src, dst, rewrite=True):
    os.makedirs(dst, exist_ok=True)
    for name in os.listdir(src):
        s = os.path.join(src, name)
        if not os.path.isfile(s) or not name.lower().endswith(('.h', '.hpp', '.inl', '.c')):
            continue
        d = os.path.join(dst, name.lower())
        with open(s, 'rb') as f:
            raw = f.read()
        # Drop UTF-8 BOM if present, preserve text bytes otherwise.
        if raw.startswith(b'\xef\xbb\xbf'):
            raw = raw[3:]
        text = raw.decode('latin-1')
        if rewrite:
            text = INC_RE.sub(convert_include, text)
        with open(d, 'w', encoding='latin-1') as f:
            f.write(text)

def main():
    out = sys.argv[1]
    if os.path.exists(out):
        shutil.rmtree(out)
    os.makedirs(out)
    groups = sys.argv[2:]
    for spec in groups:
        label, src = spec.split('=', 1)
        mirror(src, os.path.join(out, label), rewrite=True)
    print(f"Prepared lowercase header mirrors in {out}")

if __name__ == '__main__':
    main()
