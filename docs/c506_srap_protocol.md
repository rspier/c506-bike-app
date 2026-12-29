# Magene C506 SRAP Protocol Specification

Extracted from **OnelapFit v1.9.4** (`com.onelap.fitness`, `versionCode=66`).
This document covers the complete BLE GATT transport, SRAP framing, handshake, notification/SMS/call forwarding, **ride (`.fit`) download**, **AGNSS GPS ephemeris update**, and all other SRAP commands present in the APK.

---

## 1. Overview & BLE GATT Transport

SRAP (Smart Riding Accessory Protocol) is Magene / Onelap's proprietary, unencrypted binary protocol over standard Bluetooth Low Energy (BLE) GATT characteristics. All multi-byte integers follow Nordic/Android `BluetoothGattCharacteristic` **little-endian** encoding.

| Role | UUID | Usage |
|------|------|-------|
| **Primary Service** (`MAGENE`) | `8CE5CC01-0A4D-11E9-AB14-D663BD873D93` | Magene bike computer & accessory service |
| Legacy Control (`MAGENE_CC02`) | `8CE5CC02-0A4D-11E9-AB14-D663BD873D93` | Older non-SRAP models only (C206, C406, C406 Pro, GPS500, etc.) |
| Control (`MAGENE_CC03` / `CC04`) | `8CE5CC03-...` / `8CE5CC04-...` | Auxiliary / legacy characteristics |
| **SRAP Control Plane** (`MAGENE_CC05`) | `8CE5CC05-0A4D-11E9-AB14-D663BD873D93` | Commands, responses, notifications, SMS, calls, file list, file info, transfer control, time sync, weather, music control, group track |
| **SRAP Bulk Data Plane** (`MAGENE_CC06`) | `8CE5CC06-0A4D-11E9-AB14-D663BD873D93` | File transfer packets (`PAGE_ID_26_COMMON_FILE = 0x26`) |
| Telemetry / Relay (`MAGENE_CC07`) | `8CE5CC07-0A4D-11E9-AB14-D663BD873D93` | Optional notification relay channel subscribed by `SRAPBikeComputerBleManager` |

**BLE Connection Settings**
- Enable notifications on `CC05`, `CC06`, and (optionally) `CC07`.
- Write type: `WRITE_TYPE_NO_RESPONSE` (`1`) for all `CC05` and bulk `CC06` writes (per `SRAPBleManager.writeInternal` and file transfer handlers).
- Request a larger **ATT MTU** immediately after connecting (e.g., `247` or `512`). Both notifications and file transfers use the negotiated MTU to size payloads.
- Standard Android BLE bonding/pairing may be required depending on firmware state.

---

## 2. Common Packet Framing

Every SRAP packet on `CC05` and `CC06` begins with a **4-byte header** (`BaseSRAPData`):

| Byte Offset | Field | Encoding / Notes |
|-------------|-------|------------------|
| `0` | `nodeAddress` | `primaryNodeAddress \| 0x80` (MSB always set; use `0x80` before reading node basic info) |
| `1` | `functionCode` | Operation type (see table below) |
| `2` | `resourceType` | Target subsystem / peripheral type (see table below) |
| `3` | `pageNum` | Command page ID (see Section 8) |
| `4+` | `objectData` | Variable-length payload (optional; may start with a 1-byte `pageSubIndex`) |

### Function Codes (`byte[1]`)

| Constant | Signed Byte | Hex | Meaning |
|----------|-------------|-----|---------|
| `FUNCTION_CODE_HOLD` | `-16` | `0xF0` | Keep-alive / status hold |
| `FUNCTION_CODE_READ` | `-15` | `0xF1` | Read request (or file-packet notification) |
| `FUNCTION_CODE_WRITE` | `-14` | `0xF2` | Write command / file packet data |
| `FUNCTION_CODE_DELETE` | `-13` | `0xF3` | Delete request |
| `FUNCTION_CODE_NOTIFICATION` | `-12` | `0xF4` | Unsolicited notification |
| `FUNCTION_CODE_RESPONSE` | `-11` | `0xF5` | Response to a request |

