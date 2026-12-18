# Instinct Remote Wire Protocol (v2.2)

This document specifies the exact transport, AES-256-GCM encryption, JSON envelope, stable UI node ID scheme, every control/macro/chat operation, conditional/retry macro rules, and live events for **Instinct Remote v2.2.0**.

## 1. Transport

- **Protocol**: MQTT 3.1.1 over TLS
- **Default Broker**: `broker.hivemq.com` (configurable in Settings and persisted; `--host` in Python client)
- **Default Port**: `8883` (TLS with system CA trust store; `--port` in Python client)
- **Client ID**: Random string prefixed with `ir-`
- **Clean Session**: `true`, **QoS**: `1`
- **Topics**:
  - Commands (Operator → Device): `instinct/<deviceId>/cmd`
  - Responses & Live Events (Device → Operator): `instinct/<deviceId>/res`
- **Auto-reconnect**: Exponential backoff (`1s` → `30s`) with immediate wake on `ConnectivityManager` network recovery, automatic re-subscription, reconnect counter, and latency measurement.

## 2. Encryption

All payloads in both directions are encrypted with **AES-256-GCM** (no plaintext ever accepted):
- **Key**: `SHA-256(secret_utf8)` (raw 32 bytes from the 32-character shared secret).
- **Cipher**: `AES/GCM/NoPadding`, 128-bit (16-byte) tag, no AAD, 12-byte random nonce per message.
- **Wire Payload**: `Base64(nonce[12] || ciphertext[N] || tag[16])` (UTF-8 string, no wrapping).

## 3. Envelopes (After Decryption)

- **Request**: `{"id":"<uuid>","op":"<operation>", ...params}`
- **Response**: `{"id":"<uuid>","ok":true|false,"error":"<message>","data":{...}}`
- **Live Event** (published on `instinct/<deviceId>/res`): `{"event":"<name>", ...fields}`

## 4. Stable UI Node ID Scheme

Every node returned by `dump_ui` and `dump_clickable` includes a deterministic `"id"`:
```
id = hex(SHA-256(viewIdResourceName + "|" + className + "|" + indexPath))[0..11]
```
where `indexPath` is the slash-separated child index path from the active window root (e.g., `"0"`, `"0/1"`, `"0/1/3"`). The same element produces the exact same 12-hex-char `id` across consecutive dumps.

`tap_text`, `tap_node`, `set_text_by_label`, and `set_text_on_node` internally call `wait_for_idle(200, 1500)` before resolving coordinates.

## 5. Control Operations

### Base & Navigation
| `op` | Request Params | Response `data` | Notes |
|---|---|---|---|
| `ping` | *(none)* | `{"pong":true,"battery":85,"screenOn":true,"foregroundApp":"...","liveState":"idle","streaming":false,"recording":false}` | Resets watchdog |
| `screenshot` | *(none)* | `{"png"\|"jpeg":"<b64>","width":1080,"height":2340}` | Max width 1080; JPEG q70 if PNG > 900 KB |
| `tap` | `{"x":540,"y":1200}` | `{}` | Direct coordinate tap |
| `swipe` | `{"x1":540,"y1":1600,"x2":540,"y2":600,"ms":300}` | `{}` | Direct swipe |
| `long_press` | `{"x":540,"y":1200,"ms":600}` | `{}` | Long press at coordinates |
| `long_press_text` | `{"text":"Item","ms":600}` | `{"id":"...","x":540,"y":1200}` | Waits for idle, resolves text, long presses |
| `drag` | `{"x1":200,"y1":500,"x2":800,"y2":500,"ms":500}` | `{}` | Drag gesture |
| `text` | `{"s":"hello"}` | `{}` | Sets text on focused editable node |
| `key` | `{"name":"back"\|"home"\|"recents"\|"enter"\|"delete"}` | `{}` | Navigation / IME key |
| `launch` | `{"package":"com.whatsapp"}` | `{}` | Launches app |
| `apps` | *(none)* | `{"apps":[{"label":"...","package":"..."}]}` | Launchable apps only |
| `open_url` | `{"url":"https://..."}` | `{"opened":true}` | `http(s)` only, `ACTION_VIEW` + `FLAG_ACTIVITY_NEW_TASK` |
| `is_foreground` | `{"package":"com.whatsapp"}` | `{"isForeground":true,"foregroundApp":"com.whatsapp"}` | From AccessibilityService |
| `back_until` | `{"text":"Chats","maxBacks":5}` | `{"found":true,"backs":2}` | Presses back until text appears |

