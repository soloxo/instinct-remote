# Instinct Remote

Instinct Remote is an Android remote-control agent and matching Python 3 desktop client communicating over an AES-256-GCM encrypted MQTT 3.1.1 TLS relay (default: `broker.hivemq.com:8883`, configurable at runtime).

## Building the APKs

Prerequisites: JDK 17+, Android SDK (`compileSdk 34`, `build-tools 34.0.0`).

```bash
cd InstinctRemote
./gradlew assembleRelease assembleDebug
```

- **Signed Release APK**: `app/build/outputs/apk/release/app-release.apk`
  - Automatically generates `app/instinct-release.jks` via `keytool` (alias `instinct`, store/key password `instinctremote`).
- **Unsigned Debug APK**: `app/build/outputs/apk/debug/app-debug-unsigned.apk`

## Installing on Android (Samsung Galaxy A54 / Android 11+)

Using ADB:
```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```
Or copy `app-release.apk` to the phone and open it with your file manager to install (allow "Install unknown apps" if prompted).

## Setup on the Phone

1. **Launch Instinct Remote**: You will see your 16-hex-char **Device ID**, 32-char **Shared Secret**, a **New key** button (rotates the secret immediately and reconnects if running), configurable **MQTT Broker** host/port fields (defaulting to `broker.hivemq.com:8883` and persisted across launches), and a **QR code**.
2. **Enable Accessibility Service** (required for `tap`, `swipe`, `text`, `key`):
   - Tap **Accessibility** in the app (or open **Settings → Accessibility → Installed apps → Instinct Remote Input**).
   - Toggle **Instinct Remote Input** ON.
   - Return to Instinct Remote; the status line will turn green (`ENABLED`).
3. **Grant Storage Access** (optional, required for `file_pull` / `file_push` under `/sdcard`):
   - Tap **Storage Access** and allow **All files access** for Instinct Remote.
4. **Start & Grant Screen Capture**:
   - Tap **Start**.
   - Allow notification permission if prompted (Android 13+).
   - Accept the **Start recording or casting** (`MediaProjection`) dialog so `screenshot` works.
   - A persistent notification appears with a **STOP** button that shuts down the service, MQTT connection, and screen projection immediately.

## Permissions Explained

| Permission | Purpose |
|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE` | Connect to the MQTT TLS broker and detect network changes for fast reconnect. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_DATA_SYNC` | Keep `RemoteService` alive with a persistent notification and run `MediaProjection` screen capture on Android 14. |
| `POST_NOTIFICATIONS` | Display the persistent foreground notification and its **STOP** action on Android 13+. |
| `QUERY_ALL_PACKAGES` | List all launchable apps (`apps` command) and launch them (`launch` command) on Android 11+. |
| `MANAGE_EXTERNAL_STORAGE` / `READ_EXTERNAL_STORAGE` / `WRITE_EXTERNAL_STORAGE` | Read and write files under `/sdcard` for `file_pull` and `file_push`. |
| `BIND_ACCESSIBILITY_SERVICE` | Dispatch tap/swipe gestures, perform navigation keys, and set text into focused input fields. |

## Python Desktop Client

Install the only external dependency (`paho-mqtt`):
```bash
pip install paho-mqtt
```

Usage examples:
```bash
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> ping
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> screenshot out.jpg
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> tap 540 1200
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> swipe 540 1600 540 600 300
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> text "hello world"
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> key home
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> apps
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> launch com.android.settings
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> pull /sdcard/Download/test.txt ./test.txt
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> push ./test.txt /sdcard/Download/test.txt
python instinct_client.py --device-id <DEVICE_ID> --secret <SECRET> shell "uname -a"
```
