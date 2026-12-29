# C506 Bridge (Offline Proof of Concept)

Minimal standalone Android app that talks directly to a **Magene C506** bike computer over BLE using the **SRAP** protocol — with **no `INTERNET` permission**, no cloud account, and no notification logging.

## What's Included
- **`SrapProtocol.kt`**: Pure Kotlin SRAP packet codec covering:
  - GATT UUIDs (`8CE5CC01` service, `CC05` control, `CC06` bulk data, `CC07` relay)
  - Handshake (`PAGE_ID_1_NODE_BASIC_INFO` → `primaryNodeAddress` + FW version)
  - App notification / SMS forwarding (`PAGE_ID_44_NOTIFICATION`) with UTF-8-safe truncation
  - Incoming call & hangup packet builders
  - Time & timezone sync (`PAGE_ID_E1`, sub-index `4` / `5`)
  - Ride file list (`PAGE_ID_42`, `fileType=4` / `9`), transfer control (`0x24`), file info (`0x25`), and packet framing (`0x26`) for both ride download and Allystar AGNSS (`fileType=8`) upload
- **`C506BleManager.kt`**: BLE scanner, serial GATT operation queue, MTU negotiation, handshake, packet sender, and live hex diagnostic log.
- **`C506NotificationListenerService.kt`**: Android `NotificationListenerService` forwarding directly to `C506BleManager`.
- **`MainActivity.kt`**: Single-screen UI with BT permission button, Notification Access shortcut, Scan/Connect, Forwarding toggle, **Test Notify**, **Sync Time**, **List Rides**, and scrollable hex log.

## Build & Install
```bash
cd c506-bridge
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## First-Time Usage on Phone
1. Ensure the C506 is powered on (and **not** actively held by OnelapFit in the background — revoke Notification Access / force-stop OnelapFit if needed).
2. Open **C506 Bridge** → tap **BT Permissions** → tap **Notif Access** and enable *C506 Bridge Notifications*.
3. Tap **Scan C506** and connect.
4. Once status shows `Connected • addr=0x.. • FW .. • MTU ..`, tap **Test Notify** to confirm it pops up on the C506 screen!
5. Tap **List Rides** to inspect the raw `PAGE_ID_42` response in the live log.

## Next Steps Beyond PoC
- Wire full `.fit` download state machine (`TransformStart` → `FileInfo(Read)` → `CC06` packet reassembly → CRC verification → save to Downloads / share).
- Verify exact CRC-16 parameters against a captured transfer (or `libcrc.so`).
- Add a foreground service notification for reliable background forwarding on Android 12+.
- Add local file picker for uploading Allystar AGNSS ephemeris (`fileType=8`) over `CC06`.
- See [docs/agnss_future_work.md](docs/agnss_future_work.md) for notes on alternate AGNSS data sources and the feasibility of an independent Allystar binary converter.