### UI Tree & Scrolling
| `op` | Request Params | Response `data` | Notes |
|---|---|---|---|
| `dump_ui` | *(none)* | `{"nodeCount":N,"truncated":false,"tree":{"id":"...","text":"...","contentDescription":"...","className":"...","viewIdResourceName":"...","bounds":{"l":0,"t":0,"r":1080,"b":2340},"clickable":false,"editable":false,"enabled":true,"focused":false,"children":[...]}}` | Cap 400 nodes / 200 KB |
| `dump_clickable` | *(none)* | `{"count":N,"nodes":[{"id":"...","text":"...","desc":"...","className":"...","bounds":{"l":...,"t":...,"r":...,"b":...},"focused":false,"editable":false}]}` | Flat list of clickable/editable/focused nodes |
| `tap_node` | `{"id":"a1b2c3d4e5f6"}` | `{"id":"...","x":540,"y":1200}` | Waits for idle, re-resolves from fresh dump, taps centre; error if gone |
| `set_text_on_node` | `{"id":"a1b2c3d4e5f6","value":"hi"}` | `{"set":true,"verified":true,"id":"..."}` | Waits for idle, focuses, sets text, verifies |
| `tap_text` | `{"text":"Send"}` | `{"id":"...","matchedText":"Send","matchedDescription":"","x":950,"y":2100}` | Exact text → contentDescription → prefix |
| `set_text_by_label` | `{"label":"Search","value":"cats"}` | `{"set":true}` | Matches label and sets editable node |
| `wait_for_idle` | `{"quietMs":300,"maxMs":3000}` | `{"idle":true,"waitedMs":310}` | Returns when two consecutive dumps match |
| `scroll_to_text` | `{"text":"Settings","maxSwipes":8,"direction":"down","tap":false}` | `{"found":true,"swipes":2,"id":"...","x":540,"y":900}` | Swipes inside scrollable; never starts in bottom 15% of screen |
| `scroll_by` | `{"direction":"down"\|"up"\|"left"\|"right","amount":0.5}` | `{"scrolled":true,"direction":"down","amount":0.5}` | Scrolls focused scrollable by fraction; never starts in bottom 15% |

### System, Clipboard, Files, OCR, Media, Approval Gate
| `op` | Request Params | Response `data` | Notes |
|---|---|---|---|
| `clipboard_get` | *(none)* | `{"text":"..."}` | Reads primary clipboard |
| `clipboard_set` | `{"text":"..."}` | `{"set":true,"length":N}` | Sets primary clipboard |
| `wake_screen` | *(none)* | `{"woke":true}` | Display on + 5s `SCREEN_BRIGHT_WAKE_LOCK` |
| `keep_screen_on` | `{"enabled":true\|false}` | `{"enabled":true}` | Holds `PARTIAL_WAKE_LOCK` + `WifiLock` while connected |
| `file_pull` | `{"path":"/sdcard/..."}` | `{"name":"...","base64":"..."}` | 8 MB cap; `/sdcard` & app external files dir |
| `file_push` | `{"path":"/sdcard/...","base64":"..."}` | `{"bytes":N,"path":"..."}` | **Always-approve** (must use `request_approval`) |
| `shell` | `{"cmd":"uname -a"}` | `{"exitCode":0,"stdout":"...","stderr":""}` | **Always-approve**; 30s timeout; blocklists `rm -rf`, `mkfs`, `dd`, `fastboot`, `su` |
| `audio_record` | `{"seconds":5}` | `{"audio":"<b64>","format":"wav","seconds":5.0,"bytes":160044}` | Mono 16 kHz WAV, cap 60s / 8 MB |
| `audio_play` | `{"base64":"<b64>","format":"wav"}` | `{"played":true}` | Plays WAV through speaker |
| `live_start` / `live_stop` / `live_mute` | `{"muted":true}` (for mute) | `{"state":"listening"\|"idle"\|"muted"}` | 2s WAV chunks; hardware mute; 10-min cap |
| `stream_start` / `stream_stop` | `{"fps":2,"maxWidth":720,"quality":60}` | `{"streaming":true\|false,...}` | Drop-frame JPEG; refused if Battery Guard active (<15%) |
| `screen_record_start` / `screen_record_stop` | *(none)* | `{"recording":false,"path":"...","size":N}` | `start` is **Always-approve** + Battery Guard (<15%) |
| `notifications_since` | `{"ts":0}` | `{"listenerEnabled":true,"notifications":[...]}` | Last 200 notifications in memory |
| `watchdog_get` / `watchdog_set` | `{"timeoutSec":600}` | `{"timeoutSec":600}` | Inactivity auto-stop timer |
| `ocr` | `{"maxWidth":1080}` | `{"text":"...","blocks":[{"text":"...","bounds":{"l":0,"t":0,"r":10,"b":10}}],"width":1080,"height":2340}` | Bundled offline ML Kit (Latin); cap 500 blocks / 200 KB |
| `tap_ocr_text` | `{"text":"Continue"}` | `{"matchedText":"Continue","x":540,"y":1800}` | Exact → prefix; error lists 3 closest matches |
| `request_approval` | `{"summary":"...","action":{...},"timeoutSec":30}` | `{"approved":true,"timedOut":false,"result":{...}}` | Physical tap required in dialog or Approval Inbox |