### Resource Types (`byte[2]`)

| Constant | Value (Dec) | Hex | Subsystem |
|----------|-------------|-----|-----------|
| `RESOURCE_TYPE_SS` | `1` | `0x01` | Core bike computer system / file transfer / notifications / group track |
| `RESOURCE_TYPE_PWR` | `11` | `0x0B` | Power meter |
| `RESOURCE_TYPE_CONTROL` | `16` | `0x10` | Device control, bonding, time, status, storage, music, OTA |
| `RESOURCE_TYPE_FEC` | `17` | `0x11` | Smart trainer / FE-C controls |
| `RESOURCE_TYPE_LEV` | `20` | `0x14` | Light Electric Vehicle / e-bike |
| `RESOURCE_TYPE_SHFT` | `34` | `0x22` | Electronic shifting |
| `RESOURCE_TYPE_LGT` | `35` | `0x23` | Smart bike light |
| `RESOURCE_TYPE_RDR` | `40` | `0x28` | Radar tail light |
| `RESOURCE_TYPE_HRM` | `120` | `0x78` | Heart rate monitor |
| `RESOURCE_TYPE_SC` | `121` | `0x79` | Speed & cadence combined sensor |
| `RESOURCE_TYPE_CAD` | `-128` | `0x80` | Cadence sensor |
| `RESOURCE_TYPE_SPD` | `-127` | `0x81` | Speed sensor |

### Integer Format Convention
All multi-byte integers are **little-endian**, matching Android/Nordic `MutableData` constants:
- `UINT8` (`17` / `0x11`): 1-byte unsigned integer
- `UINT16` (`18` / `0x12`): 2-byte unsigned integer, little-endian
- `UINT32` (`20` / `0x14`): 4-byte unsigned integer, little-endian
- `SINT32` (`36` / `0x24`): 4-byte signed integer, little-endian

---

## 3. Connection Handshake & Device Info

After connecting, enabling notifications on `CC05`/`CC06`, and negotiating MTU:

### 3.1 Read Node Basic Info (`PAGE_ID_1_NODE_BASIC_INFO = 0x01`)
Required to obtain `primaryNodeAddress` for all subsequent commands.
- **Channel:** `CC05`
- **Request (13 B):** `80 F1 01 01 00 00 00 00 00 00 00 00 00`
- **Response** (`byte[2] == 0x01 && byte[3] == 0x01`), payload starts at `byte[4]`:

| Payload Offset | Type | Field |
|----------------|------|-------|
| `0` | `UINT8` | `nodeAddressByte`: bit 7 = `isBoot`, bits 0–6 = `primaryNodeAddress` (`val & 0x7F`) |
| `1` | `UINT16` | `nodeID` |
| `3` | `UINT16` | `nodeManufacturer` |
| `5` | `UINT8` | `nodeConfigurationCode` |
| `6` | `UINT8` | `nodeHardwareVersion` |
| `7` | `UINT8` | `nodeSecondaryFirmwareVersion` |
| `8` | `UINT8` | `nodePrimaryFirmwareVersion` (fw = `(primary * 100 + secondary) / 1000.0`) |

