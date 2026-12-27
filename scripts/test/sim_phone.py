#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
PhoneBridge 自动化联调测试：模拟 Android 客户端（PBCP v1 拨号方）。

仅使用 Python 标准库 + Pillow（生成测试 JPEG）。用途：在没有真机的情况下，
对 Windows 端（PhoneBridge.TestHost 或 PhoneBridge.Desktop）做真实协议级联调：
  1. 局域网 UDP 发现（probe -> announce）
  2. TCP 握手（HELLO -> HELLO_ACK，含 PIN 校验/重试）
  3. 心跳与 RTT 测量
  4. VIDEO：以目标 FPS 发送真实 JPEG 帧，统计发送 fps / 码率
  5. MICROPHONE：以 20ms 块发送正弦波 PCM16
  6. SPEAKER：接收电脑回传的 PCM16（WASAPI Loopback），统计块数 / 码率
  7. STREAM_STATE 幂等状态同步与 STATS 上报
结束时输出 JSON 报告（实测数据，不伪造）。

用法示例：
  python sim_phone.py --host 127.0.0.1 --port 47811 --pin 1234 --seconds 15 \
      --video --mic --speaker --width 1280 --height 720 --fps 30 --out report.json
  python sim_phone.py --discover --pin 1234 --seconds 10 --video --mic --speaker
