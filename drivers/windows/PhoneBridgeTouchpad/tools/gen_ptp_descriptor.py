#!/usr/bin/env python3
"""
Generates PtpReportDescriptor.h for the PhoneBridge UMDF2 virtual Precision Touchpad.

Layout:
  Input Report ID 1 (Touchpad TLC), total 35 bytes including report ID:
    byte 0          : report ID (1)
    5 slots x 6B    : at 1 + 6*i:
                      byte0 = TipSwitch(bit0) | Confidence(bit1, always 0) | pad(6)
                      byte1 = Contact Identifier (0..4)
                      byte2..3 = X uint16 LE (0..65535)
                      byte4..5 = Y uint16 LE (0..65535)
    bytes 31..32    : Scan Time uint16 LE
    byte 33         : Contact Count uint8 (number of contacts with TipSwitch=1)
    byte 34         : Button 1 (bit0) + 7 constant bits (we never press hardware buttons;
                      Windows synthesizes tap-to-click / right-click from touch contacts)
  Feature Report ID 2 (3B incl ID): max contacts (5), pad type (0)
  Feature Report ID 3 (257B incl ID): PTPHQA 256-byte sample certification blob
  Config TLC:
    Feature Report ID 4 (2B incl ID): Input Mode (3 = touchpad, 0 = mouse)
    Feature Report ID 5 (2B incl ID): Surface switch (bit0), Button switch (bit1), 6 const bits
  Mouse TLC:
    Input Report ID 6 (4B incl ID): buttons byte, X rel int8, Y rel int8
"""
import os
import re
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_H = os.path.join(ROOT, "package", "PtpReportDescriptor.h")

RID_TOUCHPAD = 1
RID_MAX_COUNT = 2
RID_PTPHQA = 3
RID_INPUT_MODE = 4
RID_FUNCTION_SWITCH = 5
RID_MOUSE = 6

MAX_CONTACTS = 5

b = []
def emit(*xs):
    b.extend(xs)
def u8(v): emit(0x25, v) if v <= 127 else emit(0x26, v & 0xff, (v >> 8) & 0xff)
def lmin(v): emit(0x15, v) if v >= 0 else emit(0x15, v & 0xff)
def lmax(v): emit(0x25, v) if v <= 127 else emit(0x26, v & 0xff, (v >> 8) & 0xff)
def rsize(v): emit(0x75, v)
def rcount(v): emit(0x95, v) if v <= 127 else emit(0x96, v & 0xff, (v >> 8) & 0xff)
def upage(v): emit(0x05, v) if v <= 127 else emit(0x06, v & 0xff, (v >> 8) & 0xff)
def usage(v): emit(0x09, v) if v <= 127 else emit(0x0a, v & 0xff, (v >> 8) & 0xff)
def rid(v): emit(0x85, v)
def coll(t): emit(0xa1, t)
def endc(): emit(0xc0)
def inp(f): emit(0x81, f)
def feat(f): emit(0xb1, f)

# ---------------- Touchpad TLC ----------------
upage(0x0D); usage(0x05); coll(0x01)
rid(RID_TOUCHPAD)
for slot in range(MAX_CONTACTS):
    upage(0x0D); usage(0x22); coll(0x02)
    lmin(0); lmax(1)
    usage(0x42)  # Tip switch (bit 0)
    usage(0x47)  # Confidence (bit 1) - keep 0 for high-confidence contacts
    rsize(1); rcount(2); inp(0x02)
    rsize(6); rcount(1); inp(0x03)  # 6 constant bits padding byte 0
    lmin(0); lmax(15)
    rsize(8); rcount(1)
    usage(0x51); inp(0x02)          # Contact Identifier byte 1 (0..4 fits 4 bits, use 8 bits for alignment)
    # X, Y: uint16 0..65535
    upage(0x01); lmin(0); lmax(65535)
    rsize(16); rcount(2)
    usage(0x30); usage(0x31); inp(0x02)
    endc()  # Finger logical collection

# Scan Time (uint16)
upage(0x0D); lmin(0); lmax(65535)
rsize(16); rcount(1)
usage(0x56); inp(0x02)

# Contact Count (uint8)
lmax(127)
rsize(8); rcount(1)
usage(0x54); inp(0x02)

# Button 1 (1 bit) + 7 constant bits
upage(0x09); usage(0x01)
lmin(0); lmax(1)
rsize(1); rcount(1); inp(0x02)
rsize(1); rcount(7); inp(0x03)

# Contact Count Maximum (usage 0x55) + Pad Type (usage 0x59): two uint8 features
upage(0x0D); lmin(0); lmax(255)
rid(RID_MAX_COUNT)
usage(0x55); usage(0x59)
rsize(8); rcount(2); feat(0x02)

# PTPHQA feature (256 bytes, vendor page 0xFF00 usage 0xC5)
upage(0xFF00); rid(RID_PTPHQA); usage(0xC5)
lmin(0); lmax(255)
rsize(8); rcount(256); feat(0x02)
endc()  # Touchpad Application collection

# ---------------- Configuration TLC ----------------
upage(0x0D); usage(0x0E); coll(0x01)
rid(RID_INPUT_MODE)
usage(0x52); lmin(0); lmax(10)
rsize(8); rcount(1); feat(0x02)