### 3.2 Optional Info & Time Sync Commands
| Command | Header (`fn`, `res`, `page`) | Payload / Response Summary |
|---------|--------------------------------|----------------------------|
| Node Serial Info | `F1 01 02` | Request: 23 zero bytes |
| Node Address Info | `F1 01 03` | Request: `[0x02]` |
| SPU Basic Info | `F1 01 11` | Request: 17 zero bytes |
| SPU Tier Read / Write | `F1/F2 01 12` | 7 bytes; byte 0 = `tier` (`UINT8`) |
| Identity Info | `F1 01 13` | Request: 35 zero bytes |
| SPU Manufacturer Name | `F1 01 14` | Empty request |
| SPU Bluetooth Info | `F1 01 15` | Empty request |
| Node Bluetooth Info | `F1 01 27` | Empty request |
| File Versions | `F1 01 43` | Empty request; response lists `(fileType, version1, version2)` tuples (`UINT8`, `UINT32`, `UINT32`) |
| Device Status | `F1 10 F0` | Request: `[0x03]`; response: 4 bytes status flags |
| Storage Status | `F1 10 F0` | Request: `[0x04]`; response: byte 0 status, bytes 1–4 `allStorageSpace` (`UINT32`), bytes 5–6 flags |
| Write Timestamp | `F2 10 E1` | 7 bytes: `[0x04, unixSeconds (UINT32), 0xFF, 0xFF]` |
| Write Time Zone | `F2 10 E1` | 7 bytes: `[0x05, tzEncoded (UINT32), 0xFF, 0xFF]` where `sec = tzOffsetMs/1000`, `tzEncoded = sec < 0 ? abs(sec) + 54000 : sec` |
| Sync Start / End | `F2 10 E1` | Start: `[0x06, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]`; End: `[0x06, 0x01, 0x00, 0x00, 0x00]` |
| Request Bond | `F2 10 E1` | `[0x08]` |
| Request Unbond | `F2 10 E1` | `[0x09]` |
| Cancel Bond | `F2 10 E1` | `[0x0E]` |
| Altitude Correct | `F2 10 E1` | 7 bytes: `[0x07, altitude (SINT32), 0x00, 0x00]` |

---

## 4. Notifications, SMS & Phone Calls

All notification commands use `CC05`, `WRITE_TYPE_NO_RESPONSE`, and header:
`[primaryNodeAddress | 0x80, 0xF2, 0x01, 0x44]` (`PAGE_ID_44_NOTIFICATION = 0x44`).

### 4.1 App Notification or SMS (`SRAPWriteNotificationCommand`)
Payload starting at `byte[4]`:

| Payload Offset | Length | Field |
|----------------|--------|-------|
| `0` | `1` | `notificationType` = `0x02` (message) |
| `1` | `1` | `notificationOrigin`: `1`=SMS, `2`=QQ, `3`=WeChat, `4`=Other, `5`=Skype, `6`=WhatsApp, `7`=Email, `8`=Line |
| `2` | `1` | `titleLen` (`UINT8`, UTF-8 byte length, truncated to ≤ 100 bytes) |
| `3` | `titleLen` | `title` (UTF-8 bytes) |
| `3 + titleLen` | `1` | `msgLen` (`UINT8`, UTF-8 byte length, truncated to `mtu - 7 - titleLen - 4`) |
| `4 + titleLen` | `msgLen` | `message` (UTF-8 bytes) |

> **C506 firmware note (hardware-verified):** Origin IDs `> 8` fall back to the same `Other` icon/label. The short popup banner displays the hardcoded origin label (e.g., `OTHER`) instead of `title`, followed by the truncated `message` body — so callers should prepend app/sender info to `message` if they want it visible on the banner. Emoji glyphs are not supported by the C506 font (confirmed via raw UTF-8 test).

### 4.2 Incoming Call (`SRAPWritePhoneIncomingNotificationCommand`)
Payload starting at `byte[4]`:
`[0x01, 0x01, numLen (UINT8), callerNameOrNumber (UTF-8 bytes)]`

### 4.3 Call Hangup (`SRAPWritePhoneHangupNotificationCommand`)
Payload starting at `byte[4]`:
`[0x01, 0x02, 0x00]`

---

## 5. File Types (`ConstFileType`)

Used by File List (`0x42`), File Info (`0x25`), File Transfer Control (`0x24`), and File Packet (`0x26`) commands:

