# C506 Bridge

Standalone, **100% offline** Android companion app for the **Magene C506** bike computer using the proprietary **SRAP** BLE protocol — with **no `INTERNET` permission**, no cloud account, no analytics, and no notification logging.

## Features (v0.6.x)
- **BLE transport & handshake (`SrapProtocol.kt`, `C506BleManager.kt`):**
  - GATT service `8CE5CC01-0A4D-11E9-AB14-D663BD873D93` (`CC05` control, `CC06` bulk data)
  - Typed, main-thread-serialized GATT operation queue with MTU negotiation (up to 512) and BLE 2M PHY during transfers
  - Low-power connection interval while idle relaying notifications
- **Background reliability (`C506ForegroundService.kt`):**
  - Android 12–15 `connectedDevice` foreground service with hybrid reconnect (`5s`, `15s` active backoff, then passive `autoConnect = true`) and a 20-minute deep-sleep-safe `AlarmManager` cutoff
- **Rich notifications & incoming calls (`C506NotificationListenerService.kt`, `NotificationFormatter.kt`):**
  - Supports `MessagingStyle` (including API 28+ `sender_person`, skipping self-authored inline replies), `InboxStyle`, `BigTextStyle`, and `CallStyle` incoming/ongoing/screening transitions
  - Emoji & BiDi sanitization, uppercase sender initials (e.g., `A: ...`) for the C506 short popup banner, SHA-256-hashed dedup cache, and 2s per-app throttling
  - Searchable **Choose Apps** dialog (`ChooseAppsDialog.kt`) with async icon loading and batch **All / None** toggles
- **Ride downloads (`C506FitTransfer.kt`, `RidesActivity.kt`):**
  - Dedicated **Rides** screen with `New` / `Saved` / `All` filter chips, human-readable timestamps (local 12h/24h format), multi-select batch download, one-tap **Sync New Rides**, and per-ride **Share**
  - Dual checksum verification: standard ANT+/Garmin **FIT CRC-16** and hardware-verified **CRC-16/XMODEM** (`0x1021`, init `0x0000`)
  - Saves to `Downloads/C506Bridge/` on Android 10+ (`MediaStore`) or app external Downloads via `FileProvider` on API 26–28
- **Offline AGNSS upload (`C506AgnssUploader.kt`):**
  - Local file picker upload for Allystar ephemeris binaries (`fileType = 8`) with paced chunk writes, MTU clamping, and CRC-16/XMODEM
  - See [docs/agnss_future_work.md](docs/agnss_future_work.md) and `tools/fetch_agnss.py` for fetching binaries externally without hardcoded keys
- **Time & timezone sync (`PAGE_ID_E1`, sub-index `4` / `5`)** with optional auto-sync on connect
- **UI & privacy:** Material 3 light/dark themes, Android 15 edge-to-edge support, collapsible debug log with copy-marked-sensitive clipboard, and cloud-backup / D2D transfer exclusion

## Build & Install
```bash
cd c506-bridge
gradle testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Protocol & Development Docs
- Protocol specification: [docs/c506_srap_protocol.md](docs/c506_srap_protocol.md)
- AGNSS future work: [docs/agnss_future_work.md](docs/agnss_future_work.md)
- Agent/repo guidelines: [AGENTS.md](AGENTS.md)
