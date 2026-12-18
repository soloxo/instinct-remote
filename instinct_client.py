#!/usr/bin/env python3
"""
Instinct Remote - Python 3 Desktop Client
Uses only the Python standard library plus paho-mqtt.
"""

import argparse
import base64
import hashlib
import json
import os
import queue
import ssl
import struct
import sys
import threading
import uuid
import paho.mqtt.client as mqtt

BROKER_HOST = "broker.hivemq.com"
BROKER_PORT = 8883

# ---------------------------------------------------------------------------
# Pure-Python AES-256-GCM (NIST FIPS 197 + NIST SP 800-38D)
# ---------------------------------------------------------------------------

_SBOX = (
    0x63, 0x7C, 0x77, 0x7B, 0xF2, 0x6B, 0x6F, 0xC5, 0x30, 0x01, 0x67, 0x2B, 0xFE, 0xD7, 0xAB, 0x76,
    0xCA, 0x82, 0xC9, 0x7D, 0xFA, 0x59, 0x47, 0xF0, 0xAD, 0xD4, 0xA2, 0xAF, 0x9C, 0xA4, 0x72, 0xC0,
    0xB7, 0xFD, 0x93, 0x26, 0x36, 0x3F, 0xF7, 0xCC, 0x34, 0xA5, 0xE5, 0xF1, 0x71, 0xD8, 0x31, 0x15,
    0x04, 0xC7, 0x23, 0xC3, 0x18, 0x96, 0x05, 0x9A, 0x07, 0x12, 0x80, 0xE2, 0xEB, 0x27, 0xB2, 0x75,
    0x09, 0x83, 0x2C, 0x1A, 0x1B, 0x6E, 0x5A, 0xA0, 0x52, 0x3B, 0xD6, 0xB3, 0x29, 0xE3, 0x2F, 0x84,
    0x53, 0xD1, 0x00, 0xED, 0x20, 0xFC, 0xB1, 0x5B, 0x6A, 0xCB, 0xBE, 0x39, 0x4A, 0x4C, 0x58, 0xCF,
    0xD0, 0xEF, 0xAA, 0xFB, 0x43, 0x4D, 0x33, 0x85, 0x45, 0xF9, 0x02, 0x7F, 0x50, 0x3C, 0x9F, 0xA8,
    0x51, 0xA3, 0x40, 0x8F, 0x92, 0x9D, 0x38, 0xF5, 0xBC, 0xB6, 0xDA, 0x21, 0x10, 0xFF, 0xF3, 0xD2,
    0xCD, 0x0C, 0x13, 0xEC, 0x5F, 0x97, 0x44, 0x17, 0xC4, 0xA7, 0x7E, 0x3D, 0x64, 0x5D, 0x19, 0x73,
    0x60, 0x81, 0x4F, 0xDC, 0x22, 0x2A, 0x90, 0x88, 0x46, 0xEE, 0xB8, 0x14, 0xDE, 0x5E, 0x0B, 0xDB,
    0xE0, 0x32, 0x3A, 0x0A, 0x49, 0x06, 0x24, 0x5C, 0xC2, 0xD3, 0xAC, 0x62, 0x91, 0x95, 0xE4, 0x79,
    0xE7, 0xC8, 0x37, 0x6D, 0x8D, 0xD5, 0x4E, 0xA9, 0x6C, 0x56, 0xF4, 0xEA, 0x65, 0x7A, 0xAE, 0x08,
    0xBA, 0x78, 0x25, 0x2E, 0x1C, 0xA6, 0xB4, 0xC6, 0xE8, 0xDD, 0x74, 0x1F, 0x4B, 0xBD, 0x8B, 0x8A,
    0x70, 0x3E, 0xB5, 0x66, 0x48, 0x03, 0xF6, 0x0E, 0x61, 0x35, 0x57, 0xB9, 0x86, 0xC1, 0x1D, 0x9E,
    0xE1, 0xF8, 0x98, 0x11, 0x69, 0xD9, 0x8E, 0x94, 0x9B, 0x1E, 0x87, 0xE9, 0xCE, 0x55, 0x28, 0xDF,
    0x8C, 0xA1, 0x89, 0x0D, 0xBF, 0xE6, 0x42, 0x68, 0x41, 0x99, 0x2D, 0x0F, 0xB0, 0x54, 0xBB, 0x16,
)

_RCON = (0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40)


def _xtime(a: int) -> int:
    return ((a << 1) ^ 0x1B) & 0xFF if (a & 0x80) else (a << 1) & 0xFF