| ID | Constant | Description | Direction (Typical) |
|----|----------|-------------|---------------------|
| `0` | `BOOT` | Bootloader | Upload |
| `1` | `PROTOCOL_TASK` | Protocol stack firmware | Upload |
| `2` | `APP` | Application firmware | Upload |
| `3` | `GPS` | GPS firmware | Upload |
| **`4`** | **`FIT`** | **Recorded ride `.fit` files** | **Download** |
| `5` | `WORKOUT` | Structured workouts (`workouts`) | Upload |
| `6` | `ROUTE` | Navigation routes (`riding_routes`) | Upload |
| `7` | `FONT` | Font files | Upload |
| **`8`** | **`OFFLINE_AGNSS`** | **Offline AGNSS ephemeris (`agnss_file`)** | **Upload** |
| **`9`** | **`PREPARE_UPLOAD_FIT`** | **Pending ride `.fit` files** | **Download** |
| `10` | `SYSTEM_CONFIG` | System configuration | Upload/Download |
| `11` | `USER_PROFILE` | User profile (`user_info`) | Upload |
| `12` | `USER_AVATAR` | User avatar (`avatar_file`) | Upload |
| `13` | `RIDING_SUMMARY` | Ride summary | Download |
| `14` | `WIFI_CONFIG` | Wi-Fi credentials/config | Upload |
| `15` | `MY_BIKE_CONFIG` | Bike config (`riding_bike`) | Upload |
| `16` | `SENSOR_CONFIG` | Sensor list config | Upload |
| `17` | `RIDING_MODE_CONFIG` | Riding modes (`riding_mode`) | Upload |
| `18` | `LOG` | Device diagnostic logs | Download |
| `19` | `EXCEPTION` | Crash / exception dumps | Download |
| `20` | `SMART_THING` | Smart linkage instructions (`smart_instruction`) | Upload |
| `21` | `MAP` | Map data | Upload |
| `22` | `VIRTUAL_ROUTE` | Virtual route | Upload |
| `23` | `NOTIFICATION_CONFIG` | Notification settings config | Upload |
| `24` | `INDOOR_TRAIN` | Indoor mode (`riding_mode_indoor`) | Upload |
| `25` | `CLIMB_PLAN` | Climb panel (`riding_mode_climb`) | Upload |
| `26` | `QUICK_NAVIGATION` | Quick navigation | Upload |
| `27` | `FREE_RIDE` | Free ride data | Upload |
| `28` | `SEGMENT` | Strava/route segments | Upload |
| `29` | `TRACE` | Trace data | Download/Upload |
| `30` | `GROUP_TRACK` | Group track (`team_riding_activity`) | Upload |
| `31` | `OFFLINE_LOCATION` | Saved places (`places`) | Upload |
| `32` | `SEGMENT_PANEL` | Segment panel (`riding_mode_segment`) | Upload |
| `33` | `WEATHER` | Weather file | Upload |
| `36` | `CUSTOM_KEY` | Custom button mapping (`button`) | Upload |
| `38` | `MAP_FILES` | Map tile files | Upload |

---

## 6. Downloading Rides (`.fit` Files)

SRAP uses a 4-stage flow splitting control (`CC05`) and bulk data (`CC06`).

### Stage 1: Sync Start & List Files (`CC05`)
1. *(Recommended)* Send `WriteSRAPSyncStartCommand` (`F2 10 E1`, payload `[0x06, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]`).
2. Send `ReadSRAPFileListCommand`:
   - Header: `[addr | 0x80, 0xF1, 0x01, 0x42]` (`PAGE_ID_42_FILE_LIST_GET = 0x42`)
   - Payload: `[fileType]` — use `4` (`FIT`) for all rides or `9` (`PREPARE_UPLOAD_FIT`) for unsynced rides.
   - Response matches `byte[2] == 0x01 && byte[3] == 0x42 && byte[4] == fileType` and enumerates available file keys/names.

### Stage 2: Start File Transfer Session (`CC05`)
Send `SRAPTransformStartCommand` (`PAGE_ID_24_FILE_TRANSFORM_CONTROL = 0x24`):
- Header: `[addr | 0x80, 0xF2, 0x01, 0x24]`
- Payload (`17 + sum(len(name)+1)` bytes):

