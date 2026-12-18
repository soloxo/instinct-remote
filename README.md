# Instinct Remote (v2.0.0)

Instinct Remote is an Android remote-control agent (`minSdk 30`, `targetSdk 34`) and matching Python 3 desktop client communicating over an AES-256-GCM encrypted MQTT 3.1.1 TLS relay (default: `broker.hivemq.com:8883`, configurable at runtime).

## Key Features
- **Encrypted MQTT 3.1.1 TLS Relay**: AES-256-GCM (`SHA-256(secret)`, 12-byte random nonce, 16-byte tag), configurable host/port persisted across launches, QR code pairing, and instant **New key** rotation.
- **UI Tree & Input**: `dump_ui` (cap 400 nodes / 200 KB), `tap_text`, `set_text_by_label`, `tap`, `swipe`, `text`, `key`, `launch`, `apps`.
- **On-Device Offline OCR**: Bundled ML Kit Text Recognition (`ocr` capped at 500 blocks / 200 KB, `tap_ocr_text` with 3 closest matches on failure). *Note: Google ML Kit v2 provides bundled Latin script offline recognition; ML Kit does not publish an Arabic script artifact on Google Maven.*
- **Audio & Live Listening**: `audio_record` (mono 16 kHz WAV, cap 60s / 8 MB), `audio_play`, and continuous 2-second chunked live listening (`voice_chunk` / `voice_end`) with real hardware mute and 10-minute continuous safety auto-stop.
- **Floating Bubble Overlay**: Draggable circular overlay with 3 visual states (Idle / Listening / Muted), tap to start/stop live listening, long-press to mute, expandable panel with elapsed timer, Mute, and **Stop everything**. Returns in idle state after reboot if live was on (never auto-starts listening).
- **Macros**: On-device JSON macros (`macro_list`, `macro_save`, `macro_run`, `macro_delete`) with 3 starter templates marked as needing adjustment (`whatsapp_channel_post`, `tiktok_upload_reel`, `facebook_page_post`).
- **Screen Streaming & Recording**: Non-blocking drop-frame JPEG streaming (`stream_start` / `stream_stop`) and `MediaRecorder` MP4 recording (`screen_record_start` / `screen_record_stop`) pullable via `file_pull`.
- **Notifications & Clipboard**: `NotificationListenerService` (200-entry buffer, `notifications_since`, live `notification` events) and `clipboard_get` / `clipboard_set`.
- **Human Approval Gate**: `request_approval` displays a full-screen on-device Approve/Deny countdown dialog. Only a physical tap on the phone can approve. `shell`, `file_push`, `screen_record_start`, and destructive macros refuse direct execution and require `request_approval`.
- **Watchdog & Safety**: Auto-stops live, streaming, and recording and releases microphone & projection after 10 minutes (configurable) with no command or heartbeat. `STOP` / `Stop everything` shuts down everything within 1 second. No wake lock outside an active live listening session.
- **Self-Update**: Checks GitHub releases at most once per 24h on launch (plus a **Check for update** button), downloads with notification progress, verifies the APK signing certificate matches the installed app (discarding and logging on mismatch), and prompts the standard Android installer.

## Building the APKs

Prerequisites: JDK 17+, Android SDK (`compileSdk 34`, `build-tools 34.0.0`).

```bash
./gradlew assembleRelease assembleDebug
```

- **Signed Release APK**: `app/build/outputs/apk/release/app-release.apk` (auto-generates `app/instinct-release.jks` via `keytool`, alias `instinct`, password `instinctremote`).
- **Unsigned Debug APK**: `app/build/outputs/apk/debug/app-debug-unsigned.apk`

## Installing & Setup on Android (Samsung Galaxy A54 / Android 11+)

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```
Or download `releases/app-release.apk` directly on the phone and open it.

1. Open **Instinct Remote** and configure permissions using the top buttons:
   - **Accessibility**: Enable **Instinct Remote Input** (needed for UI tree, gestures, text, keys, macros).
   - **Storage Access**: Grant All Files Access (needed for `/sdcard` `file_pull` / `file_push`).
   - **Overlay Bubble**: Allow "Appear on top" (needed for the floating bubble).
   - **Notifications**: Enable **Instinct Remote Notifications** (needed for `notifications_since` and live `notification` events).
   - **Microphone**: Grant `RECORD_AUDIO` (needed for `audio_record` and live listening).
2. Tap **Start** and accept the **Screen Capture (`MediaProjection`)** prompt.

## Permissions Explained

| Permission | Purpose |
|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE` | MQTT TLS relay connection, network-change reconnect, and GitHub self-update checks. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_DATA_SYNC`, `FOREGROUND_SERVICE_MICROPHONE` | Run `RemoteService` with persistent notification, screen capture/streaming/recording, and microphone capture on Android 14. |
| `POST_NOTIFICATIONS` | Show persistent service notification (with **MUTE** / **STOP** actions) and update download progress on Android 13+. |
| `RECORD_AUDIO` | One-shot `audio_record` and 2-second chunked live listening. |
| `SYSTEM_ALERT_WINDOW` | Draggable floating bubble overlay above other apps. |
| `RECEIVE_BOOT_COMPLETED` | Restore the idle floating bubble after reboot if live was active before reboot (never auto-starts listening). |
| `WAKE_LOCK` | Partial wake lock held strictly during an active live listening session (released on mute or stop). |
| `REQUEST_INSTALL_PACKAGES` | Prompt the standard Android package installer after verifying a self-update APK's signing certificate. |
| `QUERY_ALL_PACKAGES` | List launchable apps (`apps`) and launch packages (`launch`). |
| `MANAGE_EXTERNAL_STORAGE` / `READ_EXTERNAL_STORAGE` / `WRITE_EXTERNAL_STORAGE` | Read and write files under `/sdcard` for `file_pull` / `file_push`. |
| `BIND_ACCESSIBILITY_SERVICE` | UI tree inspection (`dump_ui`), `tap_text`, `set_text_by_label`, gestures, text input, and navigation keys. |
| `BIND_NOTIFICATION_LISTENER_SERVICE` | Read notifications (`notifications_since`) and publish live `notification` events. |

## Python Desktop Client

Install the single dependency:
```bash
pip install paho-mqtt
```

Examples:
```bash
python instinct_client.py --device-id <ID> --secret <SECRET> ping
python instinct_client.py --device-id <ID> --secret <SECRET> dump_ui
python instinct_client.py --device-id <ID> --secret <SECRET> ocr
python instinct_client.py --device-id <ID> --secret <SECRET> tap_ocr_text "Settings"
python instinct_client.py --device-id <ID> --secret <SECRET> audio_record 5 clip.wav
python instinct_client.py --device-id <ID> --secret <SECRET> macro_list
python instinct_client.py --device-id <ID> --secret <SECRET> request_approval "Check kernel" '{"op":"shell","cmd":"uname -a"}'
```

See [PROTOCOL.md](PROTOCOL.md) for the complete wire format, every operation, and every live event schema.