"""
import argparse
import io
import json
import math
import os
import socket
import struct
import sys
import threading
import time

MAGIC = b"PBRG"
VERSION = 1
HEADER_FMT = ">4sBBBBIIq"
HEADER_SIZE = struct.calcsize(HEADER_FMT)
MAX_PAYLOAD = 8 * 1024 * 1024

CH_CONTROL, CH_VIDEO, CH_MIC, CH_SPEAKER, CH_HEARTBEAT = 0, 1, 2, 3, 4
T_HELLO, T_HELLO_ACK = 0x01, 0x02
T_STREAM_STATE = 0x12
T_VIDEO_FRAME, T_AUDIO_FRAME = 0x20, 0x21
T_STATS, T_CONTROL = 0x30, 0x40
T_HEARTBEAT, T_HEARTBEAT_ACK = 0x50, 0x51
T_ERROR, T_BYE = 0x60, 0x7F
FLAG_KEYFRAME, FLAG_JSON = 0x01, 0x02

DISC_PORT = 47810
APP_VERSION = "1.0.0-sim"
DEVICE_ID = "android-sim0000000000001"


def now_us():
    return int(time.time() * 1_000_000)


def now_ms():
    return int(time.time() * 1000)


class Frame(object):
    __slots__ = ("type", "channel", "flags", "seq", "ts", "payload")

    def __init__(self, type_, channel, flags, seq, ts, payload):
        self.type = type_
        self.channel = channel
        self.flags = flags
        self.seq = seq
        self.ts = ts
        self.payload = payload

    def json(self):
        return json.loads(self.payload.decode("utf-8"))


class SimPhone(object):
    def __init__(self, args):
        self.args = args
        self.sock = None
        self.wlock = threading.Lock()
        self.seq = {CH_CONTROL: 0, CH_VIDEO: 0, CH_MIC: 0, CH_SPEAKER: 0, CH_HEARTBEAT: 0}
        self.stop_evt = threading.Event()
        self.logs = []
        self.log_lock = threading.Lock()

        # 本地通道实际状态
        self.channels = {
            "video": {"state": "off", "config": None},
            "microphone": {"state": "off", "config": None},
            "speaker": {"state": "off", "config": None},
        }
        self.state_lock = threading.RLock()

        # 统计
        self.video_frames_sent = 0
        self.video_bytes_sent = 0
        self.mic_chunks_sent = 0
        self.mic_bytes_sent = 0
        self.speaker_chunks_rx = 0
        self.speaker_bytes_rx = 0
        self.speaker_kbps_window = 0.0
        self.speaker_rms_sum = 0.0
        self.speaker_rms_sq_sum = 0.0
        self.speaker_rms_max = 0.0
        self.speaker_rms_n = 0
        self.speaker_rms_tail = []
        self.remote_states = {}
        self.remote_stats = {}
        self.rtts = []
        self.heartbeats_sent = 0
        self.heartbeat_acks = 0
        self.errors_rx = []
        self.control_rx = []
        self.rx_frames = 0
        self.tx_frames = 0
        self.rx_bytes = 0
        self.tx_bytes = 0
        self.last_rx_time = time.time()
        self._win = {"t": time.time(), "v_bytes": 0, "v_frames": 0, "m_bytes": 0, "s_bytes": 0}

        self.video_jpegs = []
        self.video_cfg = {
            "width": args.width,
            "height": args.height,
            "fps": args.fps,
            "format": "mjpeg",
            "rotation": 0,
            "mirror": False,
        }
        self.mic_cfg = {"sampleRate": args.mic_rate, "channels": 1, "format": "pcm_s16le"}
        self.speaker_cfg = {"sampleRate": 48000, "channels": 2, "format": "pcm_s16le"}
        self._pcm_cursor = 0

    # ------------------------------------------------------------------ log
    def log(self, msg):
        line = "[%s] %s" % (time.strftime("%H:%M:%S"), msg)
        with self.log_lock:
            self.logs.append(line)
        print(line, flush=True)

    # ------------------------------------------------------------ discovery
    def discover(self, timeout=4.0):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        s.settimeout(0.5)
        probe = {
            "pb": "discover", "protocol": 1, "kind": "probe",
            "role": "android", "deviceId": DEVICE_ID,
        }
        data = json.dumps(probe).encode("utf-8")
        end = time.time() + timeout
        found = []
        try:
            while time.time() < end and not found:
                for dst in ("255.255.255.255", "127.0.0.1"):
                    try:
                        s.sendto(data, (dst, DISC_PORT))
                    except OSError:
                        pass
                try:
                    buf, addr = s.recvfrom(4096)
                    msg = json.loads(buf.decode("utf-8"))
                    if msg.get("pb") == "discover" and msg.get("kind") == "announce":
                        found.append({"msg": msg, "addr": addr[0]})
                        self.log("discovery announce from %s: %s" % (addr[0], msg.get("name")))
                except socket.timeout:
                    continue
        finally:
            s.close()
        return found

    # ------------------------------------------------------------ conn layer
    def connect(self, host, port, timeout=8.0):
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.settimeout(None)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.log("TCP connected %s:%d" % (host, port))

    def send_frame(self, type_, channel, payload, flags=0, timestamp=0):
        with self.wlock:
            if self.sock is None:
                return
            seq = self.seq[channel]
            self.seq[channel] = (seq + 1) & 0xFFFFFFFF
            header = struct.pack(HEADER_FMT, MAGIC, VERSION, type_, channel, flags, seq, len(payload), timestamp)
            try:
                self.sock.sendall(header + payload)
                self.tx_frames += 1
                self.tx_bytes += HEADER_SIZE + len(payload)
            except OSError as e:
                self.log("send error: %s" % e)
                self.stop_evt.set()

    def send_json(self, type_, obj, channel=CH_CONTROL):
        self.send_frame(type_, channel, json.dumps(obj, ensure_ascii=False).encode("utf-8"), flags=FLAG_JSON)

    def _recv_exact(self, n):
        buf = bytearray()
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise ConnectionError("peer closed")
            buf.extend(chunk)
        return bytes(buf)

    def read_frame(self):
        head = self._recv_exact(HEADER_SIZE)
        magic, ver, type_, channel, flags, seq, length, ts = struct.unpack(HEADER_FMT, head)
        if magic != MAGIC:
            raise ValueError("bad magic %r" % magic)
        if ver != VERSION:
            raise ValueError("bad version %d" % ver)
        if length > MAX_PAYLOAD:
            raise ValueError("payload too large %d" % length)
        payload = self._recv_exact(length) if length else b""
        self.rx_frames += 1
        self.rx_bytes += HEADER_SIZE + length
        self.last_rx_time = time.time()
        return Frame(type_, channel, flags, seq, ts, payload)

    # ------------------------------------------------------------ handshake
    def hello(self, pin):
        cfg = {
            "video": self.video_cfg,
            "mic": self.mic_cfg,
            "speaker": self.speaker_cfg,
        }
        hello = {
            "protocol": 1,
            "role": "android",
            "deviceId": DEVICE_ID,
            "name": "PhoneBridge-Sim (Android 6.0 模拟)",
            "model": "Simulator",
            "osVersion": "6.0.1",
            "sdk": 23,
            "appVersion": APP_VERSION,
            "pin": pin or "",
            "capabilities": {"video": ["mjpeg"], "mic": True, "speaker": True},
            "config": cfg,
        }
        self.send_json(T_HELLO, hello)

    def handshake(self, pin):
        self.hello(pin)
        attempts = 0
        while True:
            fr = self.read_frame()
            if fr.type == T_HELLO_ACK:
                ack = fr.json()
                if ack.get("ok"):
                    self.log("HELLO_ACK ok: server=%s session=%s pinRequired=%s" %
                             (ack.get("name"), ack.get("sessionId"), ack.get("pinRequired")))
                    return ack
                code = ack.get("code")
                self.log("HELLO_ACK rejected: code=%s message=%s" % (code, ack.get("message")))
                if code in ("pin_required", "pin_invalid") and attempts < 4:
                    attempts += 1
                    if not pin:
                        return {"ok": False, "code": code, "message": ack.get("message", "")}
                    # 协议允许在同一连接上重发 HELLO（最多 5 次尝试），模拟用户重新输入 PIN
                    self.log("HELLO retry #%d with pin" % attempts)
                    self.hello(pin)
                    continue
                return ack
            elif fr.type == T_HEARTBEAT:
                self.send_frame(T_HEARTBEAT_ACK, CH_HEARTBEAT, fr.payload)
            else:
                self.log("unexpected frame during handshake: type=0x%02x" % fr.type)

    # ------------------------------------------------------------ state sync
    def set_channel(self, name, state, config=None, reason="sim"):
        """本地应用通道状态并主动广播 STREAM_STATE（模拟手机本地 UI 切换）。"""
        with self.state_lock:
            if state == "on":
                cur = self.channels[name]
                cur["state"] = "on"
                cur["config"] = dict(config)
            else:
                self.channels[name]["state"] = "off"
                self.channels[name]["config"] = None
            actual = self.channels[name]
        msg = {"channel": name, "state": actual["state"]}
        if actual["state"] == "on":
            msg["config"] = actual["config"]
        self.send_json(T_STREAM_STATE, msg)
        self.log("TX STREAM_STATE %s state=%s" % (name, state))

    def _reply_actual_if_needed(self, name, requested, reason=""):
        with self.state_lock:
            actual = self.channels[name]
            a_state = actual["state"]
            a_cfg = actual["config"]
            same = (a_state == requested.get("state"))
            if same and a_state == "on":
                r_cfg = requested.get("config") or {}
                same = all(a_cfg.get(k) == r_cfg.get(k) for k in ("width", "height", "fps", "format")) if name == "video" else \
                    (a_cfg.get("sampleRate") == r_cfg.get("sampleRate") and a_cfg.get("channels") == r_cfg.get("channels"))
            if same:
                return
            msg = {"channel": name, "state": a_state}
            if a_state == "on":
                msg["config"] = a_cfg
            if reason:
                msg["reason"] = reason
        self.send_json(T_STREAM_STATE, msg)
        self.log("TX STREAM_STATE(actual) %s state=%s reason=%s" % (name, a_state, reason))

    def on_remote_stream_state(self, msg):
        name = msg.get("channel")
        state = msg.get("state")
        cfg = msg.get("config")
        self.log("RX STREAM_STATE %s state=%s" % (name, state))
        with self.state_lock:
            self.remote_states[name] = msg
        if name == "video":
            if state == "on":
                # 模拟手机：按请求配置开启（配置不相同时回发实际值；本模拟器总能满足）
                self.set_local(name, "on", cfg or self.video_cfg)
            else:
                self.set_local(name, "off")
            self._reply_actual_if_needed(name, msg)
        elif name == "microphone":
            if state == "on":
                self.set_local(name, "on", cfg or self.mic_cfg)
            else:
                self.set_local(name, "off")
            self._reply_actual_if_needed(name, msg)
        elif name == "speaker":
            # PC 回传扬声器：模拟器“播放”（统计接收），并回发实际配置
            if state == "on":
                self.set_local(name, "on", cfg or self.speaker_cfg)
            else:
                self.set_local(name, "off")
            self._reply_actual_if_needed(name, msg)

    def set_local(self, name, state, config=None):
        with self.state_lock:
            cur = self.channels[name]
            cur["state"] = state
            cur["config"] = dict(config) if (state == "on" and config) else None

    # ------------------------------------------------------------ media
    def prepare_video(self):
        from PIL import Image, ImageDraw
        w, h = self.video_cfg["width"], self.video_cfg["height"]
        # 先构造一张真实渐变底图（逐行绘制，速度快），再叠加移动色块与文字生成多帧
        base = Image.new("RGB", (w, h))
        bd = ImageDraw.Draw(base)
        for y in range(h):
            g = (y * 255) // max(1, h - 1)
            for x0 in range(0, w, 16):
                r = (x0 * 255) // max(1, w - 1)
                bd.line([(x0, y), (min(w - 1, x0 + 15), y)], fill=(r, g, 96))
        frames = []
        for i in range(4):
            img = base.copy()
            draw = ImageDraw.Draw(img)
            bx, by = (i * w) // 6, (i * h) // 6
            draw.rectangle([bx, by, bx + w // 5, by + h // 5], fill=(34, 211, 238))
            draw.text((12, 12), "PhoneBridge Test %dx%d f%d %s" % (w, h, i, time.strftime("%H:%M:%S")),
                      fill=(230, 241, 255))
            buf = io.BytesIO()
            img.save(buf, format="JPEG", quality=self.args.quality)
            frames.append(buf.getvalue())
        self.video_jpegs = frames
        self.log("prepared %d JPEG frames %dx%d q=%d, avg %d bytes/frame" %
                 (len(frames), w, h, self.args.quality, sum(len(f) for f in frames) // len(frames)))

    def video_loop(self):
        idx = 0
        period = 1.0 / float(self.video_cfg["fps"])
        next_t = time.time()
        while not self.stop_evt.is_set():
            with self.state_lock:
                on = self.channels["video"]["state"] == "on"
            if not on or not self.video_jpegs:
                time.sleep(0.01)
                next_t = time.time()
                continue
            jpg = self.video_jpegs[idx % len(self.video_jpegs)]
            idx += 1
            self.send_frame(T_VIDEO_FRAME, CH_VIDEO, jpg, flags=FLAG_KEYFRAME, timestamp=now_us())
            self.video_frames_sent += 1
            self.video_bytes_sent += len(jpg)
            self._win["v_bytes"] += len(jpg)
            self._win["v_frames"] += 1
            next_t += period
            delay = next_t - time.time()
            if delay > 0:
                time.sleep(delay)
            elif delay < -period * 2:
                next_t = time.time()  # 落后太多则重新对齐

    def mic_loop(self):
        rate = self.mic_cfg["sampleRate"]
        chunk_samples = rate // 50  # 20ms
        amp = 8000
        freq = 440.0
        buf = bytearray()
        while not self.stop_evt.is_set():
            with self.state_lock:
                on = self.channels["microphone"]["state"] == "on"
            if not on:
                time.sleep(0.01)
                continue
            # 生成 20ms 正弦 PCM16
            buf = bytearray()
            t0 = self._pcm_cursor
            for i in range(chunk_samples):
                v = int(amp * math.sin(2 * math.pi * freq * (t0 + i) / rate))
                buf += struct.pack("<h", v)
            self._pcm_cursor += chunk_samples
            self.send_frame(T_AUDIO_FRAME, CH_MIC, bytes(buf), flags=0, timestamp=now_us())
            self.mic_chunks_sent += 1
            self.mic_bytes_sent += len(buf)
            self._win["m_bytes"] += len(buf)
            time.sleep(0.02)

    # ------------------------------------------------------------ threads
    def reader_loop(self):
        try:
            while not self.stop_evt.is_set():
                fr = self.read_frame()
                if fr.type == T_HEARTBEAT:
                    self.send_frame(T_HEARTBEAT_ACK, CH_HEARTBEAT, fr.payload)
                elif fr.type == T_HEARTBEAT_ACK:
                    if len(fr.payload) >= 8:
                        sent_ms = struct.unpack(">q", fr.payload[:8])[0]
                        rtt = now_ms() - sent_ms
                        self.rtts.append(rtt)
                        self.heartbeat_acks += 1
                elif fr.type == T_STREAM_STATE:
                    self.on_remote_stream_state(fr.json())
                elif fr.type == T_AUDIO_FRAME and fr.channel == CH_SPEAKER:
                    self.speaker_chunks_rx += 1
                    self.speaker_bytes_rx += len(fr.payload)
                    self._win["s_bytes"] += len(fr.payload)
                    # 统计回传 PCM 的 RMS（用于验证回声消除等）
                    n = len(fr.payload) // 2
                    if n > 0:
                        vals = struct.unpack("<%dh" % n, fr.payload[:n * 2])
                        s = 0
                        for v in vals:
                            s += v * v
                        rms = math.sqrt(s / n)
                        self.speaker_rms_sum += rms
                        self.speaker_rms_sq_sum += rms * rms
                        if rms > self.speaker_rms_max:
                            self.speaker_rms_max = rms
                        self.speaker_rms_n += 1
                        self.speaker_rms_tail.append(rms)
                        if len(self.speaker_rms_tail) > 25:
                            self.speaker_rms_tail.pop(0)
                elif fr.type == T_STATS:
                    self.remote_stats = fr.json()
                elif fr.type == T_CONTROL:
                    cmd = fr.json()
                    self.control_rx.append(cmd)
                    self.log("RX CONTROL %s" % json.dumps(cmd, ensure_ascii=False))
                elif fr.type == T_ERROR:
                    err = fr.json()
                    self.errors_rx.append(err)
                    self.log("RX ERROR %s" % json.dumps(err, ensure_ascii=False))
                elif fr.type == T_BYE:
                    self.log("RX BYE %s" % fr.payload.decode("utf-8", "replace"))
                    break
                elif fr.type == T_VIDEO_FRAME or fr.type == T_AUDIO_FRAME:
                    pass  # 模拟手机不接收视频/麦克风
        except Exception as e:  # noqa
            if not self.stop_evt.is_set():
                self.log("reader stopped: %s" % e)
            self.stop_evt.set()

    def heartbeat_loop(self):
        while not self.stop_evt.wait(2.0):
            # 10s 无任何帧判死
            if time.time() - self.last_rx_time > 10.0:
                self.log("watchdog: 10s no frame from peer, closing")
                self.stop_evt.set()
                return
            payload = struct.pack(">q", now_ms())
            self.send_frame(T_HEARTBEAT, CH_HEARTBEAT, payload)
            self.heartbeats_sent += 1

    def stats_loop(self):
        prev = dict(self._win)
        prev_t = time.time()
        while not self.stop_evt.wait(1.0):
            now = time.time()
            dt = max(0.001, now - prev_t)
            cur = dict(self._win)
            fps = (cur["v_frames"] - prev["v_frames"]) / dt
            vkbps = (cur["v_bytes"] - prev["v_bytes"]) * 8 / 1000.0 / dt
            mkbps = (cur["m_bytes"] - prev["m_bytes"]) * 8 / 1000.0 / dt
            skbps = (cur["s_bytes"] - prev["s_bytes"]) * 8 / 1000.0 / dt
            rtt = (sum(self.rtts[-5:]) / len(self.rtts[-5:])) if self.rtts else 0.0
            self.speaker_kbps_window = skbps
            stats = {
                "fps": round(fps, 2),
                "videoKbps": round(vkbps, 1),
                "audioKbps": round(mkbps, 1),
                "droppedVideo": 0,
                "droppedAudio": 0,
                "rttMs": round(rtt, 1),
                "mediaQueueMs": 0,
            }
            self.send_json(T_STATS, stats)
            self.log("STATS tx: fps=%.1f v=%.0fkbps mic=%.0fkbps | rx speaker=%.0fkbps (chunks=%d) rtt=%.1fms" %
                     (fps, vkbps, mkbps, skbps, self.speaker_chunks_rx, rtt))
            prev = cur
            prev_t = now

    # ------------------------------------------------------------ main run
    def run(self, host, port, pin):
        report = {
            "timestamp": time.strftime("%Y-%m-%d %H:%M:%S"),
            "target": "%s:%d" % (host, port),
            "parameters": {
                "seconds": self.args.seconds,
                "video": self.args.video,
                "mic": self.args.mic,
                "speaker": self.args.speaker,
                "width": self.args.width,
                "height": self.args.height,
                "fps": self.args.fps,
                "quality": self.args.quality,
                "mic_rate": self.args.mic_rate,
                "pin_provided": bool(pin),
            },
        }
        # 0. 预生成测试 JPEG（连接前完成，避免握手后出现无响应的准备窗口）
        if self.args.video:
            self.prepare_video()
        # 1. discovery
        if self.args.discover:
            found = self.discover()
            report["discovery"] = found
            if not found:
                self.log("discovery failed: no announce received")
            else:
                msg = found[0]["msg"]
                host = msg.get("ip") or host
                port = int(msg.get("tcpPort") or port)
                report["target"] = "%s:%d" % (host, port)
                self.log("discovery selected %s:%d" % (host, port))
        # 2. connect + handshake
        self.connect(host, port)
        t_conn = time.time()
        ack = self.handshake(pin)
        report["handshake"] = ack
        if not ack.get("ok"):
            report["ok"] = False
            report["reason"] = "handshake failed: %s" % ack.get("code")
            return report
        report["connect_ms"] = round((time.time() - t_conn) * 1000.0, 1)
        # 3. 握手成功：立即发送三通道 STREAM_STATE
        start_states = {
            "video": ("on" if self.args.video else "off", self.video_cfg),
            "microphone": ("on" if self.args.mic else "off", self.mic_cfg),
            "speaker": ("on" if self.args.speaker else "off", self.speaker_cfg),
        }
        for name, (st, cfg) in start_states.items():
            self.set_channel(name, st, cfg if st == "on" else None, reason="initial")
        # 4. threads
        threads = [
            threading.Thread(target=self.reader_loop, name="reader", daemon=True),
            threading.Thread(target=self.heartbeat_loop, name="heartbeat", daemon=True),
            threading.Thread(target=self.stats_loop, name="stats", daemon=True),
        ]
        if self.args.video:
            threads.append(threading.Thread(target=self.video_loop, name="video", daemon=True))
        if self.args.mic:
            threads.append(threading.Thread(target=self.mic_loop, name="mic", daemon=True))
        for t in threads:
            t.start()

        t_start = time.time()
        while time.time() - t_start < self.args.seconds and not self.stop_evt.is_set():
            time.sleep(0.2)
        elapsed = time.time() - t_start
        # 5. finish
        self.stop_evt.set()
        try:
            self.send_json(T_BYE, {"reason": "sim_test_done"})
        except Exception:
            pass
        time.sleep(0.3)
        try:
            if self.sock:
                self.sock.close()
        except Exception:
            pass

        rtts = self.rtts
        report.update({
            "elapsed_s": round(elapsed, 2),
            "tx_frames": self.tx_frames,
            "rx_frames": self.rx_frames,
            "tx_bytes": self.tx_bytes,
            "rx_bytes": self.rx_bytes,
            "video": {
                "frames_sent": self.video_frames_sent,
                "bytes_sent": self.video_bytes_sent,
                "avg_fps": round(self.video_frames_sent / elapsed, 2),
                "avg_kbps": round(self.video_bytes_sent * 8 / 1000.0 / elapsed, 1),
                "avg_frame_bytes": int(self.video_bytes_sent / self.video_frames_sent) if self.video_frames_sent else 0,
                "actual_config": self.channels["video"]["config"],
                "remote_state": self.remote_states.get("video"),
            },
            "microphone": {
                "chunks_sent": self.mic_chunks_sent,
                "bytes_sent": self.mic_bytes_sent,
                "avg_kbps": round(self.mic_bytes_sent * 8 / 1000.0 / elapsed, 1),
                "actual_config": self.channels["microphone"]["config"],
                "remote_state": self.remote_states.get("microphone"),
            },
            "speaker": {
                "chunks_rx": self.speaker_chunks_rx,
                "bytes_rx": self.speaker_bytes_rx,
                "avg_kbps": round(self.speaker_bytes_rx * 8 / 1000.0 / elapsed, 1),
                "pcm_rms_avg": round(self.speaker_rms_sum / self.speaker_rms_n, 1) if self.speaker_rms_n else 0.0,
                "pcm_rms_max": round(self.speaker_rms_max, 1),
                "pcm_rms_tail": round(sum(self.speaker_rms_tail) / len(self.speaker_rms_tail), 1) if self.speaker_rms_tail else 0.0,
                "remote_state": self.remote_states.get("speaker"),
            },
            "heartbeat": {
                "sent": self.heartbeats_sent,
                "acks": self.heartbeat_acks,
                "rtt_ms_min": min(rtts) if rtts else None,
                "rtt_ms_avg": round(sum(rtts) / len(rtts), 1) if rtts else None,
                "rtt_ms_max": max(rtts) if rtts else None,
            },
            "remote_stats_last": self.remote_stats,
            "control_rx": self.control_rx,
            "errors_rx": self.errors_rx,
            "logs": self.logs,
        })
        # 6. 判定
        checks = {}
        checks["handshake_ok"] = bool(ack.get("ok"))
        checks["heartbeat_ack"] = self.heartbeat_acks > 0
        if self.args.video:
            checks["video_sent"] = self.video_frames_sent > 0
            checks["video_remote_on"] = (self.remote_states.get("video", {}).get("state") == "on")
        if self.args.mic:
            checks["mic_sent"] = self.mic_chunks_sent > 0
            checks["mic_remote_on"] = (self.remote_states.get("microphone", {}).get("state") == "on")
        if self.args.speaker:
            checks["speaker_rx"] = self.speaker_chunks_rx > 0
            checks["speaker_remote_on"] = (self.remote_states.get("speaker", {}).get("state") == "on")
        if self.args.expect_no_speaker:
            checks["speaker_rx_absent"] = self.speaker_chunks_rx == 0
        report["checks"] = checks
        report["ok"] = all(checks.values())
        return report


def main():
    ap = argparse.ArgumentParser(description="PhoneBridge simulated Android client (PBCP v1)")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=47811)
    ap.add_argument("--pin", default="")
    ap.add_argument("--seconds", type=float, default=10.0)
    ap.add_argument("--discover", action="store_true", help="先用 UDP 47810 发现服务端")
    ap.add_argument("--video", action="store_true", help="开启视频发送")
    ap.add_argument("--mic", action="store_true", help="开启麦克风发送")
    ap.add_argument("--speaker", action="store_true", help="请求电脑回传系统声音")
    ap.add_argument("--expect-no-speaker", action="store_true")
    ap.add_argument("--width", type=int, default=1280)
    ap.add_argument("--height", type=int, default=720)
    ap.add_argument("--fps", type=int, default=30)
    ap.add_argument("--quality", type=int, default=70)
    ap.add_argument("--mic-rate", type=int, default=44100)
    ap.add_argument("--out", default="")
    args = ap.parse_args()

    sim = SimPhone(args)
    try:
        report = sim.run(args.host, args.port, args.pin)
    except Exception as e:  # noqa
        report = {"ok": False, "error": "%s: %s" % (type(e).__name__, e), "logs": sim.logs}
    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as f:
            f.write(text)
        print("report written: %s" % args.out)
    print("RESULT: %s" % ("PASS" if report.get("ok") else "FAIL"))
    if not report.get("ok"):
        print(json.dumps({k: report.get(k) for k in ("reason", "error", "checks") if report.get(k)}, ensure_ascii=False))
    sys.exit(0 if report.get("ok") else 1)


if __name__ == "__main__":
    main()