| Payload Offset | Type | Field |
|----------------|------|-------|
| `0` | `UINT8` | `fileTransformControl`: `1` = `START`, `2` = `COMPLETE` |
| `1–4` | - | Reserved (`0`) |
| `5` | `UINT8` | `totalFileSize` (number of files in batch) |
| `6` | `UINT8` | `currentFilePosition` (index in batch) |
| `7` | `SINT32` | `spuVersion` (e.g., `0`) |
| `11–16` | - | Reserved (`0`) |
| `17+` | UTF-8 + `0x00` | Null-terminated file name(s) |

Response decodes: `controlType` (0), `readyStatus` (1), `executeTime` (`UINT16`, 3), `decodeSpuVersion` (`UINT32`, 7), `mtu` (`UINT16`, 15), and null-terminated file name list starting at byte 17.

### Stage 3: Request File Metadata (`CC05`)
Send `ReadSRAPFileInfoCommand` (`PAGE_ID_25_COMMON_FILE_INFO = 0x25`):
- Header: `[addr | 0x80, 0xF1, 0x01, 0x25]`
- Payload (`19 + key.length` bytes):

| Payload Offset | Type | Field |
|----------------|------|-------|
| `0` | `UINT8` | `fileType` (`4` or `9`) |
| `1` | `UINT8` | `transformType` = `0x10` (read request; responses use bitmask: low nibble = `responseType`, high nibble = direction) |
| `2` | `UINT8` | `TRANSPORT_PACKET_NUMBER` = `10` (packets per ACK window) |
| `3–6` | - | Reserved (`0`) |
| `7` | `UINT32` | `fileSize` (`0` on request) |
| `11` | `UINT16` | `packageNumber` (`0` on request) |
| `13` | `UINT16` | `crc` (`0` on request) |
| `15–18` | - | Reserved (`0`) |
| `19+` | bytes | `key` / filename bytes from file list |

Response (`BaseSRAPFileInfoCommand.decodeRealData`) populates:
- `decodeFileType` (0), `responseType` (1 & `0x0F`), `transformToOrFrom` (1 & `0xF0`)
- `sendPackageNumber` (2), `errorCode` (3)
- `fileLength` (`UINT32`, 7), `packageAllNumber` (`UINT16`, 11), `decodeCrc` (`UINT16`, 13)
- `decodeFileName` (bytes 15+, up to 64 bytes)

### Stage 4: Receive Packets (`CC06`), Verify CRC & Complete
1. Incoming bulk packets arrive on `CC06` with header `[addr | 0x80, fn, 0x01, 0x26]` (`PAGE_ID_26_COMMON_FILE = 0x26`):
   - Payload offset `0` (`UINT16`): `index` (packet sequence number)
   - Payload offset `2` (`UINT16`): `dataLength`
   - Payload offset `4+`: raw `.fit` file bytes
2. Acknowledge packet windows on `CC05`/`CC06` via `SRAPFilePacketNotificationCommand` (`F1 01 26`, payload `[index (UINT16), 0x00, 0x00, ...]`).
3. Verify the reassembled file against `decodeCrc`. Note: the APK calls native `libcrc.so` (`com.bls.blslib.CRC.calCrc(long length, byte[] data)` returning an `int`). When implementing your own client, capture one ride transfer or inspect `libcrc.so` to confirm the exact CRC-16 polynomial/init/XOR parameters.
4. Send `SRAPTransformCompleteCommand` (`F2 01 24`, same layout as Start with `fileTransformControl = 2`).
5. Send `WriteSRAPSyncEndCommand` (`F2 10 E1`, payload `[0x06, 0x01, 0x00, 0x00, 0x00]`).

---

## 7. Updating GPS Ephemeris (AGNSS)

The C506 uses **Allystar** offline AGNSS ephemeris data, uploaded as `fileType = 8` (`OFFLINE_AGNSS`).