## 6. Macro Engine & Record Mode

| `op` | Request Params | Response `data` |
|---|---|---|
| `macro_list` | *(none)* | `{"macros":[...]}` |
| `macro_save` | `{"macro":{"name":"...","steps":[...]}}` | `{"name":"...","stepCount":N}` |
| `macro_run` | `{"name":"...","params":{"caption":"..."}}` | `{"name":"...","stepsExecuted":N,"stepsSkipped":M,"results":[{"step":0,"op":"...","status":"ok"\|"skipped"}]}` |
| `macro_delete` | `{"name":"..."}` | `{"deleted":"..."}` |
| `start_recording` | `{"name":"my_flow"}` | `{"recording":true,"name":"my_flow"}` |
| `stop_recording` | `{"name":"my_flow"}` | `{"saved":true,"name":"my_flow","stepCount":N,"steps":[...]}` |

**Supported step ops**: `launch`, `open_url`, `tap_text`, `tap_node`, `set_text_on_node`, `tap`, `swipe`, `scroll_to_text`, `scroll_by`, `back_until`, `long_press`, `long_press_text`, `drag`, `text`, `set_text_by_label`, `clipboard_set`, `key`, `back`, `home`, `wait`, `wait_for_text`, `wait_for_idle`, `is_foreground`, `screenshot`, `chat_send`.

**Per-step modifiers**:
- `"when": {"text": "Allow"}` or `{"not_text": "Done"}` — if not satisfied, step is skipped (`status: "skipped"`), not failed.
- `"retries": 2`, `"retryDelayMs": 500` — retries a failing step before aborting the macro.

## 7. Chat Operations & Live Events

| `op` | Request Params | Response `data` |
|---|---|---|
| `chat_send` | `{"text":"Hello from operator"}` | `{"delivered":true,"ts":1734500000000}` |
| `chat_history` | `{"limit":50}` | `{"messages":[{"role":"operator"\|"me","text":"...","ts":1734500000000}]}` |

### Unsolicited Live Events (`instinct/<deviceId>/res`)
- `{"event":"chat_message","text":"...","ts":1734500000000}` — sent when user sends a message in the Chat tab.
- `{"event":"chat_voice","seq":1,"audio":"<b64_wav>","format":"wav","seconds":2.0,"bytes":64044}` — 2s hold-to-talk audio chunks from the Chat tab.
- `{"event":"voice_chunk","seq":1,"audio":"<b64_wav>","format":"wav","seconds":2.0,"bytes":64044}` — 2s live listening chunks.
- `{"event":"voice_end","chunks":N,"seconds":T}` — live/chat voice ended.
- `{"event":"frame","seq":1,"jpeg":"<b64_jpeg>","w":720,"h":1560}` — screen streaming frame.
- `{"event":"notification","package":"...","appLabel":"...","title":"...","text":"...","postTime":...}` — live mirrored notification.
- `{"event":"clipboard","text":"...","ts":...}` — sent from the "Copy clipboard to operator" quick action.
- `{"event":"file_shared","name":"...","path":"...","size":N}` — sent from the in-app file picker so the operator can `file_pull` the path.
