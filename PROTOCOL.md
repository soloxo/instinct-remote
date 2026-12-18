# Instinct Remote Wire Protocol (v2.0)

This document specifies the exact transport, encryption, JSON command/response envelope, all operations, and live events used between the **Instinct Remote** Android app and any compatible operator client.

## 1. Transport

- **Protocol**: MQTT 3.1.1 over TLS
- **Default Broker**: `broker.hivemq.com` (configurable on the app's main screen and persisted; `--host` in Python client)
- **Default Port**: `8883` (TLS using the system CA trust store; configurable via the app and `--port`)
- **Client ID**: Random string prefixed with `ir-`
- **Clean Session**: `true`
- **QoS**: `1` for both subscriptions and publishes
- **Topics**:
  - Commands (Operator -> Device): `instinct/<deviceId>/cmd`
  - Responses & Live Events (Device -> Operator): `instinct/<deviceId>/res`

## 2. Encryption

All MQTT message payloads in both directions are encrypted with **AES-256-GCM**. Plaintext payloads are rejected and logged.

1. **Key Derivation**: `key = SHA-256(secret_utf8)` (raw 32 bytes from the 32-character UTF-8 shared secret).
2. **Cipher**: AES-256-GCM (`NoPadding`), 128-bit (16-byte) tag, no AAD, 12-byte random nonce per message.
3. **Wire Format**: `Base64(nonce[12] || ciphertext[N] || tag[16])` (UTF-8 string, no line wrapping).

## 3. Envelopes (After Decryption)

### Command Request
```json
{"id": "<uuid>", "op": "<operation>", "...": "..."}
```

### Command Response
```json
{"id": "<uuid>", "ok": true, "error": "", "data": {}}
```

### Unsolicited Live Event (published on `instinct/<deviceId>/res`)
```json
{"event": "<event_name>", "...": "..."}
```

## 4. Operations

### Base Operations
| `op` | Request JSON | Response `data` JSON | Notes |
|---|---|---|---|
| `ping` | `{"id":"...","op":"ping"}` | `{"pong":true,"battery":85,"screenOn":true,"foregroundApp":"com.pkg","liveState":"idle","streaming":false,"recording":false}` | Also resets watchdog timer |
| `screenshot` | `{"id":"...","op":"screenshot"}` | `{"png":"<b64>","width":1080,"height":2340}` or `{"jpeg":"<b64>","width":1080,"height":2340}` | Max width 1080; switches to JPEG q70 under `"jpeg"` if PNG > 900 KB |
| `tap` | `{"id":"...","op":"tap","x":540,"y":1200}` | `{}` | Requires AccessibilityService |
| `swipe` | `{"id":"...","op":"swipe","x1":540,"y1":1600,"x2":540,"y2":600,"ms":300}` | `{}` | Requires AccessibilityService |
| `text` | `{"id":"...","op":"text","s":"hello"}` | `{}` | Sets text on focused editable node |
| `key` | `{"id":"...","op":"key","name":"back"\|"home"\|"recents"\|"enter"\|"delete"}` | `{}` | Requires AccessibilityService |
| `launch` | `{"id":"...","op":"launch","package":"com.android.settings"}` | `{}` | Launches app via `CATEGORY_LAUNCHER` |
| `apps` | `{"id":"...","op":"apps"}` | `{"apps":[{"label":"Settings","package":"com.android.settings"}]}` | Launchable apps only |
| `file_pull` | `{"id":"...","op":"file_pull","path":"/sdcard/..."}` | `{"name":"file.bin","base64":"<b64>"}` | Hard 8 MB cap; allows `/sdcard` and app external files dir |
| `file_push` | `{"id":"...","op":"file_push","path":"/sdcard/...","base64":"<b64>"}` | `{"bytes":123,"path":"/sdcard/..."}` | **Always-approve** (must be wrapped in `request_approval`) |
| `shell` | `{"id":"...","op":"shell","cmd":"uname -a"}` | `{"exitCode":0,"stdout":"...","stderr":""}` | **Always-approve**; 30s timeout; blocklists `rm -rf`, `mkfs`, `dd`, `fastboot`, `su` |

### UI Tree
| `op` | Request JSON | Response `data` JSON | Notes |
|---|---|---|---|
| `dump_ui` | `{"id":"...","op":"dump_ui"}` | `{"nodeCount":42,"truncated":false,"tree":{"text":"...","contentDescription":"...","className":"...","viewIdResourceName":"...","bounds":{"l":0,"t":0,"r":1080,"b":2340},"clickable":false,"editable":false,"enabled":true,"focused":false,"children":[...]}}` | Cap: 400 nodes / 200 KB |
| `tap_text` | `{"id":"...","op":"tap_text","text":"Send"}` | `{"matchedText":"Send","matchedDescription":"","x":950,"y":2100}` | Matches exact text -> exact contentDescription -> prefix |
| `set_text_by_label` | `{"id":"...","op":"set_text_by_label","label":"Search","value":"cats"}` | `{}` | Matches exact text -> contentDescription -> prefix and sets editable node |

### Audio & Live Listening
| `op` | Request JSON | Response `data` JSON | Notes |
|---|---|---|---|
| `audio_record` | `{"id":"...","op":"audio_record","seconds":5}` | `{"audio":"<b64>","format":"wav","seconds":5.0,"bytes":160044}` | Mono 16 kHz PCM WAV; cap 60s / 8 MB |
| `audio_play` | `{"id":"...","op":"audio_play","base64":"<b64>","format":"wav"}` | `{"played":true}` | Plays WAV through speaker |
| `live_start` | `{"id":"...","op":"live_start"}` | `{"state":"listening"}` | Streams 2s WAV chunks immediately; auto-stops after 10 continuous minutes |
| `live_stop` | `{"id":"...","op":"live_stop"}` | `{"state":"idle"}` | Releases mic & wake lock; emits `voice_end` |
| `live_mute` | `{"id":"...","op":"live_mute","muted":true}` | `{"state":"muted"}` | Actually stops & releases `AudioRecord` hardware |

### Macros
| `op` | Request JSON | Response `data` JSON | Notes |
|---|---|---|---|
| `macro_list` | `{"id":"...","op":"macro_list"}` | `{"macros":[{"name":"whatsapp_channel_post","description":"...","needsAdjustment":true,"params":["caption","file_path"],"steps":[...]}]}` | Ships 3 templates (`whatsapp_channel_post`, `tiktok_upload_reel`, `facebook_page_post`) |
| `macro_save` | `{"id":"...","op":"macro_save","macro":{"name":"demo","steps":[{"op":"home"}]}}` | `{"name":"demo","stepCount":1}` | Supported step ops: `launch`, `tap_text`, `tap`, `swipe`, `text`, `key`, `wait`, `wait_for_text`, `set_text_by_label`, `back`, `home`, `screenshot` |
| `macro_run` | `{"id":"...","op":"macro_run","name":"whatsapp_channel_post","params":{"caption":"Hello","file_path":"/sdcard/a.mp4"}}` | `{"name":"whatsapp_channel_post","stepsExecuted":8}` | Fails fast on first failed step; destructive macros require `request_approval` |
| `macro_delete` | `{"id":"...","op":"macro_delete","name":"demo"}` | `{"deleted":"demo"}` | Deletes stored macro JSON |

### Screen Streaming, Recording, Notifications, Clipboard, Watchdog, OCR, Approval Gate
| `op` | Request JSON | Response `data` JSON | Notes |
|---|---|---|---|
| `stream_start` | `{"id":"...","op":"stream_start","fps":2,"maxWidth":720,"quality":60}` | `{"streaming":true,"fps":2,"maxWidth":720,"quality":60}` | Drop-frame model; never blocks commands |
| `stream_stop` | `{"id":"...","op":"stream_stop"}` | `{"streaming":false}` | Stops frame streaming |
| `notifications_since` | `{"id":"...","op":"notifications_since","ts":0}` | `{"listenerEnabled":true,"notifications":[{"package":"...","appLabel":"...","title":"...","text":"...","postTime":1734500000000}]}` | Last 200 notifications in memory |
| `clipboard_get` | `{"id":"...","op":"clipboard_get"}` | `{"text":"copied text"}` | Reads primary clipboard text |
| `clipboard_set` | `{"id":"...","op":"clipboard_set","text":"new text"}` | `{"length":8}` | Writes primary clipboard text |
| `screen_record_start` | `{"id":"...","op":"screen_record_start"}` | `{"recording":true,"path":"/storage/emulated/0/Android/data/com.instinct.remote/files/Movies/recording_....mp4"}` | **Always-approve** (must use `request_approval`) |
| `screen_record_stop` | `{"id":"...","op":"screen_record_stop"}` | `{"recording":false,"path":"...","size":1234567}` | Retrievable with `file_pull` |
| `watchdog_get` | `{"id":"...","op":"watchdog_get"}` | `{"timeoutSec":600}` | Default 600s (10 min) |
| `watchdog_set` | `{"id":"...","op":"watchdog_set","timeoutSec":600}` | `{"timeoutSec":600}` | Minimum 30s |
| `ocr` | `{"id":"...","op":"ocr","maxWidth":1080}` | `{"text":"...","blocks":[{"text":"...","bounds":{"l":10,"t":20,"r":200,"b":60}}],"width":1080,"height":2340}` | Bundled offline ML Kit (Latin); cap 500 blocks / 200 KB |
| `tap_ocr_text` | `{"id":"...","op":"tap_ocr_text","text":"Continue"}` | `{"matchedText":"Continue","x":540,"y":1800}` | Exact then prefix; on failure error lists 3 closest matches |
| `request_approval` | `{"id":"...","op":"request_approval","summary":"Run uname -a","action":{"op":"shell","cmd":"uname -a"},"timeoutSec":30}` | `{"approved":true,"timedOut":false,"result":{"exitCode":0,"stdout":"...","stderr":""}}` | Full-screen on-device dialog; only a real tap on the phone can approve |

## 5. Live Events (Device -> Operator on `instinct/<deviceId>/res`)

- **Live voice chunk** (published immediately on each 2-second chunk close, never batched):
  ```json
  {"event":"voice_chunk","seq":1,"audio":"<base64_wav>","format":"wav","seconds":2.0,"bytes":64044}
  ```
- **Live voice end**:
  ```json
  {"event":"voice_end","chunks":12,"seconds":24.1}
  ```
- **Screen stream frame** (dropped rather than queued if busy):
  ```json
  {"event":"frame","seq":1,"jpeg":"<base64_jpeg>","w":720,"h":1560}
  ```
- **Live notification**:
  ```json
  {"event":"notification","package":"com.whatsapp","appLabel":"WhatsApp","title":"Alice","text":"Hi","postTime":1734500000000}
  ```