### 7.1 Where the APK Downloads the File
From `SRAPBleManager.lambda$agnssSync$91`:
- **Primary SRAP endpoint:** `GET https://api-fitness.rfsvr.com/api/v1/app/config/allystar_agnss/download` (passed with device request parameters).
- Other legacy/regional config endpoints found in Retrofit interfaces:
  - `GET api/v1/app/device/config/agnss` (`OverSeasService`)
  - `GET indoor/v1/app/config/agnss` (`NationalService`)
  - `GET indoor/v1/app/config/techtotop_agnss` (`NationalService`)

### 7.2 Upload Procedure (Phone → C506)
1. *(Optional)* Send `SRAPTransformStartCommand` (`F2 01 24`, `control = 1`, filename(s)).
2. Send `WriteSRAPFileInfoCommand` (`F2 01 25`):
   - Payload offset `0`: `fileType = 8` (`OFFLINE_AGNSS`)
   - Payload offset `1`: `transformType = 0x00` (`TRANSFORM_WRITE`)
   - Payload offset `7` (`UINT32`): `fileSize` (byte length of ephemeris file)
   - Payload offset `11` (`UINT16`): `packageNumber` (total packet count based on chunk size derived from MTU)
   - Payload offset `13` (`UINT16`): `crc` (from `CRCCalUtil.getCrc`)
   - Payload offset `19+`: UTF-8 filename (e.g., `agnss_file` or server-provided filename)
3. Stream chunks using `SRAPFilePacketResponseCommand` (`F2 01 26`) on **`CC06`** (`WRITE_TYPE_NO_RESPONSE`):
   - Payload offset `0` (`UINT16`): `index`
   - Payload offset `2` (`UINT16`): `chunkLength`
   - Payload offset `4+`: chunk bytes
   - Watch for flow-control / error acknowledgments (`fn = 0xF5` or `0xF4`, `res = 0x01`, `page = 0x26`, error byte at offset 8).
4. Send `SRAPTransformCompleteCommand` (`F2 01 24`, `control = 2`).

---

## 8. Complete SRAP Command Reference

All remaining SRAP commands implemented in `OnelapFit v1.9.4` (`com.onelap.lib_ble.command_factory.srap_command.srap_bike_computer_command`):

### 8.1 File Transfer & OTA
| Class | Fn | Res | Page | Sub | Description |
|-------|----|-----|------|-----|-------------|
| `ReadSRAPFileListCommand` | `F1` | `01` | `42` | `00` | List files by `fileType` |
| `ReadSRAPFileVersionsCommand` | `F1` | `01` | `43` | `00` | Read installed versions of file types |
| `SRAPTransformStartCommand` | `F2` | `01` | `24` | `00` | Begin file transfer session (`control=1`) |
| `SRAPTransformCompleteCommand` | `F2` | `01` | `24` | `00` | End file transfer session (`control=2`) |
| `ReadSRAPFileInfoCommand` | `F1` | `01` | `25` | `00` | Request file metadata (download) |
| `WriteSRAPFileInfoCommand` | `F2` | `01` | `25` | `00` | Send file metadata (upload) |
| `SRAPFilePacketNotificationCommand` | `F1` | `01` | `26` | `00` | Packet window notification / ACK |
| `SRAPFilePacketResponseCommand` | `F2` | `01` | `26` | `00` | Bulk file packet data (sent on `CC06`) |
| `SRAPOTARequireCommand` | `F2` | `01` | `23` | `00` | Request firmware OTA (`otaControl=0`) |
| `SRAPOTAStartCommand` | `F2` | `01` | `23` | `00` | Start firmware OTA (`otaControl=1`) |
| `SRAPOTACompleteCommand` | `F2` | `01` | `23` | `00` | Complete firmware OTA (`otaControl=2`) |
| `SRAPOTATransformFileEndCommand` | `F2` | `01` | `23` | `00` | End OTA file transfer (`otaControl=3`) |
| `WriteSRAPWifiOtaCommand` | `F2` | `10` | `E1` | `10` | Trigger Wi-Fi OTA update on device |

