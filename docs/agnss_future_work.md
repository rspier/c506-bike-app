# AGNSS Data Sources & Converter (Future Work)

`C506 Bridge` intentionally stays **100% offline** (no `INTERNET` permission in `AndroidManifest.xml`). It includes an offline AGNSS uploader (`C506AgnssUploader.kt`, SRAP `fileType=8`) and a companion PC script (`tools/fetch_agnss.py`, without hardcoded API keys).

This note captures what is currently known about fetching or generating Allystar AGNSS `.bin` files for the Magene C506, and what it would take to build an independent converter.

## Known Endpoints

From analysis of `OnelapFit_1.9.4`:
- Primary endpoint: `GET https://api-fitness.rfsvr.com/api/v1/app/config/allystar_agnss/download` (`fileType=8`, `OFFLINE_AGNSS`)
- Legacy / regional endpoints: `api/v1/app/device/config/agnss`, `indoor/v1/app/config/agnss`, `indoor/v1/app/config/techtotop_agnss`
- Auth & parameters: requires `nonce` / `timestamp` / `sign` (MD5 with Magene's API key), device metadata (`manufacturerID`, `modelID`, `version`, `spu_id`, `spu_version`, `hardwareVersion`, `spuConfigureCode`, `sn`, `deviceName`, `manufacture_id`), and optional `Authorization` / `Onelap-Region`.

## Alternate Sources

There is **no public, unauthenticated drop-in URL** for the Allystar binary `.bin` file expected by the C506:
- **Allystar's own A-GNSS servers** (e.g., `fcd.allystar.com`) are proprietary and require partner/commercial credentials.
- **Public GNSS ephemeris archives** exist and are free:
  - NASA CDDIS: <https://cddis.nasa.gov/archive/gnss/data/daily/> (RINEX / SP3 broadcast ephemeris)
  - ESA Navigation Office: <http://navigation-office.esa.int/products/gnss-products/>
  - US Coast Guard GPS almanac
- However, these publish standard formats (RINEX, SP3, almanac), **not** Allystar's proprietary binary `.bin` format.

## Feasibility of Writing a Converter

### What already exists
- **Wire format documentation:** Allystar's *GNSS Receiver Binary Protocol Specification* (V2.3.6 / V2.3.8) is publicly available as PDFs and documents `AID-*` aiding messages (e.g., `AID-INI`, `AID-PALM-GPS`, `AID-PALM-BD`, `AID-PALM-GAL`, `AID-PALM-QZSS`) with a 2-byte little-endian payload length and a Fletcher-8 (16-bit) checksum.
- **Open-source framing:** [`github.com/jclark/satpulse/gps/lib/asbin`](https://pkg.go.dev/github.com/jclark/satpulse/gps/lib/asbin) implements Allystar binary packet framing and checksum calculation in Go.

### Effort & blockers
1. **Unknown file wrapper / encryption (first blocker):**
   We have not yet inspected a real `.bin` file downloaded from Magene's endpoint. If it is a plain sequence of Allystar `AID-*` frames, conversion is feasible. If it is a proprietary compressed, signed, or encrypted container, that wrapper would need to be reverse-engineered first (and signing could block custom files entirely).
2. **Short-term broadcast ephemeris (medium — ~a weekend):**
   Converting current broadcast ephemeris (from RINEX navigation files) into `AID-EPH` / `AID-PALM-*` messages is mostly bit-packing and unit scaling. Starting with **GPS only** is straightforward; adding GLONASS, Galileo, BeiDou, and QZSS increases complexity because each constellation uses different orbital parameters and time systems.
3. **Multi-day predicted orbits (hard):**
   Offline AGNSS files typically cover 3–14 days. Generating multi-day predictions requires an orbit propagator (gravity harmonics, solar radiation pressure, lunar/solar perturbations, clock drift), or downloading public predicted SP3/orbit products and fitting Keplerian elements per time window.
4. **Validation on the C506:**
   Any outer file header must match what the C506 expects (SRAP `WriteFileInfo` uses hardware-verified **CRC-16/XMODEM**, poly `0x1021`, init `0x0000`), and improvement in time-to-first-fix (TTFF) should be verified on hardware.

## Practical Options
1. **Skip AGNSS:** It only reduces cold-start TTFF by ~20–30 seconds outdoors and is not required for riding, routing, or GPS accuracy.
2. **Fetch externally:** Run `tools/fetch_agnss.py` with your own credentials/key and upload the `.bin` file via `C506 Bridge` (keeping the app offline).
3. **Optional in-app fetch:** Add an `INTERNET`-enabled option (or separate helper app) with a user-supplied URL/key.
4. **Occasional OnelapFit sync:** Use OnelapFit solely to refresh AGNSS while keeping Notification Access, SMS, Call Log, and Contacts permissions revoked.

## Recommended First Step (if pursued)
Capture and inspect one real `.bin` file from Magene's endpoint to determine whether it consists of raw Allystar `AID-*` frames or a wrapped/compressed/encrypted blob.
