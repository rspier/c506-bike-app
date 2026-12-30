# AGENTS.md

Guidelines and project context for coding agents working in `c506-bridge`.

## Core Principles & Constraints
- **100% Offline:** Never add `android.permission.INTERNET` to `app/src/main/AndroidManifest.xml`.
- **Privacy First:** Never log notification contents, SMS bodies, or caller IDs to disk or analytics. Never request `READ_PHONE_STATE` or `READ_CALL_LOG` — call forwarding uses `Notification.CATEGORY_CALL` via `NotificationListenerService`.
- **No Hardcoded Secrets:** Never commit API keys, tokens, or OnelapFit credentials (e.g., `BuildConfig.ApiKey` or SLS keys).

## Versioning Policy
- Update `versionCode` (increment by 1) and `versionName` in `app/build.gradle.kts` regularly whenever shipping functional changes / new APKs:
  - **Patch** (`0.3.x`): bug fixes, UI tweaks, small refinements.
  - **Minor** (`0.x.0`): new features, UI redesigns, protocol additions.
  - **Major** (`x.0.0`): **ask the user first** before bumping.
- `GIT_HASH` and `BUILD_TIME` are generated automatically in `app/build.gradle.kts` and displayed in the UI footer.

## Build, Commit, Push & Delivery Workflow
- **Individual commits:** Keep changes scoped into clean, logical git commits.
- **Build debug APK:** `gradle assembleDebug` (outputs `app/build/outputs/apk/debug/app-debug.apk`).
- **Push to GitHub:** `git push origin main` (`https://github.com/rspier/c506-bike-app`).
- **Update Drive APK:** When building an APK for the user to test, update the existing Drive file in place:
  `gdrive mutate update 1pquteYILEC6GvIJsr3uTYEgRsP3Dcz05 app/build/outputs/apk/debug/app-debug.apk`
  (If Google Drive returns a transient 403 `RATE_LIMIT_EXCEEDED`, wait a few seconds and retry.)

## Hardware-Verified Magene C506 Quirks
- **SRAP Transport:** Service `8CE5CC01-0A4D-11E9-AB14-D663BD873D93`; `CC05` = control/notifications/file-info, `CC06` = bulk file packets (`PAGE_ID_26 = 0x26`). All writes use `WRITE_TYPE_NO_RESPONSE`, little-endian integers.
- **Timezone encoding:** `TimeUtil.getCurrentTimeZoneOffsetAbove12()` uses seconds (`abs(sec) + 54000` for negative offsets) with trailing bytes `0xFF, 0xFF`.
- **Short notification popup:** Firmware ignores `title` on the short banner and displays the hardcoded origin label (e.g., `OTHER`) plus the truncated `message` body. `NotificationFormatter.kt` prefixes `message` with uppercase sender initials (e.g., `A: ...`, `AS: ...`, max 3 initials).
- **Origin icons:** Only IDs `1..8` are supported; IDs `> 8` fall back to the same `Other` icon/banner.
- **No emoji font:** Emoji glyphs do not render on the C506 (confirmed via raw UTF-8 test); `SrapProtocol.sanitizeForDevice` strips them by default.
- **FIT download & SRAP CRC:** `.fit` downloads work directly with `SyncStart` + `ReadFileInfo` (no `SRAPTransformStartCommand` needed). The `FileInfo` CRC is **CRC-16/XMODEM** (poly `0x1021`, init `0x0000`, refin/refout `false`, xorout `0x0000`), verified on hardware alongside standard FIT CRC-16. BLE 2M PHY (`tx=2M rx=2M`) works on C506.
- **Android 15 edge-to-edge:** `targetSdk = 35` enforces edge-to-edge. Keep `enableEdgeToEdge()`, the `WindowInsetsCompat` listener compensating `toolbar.minimumHeight` and `paddingTop`, and `wrap_content` + `minHeight="?attr/actionBarSize"` on the `MaterialToolbar`.

## Known Open Items / Future Work
- **AGNSS:** See `docs/agnss_future_work.md`. No public unauthenticated Allystar `.bin` URL exists; `tools/fetch_agnss.py` handles external fetching without hardcoded keys. AGNSS upload uses the confirmed CRC-16/XMODEM checksum; verify end-to-end upload with a real `.bin` file.
- **Protocol reference:** `docs/c506_srap_protocol.md`.
