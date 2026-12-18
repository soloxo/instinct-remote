# Instinct Remote (v2.2.0)

Instinct Remote is an Android remote-control agent (`minSdk 30`, `targetSdk 34`, `versionCode 3`) and matching Python 3 desktop client communicating over an AES-256-GCM encrypted MQTT 3.1.1 TLS relay (default: `broker.hivemq.com:8883`, configurable at runtime).

## What's New in v2.2.0
- **Expanded Control Ops**: `open_url`, `is_foreground`, `back_until`, stable-ID `dump_ui` & `dump_clickable`, `tap_node`, `set_text_on_node`, `wait_for_idle`, `scroll_to_text` (safe swipe zone), `scroll_by`, `long_press`, `long_press_text`, `drag`, `wake_screen`, `keep_screen_on` (`PARTIAL_WAKE_LOCK` + `WifiLock`), and reconnect/latency telemetry.
- **Macro Engine v2**: Per-step `when` (`text` / `not_text` skip conditions), `retries` + `retryDelayMs`, all new control ops, and live **Record Mode** (`start_recording` / `stop_recording`).
- **Operator Chat**: Persistent two-way chat (`chat_send`, `chat_history`, `chat_message`) plus hold-to-talk `chat_voice` streaming in the Chat tab.
- **Material 3 Product UI**: Dark theme by default (light option), full Arabic RTL (`values-ar`), 4-tab bottom navigation (**Home**, **Chat**, **Macros**, **Log**), tap-to-refresh top Status Card, 2-column Quick Actions grid, Settings BottomSheet, filterable Command Log with request/response inspector & Retry, Approval Inbox, Recent Notifications mirroring, File Picker sharing, and Battery Guard (<15%).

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