### 8.2 Music Control
| Class | Fn | Res | Page | Sub | Payload Layout |
|-------|----|-----|------|-----|----------------|
| `SRAPWriteMusicControlInfoCommand` | `F2` | `10` | `F2` | `0B` | `[0x0B, 0x01, duration (UINT32), titleLen (UINT8), title, artistLen (UINT8), artist]` |
| `SRAPWriteMusicControlStatusCommand` | `F2` | `10` | `F2` | `0B` | `[0x0B, 0x02, status (UINT8), position (UINT16), volume (UINT8), 0x00]` |

### 8.3 Weather, Wi-Fi & Audio
| Class | Fn | Res | Page | Sub | Description / Payload |
|-------|----|-----|------|-----|-----------------------|
| `WriteSRAPAWeatherCommand` | `F5` | `01` | `49` | `01` | Weather response: `[0x01, result?0:1, ...]` |
| `WriteSRAPAWindCommand` | `F5` | `01` | `49` | `02` | Wind response: `[0x02, result?0:1, direction×10 (UINT16), speed...]` |
| `ReadSRAPWifiStateCommand` | `F1` | `01` | `F2` | `01` | Read Wi-Fi connection/enable state |
| `WriteSRAPWifiScanOnCommand` | `F1` | `01` | `F2` | `00` | Enable Wi-Fi scan: `[0x02, 0x00, ...]` |
| `WriteSRAPWifiScanOffCommand` | `F2` | `01` | `F2` | `00` | Disable Wi-Fi scan: `[0x02, 0x01, ...]` |
| `WriteSRAPAudioControlCommand` | `F2` | `01` | `46` | `03` | `[0x03, input, output]` |
| `WriteAudioPermissionCommand` | `F2` | `01` | `46` | `08` | `[0x08, result?1:2]` |

### 8.4 Group Track & Navigation
| Class | Fn | Res | Page | Sub | Description / Payload |
|-------|----|-----|------|-----|-----------------------|
| `ReadSRAPGroupTrackStateCommand` | `F1` | `01` | `45` | `01` | Query group track state |
| `ResponseSRAPGroupTrackStateCommand` | `F5` | `01` | `45` | `01` | `[0x01, running?1:0, groupTrackId (UINT32), thisBc]` |
| `SRAPWriteEnterGroupTrackCommand` | `F2` | `01` | `46` | `01` | `[0x01, 0x00, groupTrackId (UINT32), ...]` |
| `SRAPResponseEnterGroupTrackCommand` | `F5` | `01` | `46` | `01` | `[0x01, result?1:2, groupTrackId (UINT32), ...]` |
| `SRAPWriteExitGroupTrackCommand` | `F2` | `01` | `46` | `02` | `[0x02, 0x00, groupTrackId (UINT32), ...]` |
| `WriteSRAPNavigationMemberCommand` | `F2` | `01` | `46` | `05` | `[0x05, 0x01, lon×1e5 (SINT32), lat×1e5 (SINT32), tid (UINT32)]` |
| `WriteSRAPNavigationGatherLocationCommand` | `F2` | `01` | `46` | `06` | `[0x06, 0x01, tid (UINT32)]` |
| `WriteSRAPNavigationRouteCommand` | `F2` | `01` | `46` | `07` | `[0x07, 0x01, tid (UINT32)]` |
| `WriteSRAPGroupTrackOwnerInfoCommand` | `F2` | `01` | `47` | `00` | Chunked owner info payload |
| `WriteSRAPGroupTrackInteractionCommand` | `F2` | `01` | `48` | `00` | `[0x01, from (UINT32), to (UINT32)]` |