def _build_t_tables():
    te0, te1, te2, te3 = [], [], [], []
    for i in range(256):
        s = _SBOX[i]
        s2 = _xtime(s)
        s3 = s2 ^ s
        w0 = (s2 << 24) | (s << 16) | (s << 8) | s3
        te0.append(w0)
        te1.append(((w0 >> 8) | (w0 << 24)) & 0xFFFFFFFF)
        te2.append(((w0 >> 16) | (w0 << 16)) & 0xFFFFFFFF)
        te3.append(((w0 >> 24) | (w0 << 8)) & 0xFFFFFFFF)
    return tuple(te0), tuple(te1), tuple(te2), tuple(te3)


_TE0, _TE1, _TE2, _TE3 = _build_t_tables()


class _AES256:
    def __init__(self, key: bytes):
        if len(key) != 32:
            raise ValueError("AES-256 requires a 32-byte key")
        rk = list(struct.unpack(">8I", key))
        for i in range(8, 60):
            temp = rk[i - 1]
            if i % 8 == 0:
                temp = (
                    (_SBOX[(temp >> 16) & 0xFF] << 24)
                    | (_SBOX[(temp >> 8) & 0xFF] << 16)
                    | (_SBOX[temp & 0xFF] << 8)
                    | _SBOX[(temp >> 24) & 0xFF]
                ) ^ (_RCON[(i // 8) - 1] << 24)
            elif i % 8 == 4:
                temp = (
                    (_SBOX[(temp >> 24) & 0xFF] << 24)
                    | (_SBOX[(temp >> 16) & 0xFF] << 16)
                    | (_SBOX[(temp >> 8) & 0xFF] << 8)
                    | _SBOX[temp & 0xFF]
                )
            rk.append(rk[i - 8] ^ temp)
        self.rk = rk

    def encrypt_block(self, block: bytes) -> bytes:
        rk = self.rk
        s0, s1, s2, s3 = struct.unpack(">4I", block)
        s0 ^= rk[0]
        s1 ^= rk[1]
        s2 ^= rk[2]
        s3 ^= rk[3]

        te0, te1, te2, te3 = _TE0, _TE1, _TE2, _TE3
        for r in range(1, 14):
            base = r * 4
            t0 = te0[s0 >> 24] ^ te1[(s1 >> 16) & 0xFF] ^ te2[(s2 >> 8) & 0xFF] ^ te3[s3 & 0xFF] ^ rk[base]
            t1 = te0[s1 >> 24] ^ te1[(s2 >> 16) & 0xFF] ^ te2[(s3 >> 8) & 0xFF] ^ te3[s0 & 0xFF] ^ rk[base + 1]
            t2 = te0[s2 >> 24] ^ te1[(s3 >> 16) & 0xFF] ^ te2[(s0 >> 8) & 0xFF] ^ te3[s1 & 0xFF] ^ rk[base + 2]
            t3 = te0[s3 >> 24] ^ te1[(s0 >> 16) & 0xFF] ^ te2[(s1 >> 8) & 0xFF] ^ te3[s2 & 0xFF] ^ rk[base + 3]
            s0, s1, s2, s3 = t0, t1, t2, t3

        sbox = _SBOX
        base = 56
        o0 = ((sbox[s0 >> 24] << 24) | (sbox[(s1 >> 16) & 0xFF] << 16) | (sbox[(s2 >> 8) & 0xFF] << 8) | sbox[s3 & 0xFF]) ^ rk[base]
        o1 = ((sbox[s1 >> 24] << 24) | (sbox[(s2 >> 16) & 0xFF] << 16) | (sbox[(s3 >> 8) & 0xFF] << 8) | sbox[s0 & 0xFF]) ^ rk[base + 1]
        o2 = ((sbox[s2 >> 24] << 24) | (sbox[(s3 >> 16) & 0xFF] << 16) | (sbox[(s0 >> 8) & 0xFF] << 8) | sbox[s1 & 0xFF]) ^ rk[base + 2]
        o3 = ((sbox[s3 >> 24] << 24) | (sbox[(s0 >> 16) & 0xFF] << 16) | (sbox[(s1 >> 8) & 0xFF] << 8) | sbox[s2 & 0xFF]) ^ rk[base + 3]
        return struct.pack(">4I", o0, o1, o2, o3)


def _gf_mul(x: int, y: int) -> int:
    z = 0
    v = y
    for i in range(127, -1, -1):
        if (x >> i) & 1:
            z ^= v
        if v & 1:
            v = (v >> 1) ^ (0xE1 << 120)
        else:
            v >>= 1
    return z


class _AES256GCM:
    def __init__(self, key: bytes):
        self.aes = _AES256(key)
        self.h = int.from_bytes(self.aes.encrypt_block(b"\x00" * 16), "big")
        # Precompute 4-bit Shoup table for fast GHASH
        self.table = [0] * 16
        self.table[8] = self.h
        h = self.h
        for i in (4, 2, 1):
            if h & 1:
                h = (h >> 1) ^ (0xE1 << 120)
            else:
                h >>= 1
            self.table[i] = h
        for i in (2, 4, 8):
            for j in range(1, i):
                self.table[i + j] = self.table[i] ^ self.table[j]

    def _ghash_mul(self, x: int) -> int:
        # Multiply x by H in GF(2^128) using 4-bit table
        z = 0
        # Precompute R table for 4-bit reduction
        for shift in range(0, 128, 4):
            nibble = (x >> shift) & 0xF
            # Shift z right by 4 with reduction
            rem = z & 0xF
            z >>= 4
            # Reduction polynomial 0xE100...000
            for bit in range(4):
                if (rem >> bit) & 1:
                    z ^= (0xE1 << (120 - 3 + bit))
            z ^= self.table[nibble]
        return z

    def _ghash(self, data: bytes) -> bytes:
        # Fallback-safe exact GHASH over 16-byte blocks
        y = 0
        h = self.h
        for off in range(0, len(data), 16):
            blk = data[off:off + 16]
            if len(blk) < 16:
                blk = blk + b"\x00" * (16 - len(blk))
            y ^= int.from_bytes(blk, "big")
            y = _gf_mul(y, h)
        # Length block: len(AAD)=0 bits, len(C)=len(data)*8 bits
        len_block = struct.pack(">QQ", 0, len(data) * 8)
        y ^= int.from_bytes(len_block, "big")
        y = _gf_mul(y, h)
        return y.to_bytes(16, "big")

    def _gctr(self, j0: bytes, data: bytes) -> bytes:
        prefix = j0[:12]
        counter = int.from_bytes(j0[12:], "big")
        out = bytearray(len(data))
        enc_block = self.aes.encrypt_block
        for off in range(0, len(data), 16):
            counter = (counter + 1) & 0xFFFFFFFF
            cb = prefix + counter.to_bytes(4, "big")
            ks = enc_block(cb)
            chunk = data[off:off + 16]
            for i in range(len(chunk)):
                out[off + i] = chunk[i] ^ ks[i]
        return bytes(out)

    def encrypt(self, plaintext: bytes) -> str:
        nonce = os.urandom(12)
        j0 = nonce + b"\x00\x00\x00\x01"
        ciphertext = self._gctr(j0, plaintext)
        s = self._ghash(ciphertext)
        e_j0 = self.aes.encrypt_block(j0)
        tag = bytes(a ^ b for a, b in zip(s, e_j0))
        return base64.b64encode(nonce + ciphertext + tag).decode("ascii")

    def decrypt(self, b64_payload: str) -> bytes:
        raw = base64.b64decode(b64_payload.strip())
        if len(raw) < 28:
            raise ValueError(f"Payload too short ({len(raw)} bytes)")
        nonce = raw[:12]
        ciphertext = raw[12:-16]
        tag = raw[-16:]

        j0 = nonce + b"\x00\x00\x00\x01"
        s = self._ghash(ciphertext)
        e_j0 = self.aes.encrypt_block(j0)
        expected_tag = bytes(a ^ b for a, b in zip(s, e_j0))

        # Constant-time tag comparison
        diff = 0
        for a, b in zip(tag, expected_tag):
            diff |= a ^ b
        if diff != 0:
            raise ValueError("AES-GCM authentication failed (bad tag or wrong secret)")

        return self._gctr(j0, ciphertext)


# ---------------------------------------------------------------------------
# Instinct Remote Client
# ---------------------------------------------------------------------------

class InstinctClient:
    def __init__(self, device_id: str, secret: str, broker: str = BROKER_HOST, port: int = BROKER_PORT):
        self.device_id = device_id.strip()
        key = hashlib.sha256(secret.encode("utf-8")).digest()
        self.crypto = _AES256GCM(key)
        self.cmd_topic = f"instinct/{self.device_id}/cmd"
        self.res_topic = f"instinct/{self.device_id}/res"
        self.broker = broker
        self.port = port

        self._lock = threading.Lock()
        self._pending: dict[str, queue.Queue] = {}
        self._connected_event = threading.Event()
        self._subscribed_event = threading.Event()

        client_id = f"ir-{uuid.uuid4().hex[:12]}"
        if hasattr(mqtt, "CallbackAPIVersion"):
            self.client = mqtt.Client(
                callback_api_version=mqtt.CallbackAPIVersion.VERSION2,
                client_id=client_id,
                clean_session=True,
                protocol=mqtt.MQTTv311,
            )
        else:
            self.client = mqtt.Client(
                client_id=client_id,
                clean_session=True,
                protocol=mqtt.MQTTv311,
            )

        self.client.tls_set(cert_reqs=ssl.CERT_REQUIRED)
        self.client.on_connect = self._on_connect
        self.client.on_subscribe = self._on_subscribe
        self.client.on_message = self._on_message

    def _on_connect(self, client, userdata, flags, rc, properties=None):
        if rc == 0:
            self._connected_event.set()
            client.subscribe(self.res_topic, qos=1)
        else:
            raise RuntimeError(f"MQTT connect failed with rc={rc}")

    def _on_subscribe(self, client, userdata, mid, granted_qos, properties=None):
        self._subscribed_event.set()

    def _on_message(self, client, userdata, msg):
        try:
            plaintext = self.crypto.decrypt(msg.payload.decode("utf-8"))
            resp = json.loads(plaintext.decode("utf-8"))
        except Exception as exc:
            print(f"[warn] Dropped unauthenticated/invalid response: {exc}", file=sys.stderr)
            return

        if "event" in resp:
            if self.event_callback is not None:
                try:
                    self.event_callback(resp)
                except Exception as exc:
                    print(f"[warn] Event callback error: {exc}", file=sys.stderr)
            return

        req_id = resp.get("id")
        with self._lock:
            q = self._pending.get(req_id)
        if q is not None:
            q.put(resp)

    def connect(self, timeout: float = 10.0):
        self.client.connect(self.broker, self.port, keepalive=30)
        self.client.loop_start()
        if not self._connected_event.wait(timeout):
            self.close()
            raise TimeoutError("Timed out connecting to MQTT broker")
        if not self._subscribed_event.wait(timeout):
            self.close()
            raise TimeoutError("Timed out subscribing to response topic")

    def close(self):
        try:
            self.client.disconnect()
        except Exception:
            pass
        try:
            self.client.loop_stop()
        except Exception:
            pass

    def __enter__(self):
        self.connect()
        return self

    def __exit__(self, exc_type, exc_val, exc_tb):
        self.close()

    def _send_command(self, op: str, params: dict | None = None, timeout: float = 15.0) -> dict:
        req_id = str(uuid.uuid4())
        payload = {"id": req_id, "op": op}
        if params:
            payload.update(params)

        q: queue.Queue = queue.Queue(maxsize=1)
        with self._lock:
            self._pending[req_id] = q

        try:
            encrypted = self.crypto.encrypt(json.dumps(payload).encode("utf-8"))
            info = self.client.publish(self.cmd_topic, encrypted, qos=1)
            info.wait_for_publish(timeout=10.0)
            resp = q.get(timeout=timeout)
        except queue.Empty:
            raise TimeoutError(f"Timed out waiting for response to '{op}' (id={req_id})")
        finally:
            with self._lock:
                self._pending.pop(req_id, None)

        if not resp.get("ok", False):
            raise RuntimeError(resp.get("error") or f"Command '{op}' failed")
        return resp.get("data", {})

    # --- Base ops ---
    def ping(self) -> dict:
        return self._send_command("ping")

    def screenshot(self, path: str) -> tuple[int, int, str]:
        data = self._send_command("screenshot", timeout=15.0)
        width = int(data["width"])
        height = int(data["height"])
        if "png" in data:
            raw = base64.b64decode(data["png"])
        elif "jpeg" in data:
            raw = base64.b64decode(data["jpeg"])
        else:
            raise RuntimeError("Screenshot response missing 'png' or 'jpeg' payload")
        with open(path, "wb") as f:
            f.write(raw)
        print(f"Saved screenshot to {path} ({width}x{height}, {len(raw)} bytes)")
        return width, height, path

    def tap(self, x: int, y: int) -> dict:
        return self._send_command("tap", {"x": int(x), "y": int(y)})

    def swipe(self, x1: int, y1: int, x2: int, y2: int, ms: int = 300) -> dict:
        return self._send_command(
            "swipe",
            {"x1": int(x1), "y1": int(y1), "x2": int(x2), "y2": int(y2), "ms": int(ms)},
        )

    def text(self, s: str) -> dict:
        return self._send_command("text", {"s": s})

    def key(self, name: str) -> dict:
        return self._send_command("key", {"name": name})

    def launch(self, pkg: str) -> dict:
        return self._send_command("launch", {"package": pkg})

    def apps(self) -> list[dict]:
        data = self._send_command("apps")
        return data.get("apps", [])

    def pull(self, path: str, dest: str) -> str:
        data = self._send_command("file_pull", {"path": path}, timeout=20.0)
        raw = base64.b64decode(data["base64"])
        with open(dest, "wb") as f:
            f.write(raw)
        return dest

    def push(self, src: str, path: str) -> dict:
        with open(src, "rb") as f:
            b64 = base64.b64encode(f.read()).decode("ascii")
        return self._send_command("file_push", {"path": path, "base64": b64}, timeout=20.0)

    def shell(self, cmd: str) -> dict:
        return self._send_command("shell", {"cmd": cmd}, timeout=35.0)

    # --- v2 ops ---
    def dump_ui(self) -> dict:
        return self._send_command("dump_ui")

    def tap_text(self, text: str) -> dict:
        return self._send_command("tap_text", {"text": text})

    def set_text_by_label(self, label: str, value: str) -> dict:
        return self._send_command("set_text_by_label", {"label": label, "value": value})

    def audio_record(self, seconds: float, out_path: str | None = None) -> dict:
        data = self._send_command("audio_record", {"seconds": float(seconds)}, timeout=seconds + 15.0)
        if out_path:
            with open(out_path, "wb") as f:
                f.write(base64.b64decode(data["audio"]))
        return data

    def audio_play(self, wav_path: str) -> dict:
        with open(wav_path, "rb") as f:
            b64 = base64.b64encode(f.read()).decode("ascii")
        return self._send_command("audio_play", {"base64": b64, "format": "wav"}, timeout=70.0)

    def live_start(self) -> dict:
        return self._send_command("live_start")

    def live_stop(self) -> dict:
        return self._send_command("live_stop")

    def live_mute(self, muted: bool = True) -> dict:
        return self._send_command("live_mute", {"muted": bool(muted)})

    def macro_list(self) -> dict:
        return self._send_command("macro_list")

    def macro_save(self, macro: dict) -> dict:
        return self._send_command("macro_save", {"macro": macro})

    def macro_run(self, name: str, params: dict | None = None) -> dict:
        return self._send_command("macro_run", {"name": name, "params": params or {}}, timeout=125.0)

    def macro_delete(self, name: str) -> dict:
        return self._send_command("macro_delete", {"name": name})

    def stream_start(self, fps: float = 2.0, max_width: int = 720, quality: int = 60) -> dict:
        return self._send_command("stream_start", {"fps": fps, "maxWidth": max_width, "quality": quality})

    def stream_stop(self) -> dict:
        return self._send_command("stream_stop")

    def notifications_since(self, ts: int = 0) -> dict:
        return self._send_command("notifications_since", {"ts": int(ts)})

    def clipboard_get(self) -> dict:
        return self._send_command("clipboard_get")

    def clipboard_set(self, text: str) -> dict:
        return self._send_command("clipboard_set", {"text": text})

    def screen_record_start(self) -> dict:
        return self._send_command("screen_record_start")

    def screen_record_stop(self) -> dict:
        return self._send_command("screen_record_stop")

    def watchdog_get(self) -> dict:
        return self._send_command("watchdog_get")

    def watchdog_set(self, timeout_sec: int) -> dict:
        return self._send_command("watchdog_set", {"timeoutSec": int(timeout_sec)})

    def ocr(self, max_width: int = 1080) -> dict:
        return self._send_command("ocr", {"maxWidth": int(max_width)}, timeout=20.0)

    def tap_ocr_text(self, text: str) -> dict:
        return self._send_command("tap_ocr_text", {"text": text}, timeout=20.0)

    def request_approval(self, summary: str, action: dict, timeout_sec: int = 30) -> dict:
        return self._send_command(
            "request_approval",
            {"summary": summary, "action": action, "timeoutSec": int(timeout_sec)},
            timeout=timeout_sec + 45.0,
        )

    # --- v2.2 ops ---
    def open_url(self, url: str) -> dict:
        return self._send_command("open_url", {"url": url})

    def is_foreground(self, package: str) -> dict:
        return self._send_command("is_foreground", {"package": package})

    def back_until(self, text: str, max_backs: int = 5) -> dict:
        return self._send_command("back_until", {"text": text, "maxBacks": int(max_backs)}, timeout=25.0)

    def dump_clickable(self) -> dict:
        return self._send_command("dump_clickable")

    def tap_node(self, node_id: str) -> dict:
        return self._send_command("tap_node", {"id": node_id})

    def set_text_on_node(self, node_id: str, value: str) -> dict:
        return self._send_command("set_text_on_node", {"id": node_id, "value": value})

    def wait_for_idle(self, quiet_ms: int = 300, max_ms: int = 3000) -> dict:
        return self._send_command("wait_for_idle", {"quietMs": int(quiet_ms), "maxMs": int(max_ms)}, timeout=20.0)

    def scroll_to_text(self, text: str, max_swipes: int = 8, direction: str = "down", tap: bool = False) -> dict:
        return self._send_command(
            "scroll_to_text",
            {"text": text, "maxSwipes": int(max_swipes), "direction": direction, "tap": bool(tap)},
            timeout=25.0,
        )

    def scroll_by(self, direction: str = "down", amount: float = 0.5) -> dict:
        return self._send_command("scroll_by", {"direction": direction, "amount": float(amount)})

    def long_press(self, x: int, y: int, ms: int = 600) -> dict:
        return self._send_command("long_press", {"x": int(x), "y": int(y), "ms": int(ms)})

    def long_press_text(self, text: str, ms: int = 600) -> dict:
        return self._send_command("long_press_text", {"text": text, "ms": int(ms)})

    def drag(self, x1: int, y1: int, x2: int, y2: int, ms: int = 500) -> dict:
        return self._send_command("drag", {"x1": int(x1), "y1": int(y1), "x2": int(x2), "y2": int(y2), "ms": int(ms)})

    def wake_screen(self) -> dict:
        return self._send_command("wake_screen")

    def keep_screen_on(self, enabled: bool) -> dict:
        return self._send_command("keep_screen_on", {"enabled": bool(enabled)})

    def start_recording(self, name: str = "recorded_macro") -> dict:
        return self._send_command("start_recording", {"name": name})

    def stop_recording(self, name: str = "") -> dict:
        params = {"name": name} if name else {}
        return self._send_command("stop_recording", params)

    def chat_send(self, text: str) -> dict:
        return self._send_command("chat_send", {"text": text})

    def chat_history(self, limit: int = 50) -> dict:
        return self._send_command("chat_history", {"limit": int(limit)})


def main():
    parser = argparse.ArgumentParser(description="Instinct Remote Desktop Client")
    parser.add_argument("--device-id", required=True, help="16-hex-char Device ID")
    parser.add_argument("--secret", required=True, help="32-char shared secret")
    parser.add_argument("--host", default=BROKER_HOST, help=f"MQTT broker host (default: {BROKER_HOST})")
    parser.add_argument("--port", type=int, default=BROKER_PORT, help=f"MQTT broker TLS port (default: {BROKER_PORT})")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("ping")

    p_shot = sub.add_parser("screenshot")
    p_shot.add_argument("out", help="Output image file path")

    p_tap = sub.add_parser("tap")
    p_tap.add_argument("x", type=int)
    p_tap.add_argument("y", type=int)

    p_swipe = sub.add_parser("swipe")
    p_swipe.add_argument("x1", type=int)
    p_swipe.add_argument("y1", type=int)
    p_swipe.add_argument("x2", type=int)
    p_swipe.add_argument("y2", type=int)
    p_swipe.add_argument("ms", type=int, nargs="?", default=300)

    p_text = sub.add_parser("text")
    p_text.add_argument("s")

    p_key = sub.add_parser("key")
    p_key.add_argument("name", choices=["back", "home", "recents", "enter", "delete"])

    p_launch = sub.add_parser("launch")
    p_launch.add_argument("package")

    sub.add_parser("apps")

    p_pull = sub.add_parser("pull")
    p_pull.add_argument("path")
    p_pull.add_argument("dest")

    p_push = sub.add_parser("push")
    p_push.add_argument("src")
    p_push.add_argument("path")

    p_shell = sub.add_parser("shell")
    p_shell.add_argument("cmd")

    sub.add_parser("dump_ui")

    p_tt = sub.add_parser("tap_text")
    p_tt.add_argument("text")

    p_stl = sub.add_parser("set_text_by_label")
    p_stl.add_argument("label")
    p_stl.add_argument("value")

    p_ar = sub.add_parser("audio_record")
    p_ar.add_argument("seconds", type=float)
    p_ar.add_argument("out", help="Output WAV path")

    p_ap = sub.add_parser("audio_play")
    p_ap.add_argument("wav", help="Input WAV path")

    sub.add_parser("live_start")
    sub.add_parser("live_stop")
    p_lm = sub.add_parser("live_mute")
    p_lm.add_argument("muted", choices=["true", "false"])

    sub.add_parser("macro_list")
    p_mr = sub.add_parser("macro_run")
    p_mr.add_argument("name")
    p_mr.add_argument("--params", default="{}", help="JSON object of macro params")
    p_md = sub.add_parser("macro_delete")
    p_md.add_argument("name")

    p_ss = sub.add_parser("stream_start")
    p_ss.add_argument("--fps", type=float, default=2.0)
    p_ss.add_argument("--max-width", type=int, default=720)
    p_ss.add_argument("--quality", type=int, default=60)
    sub.add_parser("stream_stop")

    p_ns = sub.add_parser("notifications_since")
    p_ns.add_argument("ts", type=int, nargs="?", default=0)

    sub.add_parser("clipboard_get")
    p_cs = sub.add_parser("clipboard_set")
    p_cs.add_argument("text")

    sub.add_parser("screen_record_start")
    sub.add_parser("screen_record_stop")

    sub.add_parser("watchdog_get")
    p_ws = sub.add_parser("watchdog_set")
    p_ws.add_argument("timeout_sec", type=int)

    p_ocr = sub.add_parser("ocr")
    p_ocr.add_argument("--max-width", type=int, default=1080)
    p_toc = sub.add_parser("tap_ocr_text")
    p_toc.add_argument("text")

    p_ra = sub.add_parser("request_approval")
    p_ra.add_argument("summary")
    p_ra.add_argument("action_json", help="JSON object for the action to execute on approval")
    p_ra.add_argument("--timeout-sec", type=int, default=30)

    # v2.2 CLI subcommands
    p_ou = sub.add_parser("open_url")
    p_ou.add_argument("url")

    p_fg = sub.add_parser("is_foreground")
    p_fg.add_argument("package")

    p_bu = sub.add_parser("back_until")
    p_bu.add_argument("text")
    p_bu.add_argument("--max-backs", type=int, default=5)

    sub.add_parser("dump_clickable")

    p_tn = sub.add_parser("tap_node")
    p_tn.add_argument("id")

    p_sn = sub.add_parser("set_text_on_node")
    p_sn.add_argument("id")
    p_sn.add_argument("value")

    p_wi = sub.add_parser("wait_for_idle")
    p_wi.add_argument("--quiet-ms", type=int, default=300)
    p_wi.add_argument("--max-ms", type=int, default=3000)

    p_st = sub.add_parser("scroll_to_text")
    p_st.add_argument("text")
    p_st.add_argument("--max-swipes", type=int, default=8)
    p_st.add_argument("--direction", default="down")
    p_st.add_argument("--tap", action="store_true")

    p_sb = sub.add_parser("scroll_by")
    p_sb.add_argument("--direction", default="down")
    p_sb.add_argument("--amount", type=float, default=0.5)

    p_lp = sub.add_parser("long_press")
    p_lp.add_argument("x", type=int)
    p_lp.add_argument("y", type=int)
    p_lp.add_argument("--ms", type=int, default=600)

    p_lpt = sub.add_parser("long_press_text")
    p_lpt.add_argument("text")
    p_lpt.add_argument("--ms", type=int, default=600)

    p_dr = sub.add_parser("drag")
    p_dr.add_argument("x1", type=int)
    p_dr.add_argument("y1", type=int)
    p_dr.add_argument("x2", type=int)
    p_dr.add_argument("y2", type=int)
    p_dr.add_argument("--ms", type=int, default=500)

    sub.add_parser("wake_screen")

    p_ks = sub.add_parser("keep_screen_on")
    p_ks.add_argument("enabled", choices=["true", "false"])

    p_sr = sub.add_parser("start_recording")
    p_sr.add_argument("--name", default="recorded_macro")

    p_str = sub.add_parser("stop_recording")
    p_str.add_argument("--name", default="")

    p_ch = sub.add_parser("chat_send")
    p_ch.add_argument("text")

    p_chh = sub.add_parser("chat_history")
    p_chh.add_argument("--limit", type=int, default=50)

    args = parser.parse_args()

    with InstinctClient(args.device_id, args.secret, broker=args.host, port=args.port) as client:
        if args.command == "ping":
            print(json.dumps(client.ping(), indent=2))
        elif args.command == "screenshot":
            client.screenshot(args.out)
        elif args.command == "tap":
            print(json.dumps(client.tap(args.x, args.y), indent=2))
        elif args.command == "swipe":
            print(json.dumps(client.swipe(args.x1, args.y1, args.x2, args.y2, args.ms), indent=2))
        elif args.command == "text":
            print(json.dumps(client.text(args.s), indent=2))
        elif args.command == "key":
            print(json.dumps(client.key(args.name), indent=2))
        elif args.command == "launch":
            print(json.dumps(client.launch(args.package), indent=2))
        elif args.command == "apps":
            print(json.dumps(client.apps(), indent=2))
        elif args.command == "pull":
            dest = client.pull(args.path, args.dest)
            print(f"Pulled {args.path} -> {dest}")
        elif args.command == "push":
            print(json.dumps(client.push(args.src, args.path), indent=2))
        elif args.command == "shell":
            res = client.shell(args.cmd)
            if res.get("stdout"):
                print(res["stdout"], end="")
            if res.get("stderr"):
                print(res["stderr"], end="", file=sys.stderr)
            sys.exit(res.get("exitCode", 0))
        elif args.command == "dump_ui":
            print(json.dumps(client.dump_ui(), indent=2))
        elif args.command == "tap_text":
            print(json.dumps(client.tap_text(args.text), indent=2))
        elif args.command == "set_text_by_label":
            print(json.dumps(client.set_text_by_label(args.label, args.value), indent=2))
        elif args.command == "audio_record":
            res = client.audio_record(args.seconds, args.out)
            print(f"Saved WAV to {args.out} ({res['seconds']:.2f}s, {res['bytes']} bytes)")
        elif args.command == "audio_play":
            print(json.dumps(client.audio_play(args.wav), indent=2))
        elif args.command == "live_start":
            print(json.dumps(client.live_start(), indent=2))
        elif args.command == "live_stop":
            print(json.dumps(client.live_stop(), indent=2))
        elif args.command == "live_mute":
            print(json.dumps(client.live_mute(args.muted == "true"), indent=2))
        elif args.command == "macro_list":
            print(json.dumps(client.macro_list(), indent=2))
        elif args.command == "macro_run":
            print(json.dumps(client.macro_run(args.name, json.loads(args.params)), indent=2))
        elif args.command == "macro_delete":
            print(json.dumps(client.macro_delete(args.name), indent=2))
        elif args.command == "stream_start":
            print(json.dumps(client.stream_start(args.fps, args.max_width, args.quality), indent=2))
        elif args.command == "stream_stop":
            print(json.dumps(client.stream_stop(), indent=2))
        elif args.command == "notifications_since":
            print(json.dumps(client.notifications_since(args.ts), indent=2))
        elif args.command == "clipboard_get":
            print(json.dumps(client.clipboard_get(), indent=2))
        elif args.command == "clipboard_set":
            print(json.dumps(client.clipboard_set(args.text), indent=2))
        elif args.command == "screen_record_start":
            print(json.dumps(client.screen_record_start(), indent=2))
        elif args.command == "screen_record_stop":
            print(json.dumps(client.screen_record_stop(), indent=2))
        elif args.command == "watchdog_get":
            print(json.dumps(client.watchdog_get(), indent=2))
        elif args.command == "watchdog_set":
            print(json.dumps(client.watchdog_set(args.timeout_sec), indent=2))
        elif args.command == "ocr":
            print(json.dumps(client.ocr(args.max_width), indent=2))
        elif args.command == "tap_ocr_text":
            print(json.dumps(client.tap_ocr_text(args.text), indent=2))
        elif args.command == "request_approval":
            print(json.dumps(client.request_approval(args.summary, json.loads(args.action_json), args.timeout_sec), indent=2))
        elif args.command == "open_url":
            print(json.dumps(client.open_url(args.url), indent=2))
        elif args.command == "is_foreground":
            print(json.dumps(client.is_foreground(args.package), indent=2))
        elif args.command == "back_until":
            print(json.dumps(client.back_until(args.text, args.max_backs), indent=2))
        elif args.command == "dump_clickable":
            print(json.dumps(client.dump_clickable(), indent=2))
        elif args.command == "tap_node":
            print(json.dumps(client.tap_node(args.id), indent=2))
        elif args.command == "set_text_on_node":
            print(json.dumps(client.set_text_on_node(args.id, args.value), indent=2))
        elif args.command == "wait_for_idle":
            print(json.dumps(client.wait_for_idle(args.quiet_ms, args.max_ms), indent=2))
        elif args.command == "scroll_to_text":
            print(json.dumps(client.scroll_to_text(args.text, args.max_swipes, args.direction, args.tap), indent=2))
        elif args.command == "scroll_by":
            print(json.dumps(client.scroll_by(args.direction, args.amount), indent=2))
        elif args.command == "long_press":
            print(json.dumps(client.long_press(args.x, args.y, args.ms), indent=2))
        elif args.command == "long_press_text":
            print(json.dumps(client.long_press_text(args.text, args.ms), indent=2))
        elif args.command == "drag":
            print(json.dumps(client.drag(args.x1, args.y1, args.x2, args.y2, args.ms), indent=2))
        elif args.command == "wake_screen":
            print(json.dumps(client.wake_screen(), indent=2))
        elif args.command == "keep_screen_on":
            print(json.dumps(client.keep_screen_on(args.enabled == "true"), indent=2))
        elif args.command == "start_recording":
            print(json.dumps(client.start_recording(args.name), indent=2))
        elif args.command == "stop_recording":
            print(json.dumps(client.stop_recording(args.name), indent=2))
        elif args.command == "chat_send":
            print(json.dumps(client.chat_send(args.text), indent=2))
        elif args.command == "chat_history":
            print(json.dumps(client.chat_history(args.limit), indent=2))


if __name__ == "__main__":
    main()
