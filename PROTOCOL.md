# Instinct Remote Wire Protocol

This document specifies the exact transport, encryption, and JSON command protocol used between the **Instinct Remote** Android app and any compatible operator client.

## 1. Transport

- **Protocol**: MQTT 3.1.1 over TLS
- **Default Broker**: `broker.hivemq.com` (configurable on the Android app's main screen and via `--host`)
- **Default Port**: `8883` (TLS using the system CA trust store; configurable via the app and `--port`)
- **Client ID**: Random string prefixed with `ir-` (e.g. `ir-a1b2c3d4e5f6`)
- **Clean Session**: `true`
- **QoS**: `1` for both subscriptions and publishes
- **Topics**:
  - Commands (Operator -> Device): `instinct/<deviceId>/cmd`
  - Responses (Device -> Operator): `instinct/<deviceId>/res`

`<deviceId>` is a 16-character lowercase hexadecimal string generated on the device.

## 2. Encryption

All MQTT message payloads in both directions are encrypted with **AES-256-GCM**. Plaintext payloads are rejected and logged.

1. **Key Derivation**:
   - Input: 32-character UTF-8 shared secret.
   - `key = SHA-256(secret_utf8)` (raw 32 bytes).
2. **Cipher**:
   - Algorithm: AES-256-GCM (`NoPadding`), 128-bit (16-byte) authentication tag, no AAD.
   - Nonce (IV): 12 cryptographically random bytes per message.
3. **Wire Encoding**:
   - `payload = Base64(nonce[12] || ciphertext[N] || tag[16])`
   - Standard Base64 alphabet, UTF-8 encoded string, no line wrapping.

## 3. JSON Envelope (After Decryption)

### Request
```json
{
  "id": "<uuid>",
  "op": "<operation>",
  "...": "..."
}
```

### Response
```json
{
  "id": "<uuid>",
  "ok": true,
  "error": "",
  "data": {}
}
```
- `id`: Echoes the request `id`.
- `ok`: `true` on success, `false` on error.
- `error`: Empty string on success; human-readable error message on failure.
- `data`: JSON object containing operation-specific return fields (or `{}`).

## 4. Operations

| `op` | Request Parameters | Response `data` | Notes |
|---|---|---|---|
| `ping` | *(none)* | `{"pong":true,"battery":<int>,"screenOn":<bool>,"foregroundApp":"<pkg>"}` | Battery in 0..100 |
| `screenshot` | *(none)* | `{"png":"<b64>","width":<int>,"height":<int>}` or `{"jpeg":"<b64>","width":<int>,"height":<int>}` | Scaled so `width <= 1080`. Uses JPEG quality 70 under `"jpeg"` if PNG Base64 exceeds 900 KB. |
| `tap` | `{"x":<int>,"y":<int>}` | `{}` | Requires AccessibilityService |
| `swipe` | `{"x1":<int>,"y1":<int>,"x2":<int>,"y2":<int>,"ms":<int>}` | `{}` | Requires AccessibilityService |
| `text` | `{"s":"<string>"}` | `{}` | Sets text on focused editable node; error if none |
| `key` | `{"name":"back"\|"home"\|"recents"\|"enter"\|"delete"}` | `{}` | Requires AccessibilityService |
| `launch` | `{"package":"<package>"}` | `{}` | Launches app via `getLaunchIntentForPackage` |
| `apps` | *(none)* | `{"apps":[{"label":"...","package":"..."}]}` | Only launchable apps (`CATEGORY_LAUNCHER`) |
| `file_pull` | `{"path":"/sdcard/..."}` | `{"name":"...","base64":"..."}` | Path must be under `/sdcard`; hard 8 MB cap |
| `file_push` | `{"path":"/sdcard/...","base64":"..."}` | `{"bytes":<int>,"path":"..."}` | Path must be under `/sdcard` |
| `shell` | `{"cmd":"<command>"}` | `{"exitCode":<int>,"stdout":"...","stderr":"..."}` | 30s timeout; rejects `rm -rf`, `mkfs`, `dd`, `fastboot`, `su` |

## 5. Timeouts
- Standard operations: 10 seconds on-device timeout.
- `shell`: 30 seconds on-device timeout.