### 8.5 Activation, Diagnostics, Power & Accessories
| Class | Fn | Res | Page | Sub | Description |
|-------|----|-----|------|-----|-------------|
| `ReadSRAPActivateInfoCommand` | `F1` | `10` | `F3` | `04` | Read activation status |
| `WriteSRAPActivatedCommand` / `Deactivation` | `F2` | `10` | `E1` | `03` | Set activation state (`1`=active, `2`=inactive) |
| `ReadSRAPPrivilegedModeStateCommand` | `F1` | `10` | `F3` | `05` | Read factory/privileged mode state |
| `WriteSRAPPrivilegedModeOn/OffCommand` | `F2` | `10` | `E4` | `01` | Enable/disable privileged mode (requires factory password) |
| `SRAPWriteAppCompileInfoCommand` | `F2` | `10` | `F3` | `09` | Send app build/compile version (`1900`, `1`) |
| `SRAPWriteBluetoothInfoCommand` | `F2` | `01` | `F2` | `04` | Send phone Bluetooth name and device model |
| `WriteSRAPPowerPhaseCommand` | `F2` | `01` | `F2` | `12` | Toggle power-phase reporting |
| `ReadSRAPBondedShifterCommand` | `F1` | `01` | `F2` | `11` | Query bonded electronic shifter |
| `WriteSRAPBondedKeyCommand` | `F2` | `01` | `F2` | `11` | Write shifter bond key |
| `ReadSRAPShiftingAccountCommand` / `Write` | `F1/F2` | `22` | `E4` | `0D` | Shifting account UID |
| `ReadSRAPShiftingAuthorizationCommand` / `Write` | `F1/F2` | `22` | `E4` | `0C` | Shifting authorization (uses `CRC.shiftingAuthorization`) |
| `ReadSRAPErrorCodeCommand` | `F1` | `01` | `32` | `00` | Read crash/error statistics |
| `ReadSRAPShiftingErrorCodeCommand` | `F1` | `01` | `32` | `00` | Read shifting error codes |
| `ReadBikeLightInfoCommand` / `Pro` | `F1` | `23` | `E2` | `00` | Read smart light info (`[0x02]` / `[0x03]`) |
| `SRAPWriteFECUserConfigCommand` | `F2` | `11` | `37` | `00` | Trainer user weight, bike weight, wheel size |
| `SRAPFECE5ReadPowerCommand` | `F1` | `11` | `E5` | `00` | Read trainer power (`[0x0B]`) |
| `ReadSRAPVirtualGearCommand` | `F1` | `11` | `E5` | `0E` | Read virtual shifting gear |
| `ReadSRAPOnelapKeyStateCommand` / `Write` | `F1/F2` | `11` | `E5` | `12` | Read/write Onelap key state |
| `SRAPWriteRoadSenseStateOn/OffCommand` | `F2` | `11` | `E5` | `00` | Toggle trainer road-sense (`[0x07, 1/0, ...]`) |
| `ReadT600ExperienceCommand` | `F1` | `10` | `F2` | `05` | T600 trainer experience flag |

---

## 9. Minimal Custom Client Implementation Checklist

1. **Connect & Setup:** Scan for service `8CE5CC01-0A4D-11E9-AB14-D663BD873D93`, connect, request high MTU (247–512), enable notifications on `CC05` and `CC06`.
2. **Handshake:** Write `80 F1 01 01 00 00 00 00 00 00 00 00 00` to `CC05`, parse `primaryNodeAddress = resp[4] & 0x7F`.
3. **Sync Time (optional):** Write timestamp (`F2 10 E1`, sub `0x04`) and timezone (`F2 10 E1`, sub `0x05`).
4. **Notifications (offline, zero `INTERNET` permission):** Listen via Android `NotificationListenerService` and write `PAGE_ID_44` packets to `CC05`.
5. **Download Rides:** Run `SyncStart` → `FileList(4 or 9)` → `TransformStart` → `FileInfo(Read)` → receive `PAGE_ID_26` chunks on `CC06` → verify CRC → `TransformComplete` → `SyncEnd`.
6. **AGNSS Update:** Fetch the Allystar ephemeris binary separately, then run `TransformStart` → `FileInfo(Write, type=8)` → stream `PAGE_ID_26` chunks on `CC06` → `TransformComplete`.