upage(0x0D)
rid(RID_FUNCTION_SWITCH)
usage(0x57); usage(0x58)
lmin(0); lmax(1)
rsize(1); rcount(2); feat(0x02)
rsize(1); rcount(6); feat(0x03)  # 6 constant bits
endc()  # Config Application collection

# ---------------- Mouse TLC ----------------
upage(0x01); usage(0x02); coll(0x01)
rid(RID_MOUSE)
usage(0x01); coll(0x00)
upage(0x09); lmin(0); lmax(1)
emit(0x19, 0x01, 0x29, 0x02)  # Usage Min 1, Usage Max 2
rsize(1); rcount(2); inp(0x02)
rcount(6); inp(0x03)
upage(0x01); usage(0x30); usage(0x31)
lmin(0x81); lmax(127)  # signed -127..127
rsize(8); rcount(2); inp(0x06)  # Rel
endc(); endc()

# ---------------- Verify report lengths by parsing descriptor ----------------
items_in = {}
items_feat = {}
rep_size, rep_count, cur_id = 0, 0, 0
has_id = set()
i = 0
while i < len(b):
    p = b[i]; i += 1
    n = p & 3
    if n == 3: n = 4
    v = int.from_bytes(bytes(b[i:i+n]), 'little')
    i += n
    tag = p & 0xFC
    if tag == 0x74: rep_size = v
    elif tag == 0x94: rep_count = v
    elif tag == 0x84:
        cur_id = v; has_id.add(v)
    elif tag == 0x80:
        items_in[cur_id] = items_in.get(cur_id, 0) + rep_size * rep_count
    elif tag == 0xB0 or tag == 0xB4:
        items_feat[cur_id] = items_feat.get(cur_id, 0) + rep_size * rep_count

for k in has_id:
    items_in.setdefault(k, 0)
    items_feat.setdefault(k, 0)

in_bytes = {k: (v + 7) // 8 + 1 for k, v in items_in.items() if v > 0}
feat_bytes = {k: (v + 7) // 8 + 1 for k, v in items_feat.items() if v > 0}
assert in_bytes[RID_TOUCHPAD] == 35, f"unexpected touchpad input len {in_bytes}"
assert feat_bytes[RID_MAX_COUNT] == 3, f"unexpected max count len {feat_bytes}"
assert feat_bytes[RID_PTPHQA] == 257, f"unexpected ptphqa len {feat_bytes}"
assert feat_bytes[RID_INPUT_MODE] == 2, f"unexpected input mode len {feat_bytes}"
assert feat_bytes[RID_FUNCTION_SWITCH] == 2, f"unexpected switch len {feat_bytes}"
assert in_bytes[RID_MOUSE] == 4, f"unexpected mouse len {in_bytes}"
assert len(b) < 512

# Official 256-byte sample certification blob published by Microsoft Learn
# ("Touchpad collection" - certification status report). Vendored hex list so
# offline builds never depend on learn.microsoft.com availability.
BLOB_FILE = os.path.join(HERE_DIR := os.path.dirname(os.path.abspath(__file__)), "ptphqa_sample.txt")
blob = [int(x, 16) for x in open(BLOB_FILE).read().split(",")]
assert len(blob) == 256

def fmt_bytes(data, per_line=16):
    lines = []
    for off in range(0, len(data), per_line):
        lines.append("    " + ", ".join(f"0x{x:02x}" for x in data[off:off+per_line]) + ",")
    return "\n".join(lines)

h = f"""/*
 * AUTO-GENERATED by tools/gen_ptp_descriptor.py - DO NOT EDIT BY HAND.
 * Precision Touchpad HID report descriptor per Microsoft Learn PTP sample,
 * expanded to 5 parallel finger slots with 16-bit coordinates.
 * Certification blob is the official 256-byte sample from Microsoft Learn.
 */
#pragma once

#define PBTP_REPORT_ID_TOUCHPAD        {RID_TOUCHPAD}u
#define PBTP_REPORT_ID_MAX_COUNT       {RID_MAX_COUNT}u
#define PBTP_REPORT_ID_PTPHQA          {RID_PTPHQA}u
#define PBTP_REPORT_ID_INPUT_MODE      {RID_INPUT_MODE}u
#define PBTP_REPORT_ID_FUNCTION_SWITCH {RID_FUNCTION_SWITCH}u
#define PBTP_REPORT_ID_MOUSE           {RID_MOUSE}u

#define PBTP_INPUT_REPORT_LEN          {in_bytes[RID_TOUCHPAD]}u
#define PBTP_MAX_FEATURE_REPORT_LEN    257u

static const UCHAR g_PtpReportDescriptor[{len(b)}] = {{
{fmt_bytes(b)}
}};

#define PBTP_REPORT_DESCRIPTOR_LENGTH (sizeof(g_PtpReportDescriptor))

static const UCHAR g_PtpSampleCertBlob[256] = {{
{fmt_bytes(blob)}
}};
"""
os.makedirs(os.path.dirname(OUT_H), exist_ok=True)
open(OUT_H, "w").write(h)
print(f"Generated {OUT_H}: descriptor {len(b)} bytes, input lens {in_bytes}, feature lens {feat_bytes}")
