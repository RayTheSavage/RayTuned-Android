<div align="center">

<img src="docs/assets/raytuned-icon.png" alt="RayTuned App Icon" width="110" />
<br />
<img src="docs/assets/raytuned-wordmark.png" alt="RayTuned" width="320" />

### Open-Source Android Performance Logger, Virtual Dyno & ECU Flash Tool for Subaru

[![Platform](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)](https://developer.android.com)
[![Language](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![License](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)
[![Tests](https://img.shields.io/badge/Unit%20Tests-278%20Passing-brightgreen.svg)](#building-from-source)

*High-speed 100 Hz CAN logging · Single-pass ROM Read, Write & Boot-Loop Recovery · Live Launch Control & Flex Fuel · Virtual Dyno · Drag Timer · Diagnostics*

</div>

---

## Overview

**RayTuned** is an open-source Android tuning companion built for Subaru enthusiasts. Designed with an OLED cockpit interface inspired by dedicated handheld tuners, RayTuned brings high-speed **SUBUDS** RAM logging, **ECU ROM reading/flashing/recovery**, **on-the-fly Launch Control RPM adjustment**, **read-only Flex Fuel telemetry**, a physics-based **Virtual Dyno**, a **GPS/OBD Drag Timer**, and **DTC Diagnostics** straight to your phone.

> [!NOTE]
> **Off-road & closed-course use only.** Always keep a verified stock ROM backup before flashing, and maintain ≥ 12.0 V battery voltage (battery tender recommended) during any ECU write.

---

## Screenshots

| Live OLED Gauges *(2020 WRX)* | Interactive Log Chart | ECU Read & Flash *(3m 19s Verified)* |
| :---: | :---: | :---: |
| ![Live Gauges](docs/screenshots/app-live.jpg) | ![Log Chart](docs/screenshots/app-chart.png) | ![ECU Read & Flash](docs/screenshots/app-tune-flash.jpg) |

| Connect & Adapters | Virtual Dyno & Drag Timer | Diagnostics & Emissions Readiness |
| :---: | :---: | :---: |
| ![Connect](docs/screenshots/app-connect.png) | ![Virtual Dyno](docs/screenshots/app-dyno.png) | ![Codes & Readiness](docs/screenshots/app-codes.jpg) |

---

## Key Features

### Live Cockpit & High-Speed Logging
- **Hybrid UDS `0x2A` + `0x22` Fast Logging:** Streams priority transient channels (RPM, Boost, Knock, Timing, Throttle) at **100 Hz CAN resolution** (10 ms) with concurrent **50 ms overflow polling** for temps, trims, and DAM.
- **Clean, Honest Telemetry:** Automatically deduplicates unchanged ECU RAM frames so CSV logs stay compact and sample rates reflect true unique ECU updates.
- **Accessport-Style OLED Gauges:** Switch between **2-Col**, **3-Col**, and **Big-6** layouts with live **Min / Max peak hold**, one-tap **Reset**, and alert coloring for Knock, DAM, Boost, and Coolant Temp.
- **Your Units:** Pick °F / °C, psi / bar / x100 kPa / kPa, mph / km/h, ft-lb / Nm, and mi / km under **Units**, or tap a gauge to switch on the fly. Logs keep their original units.
- **23-Channel Pro Tuner Defaults:** Curated defaults out of the box (turbo defaults for WRX/FXT/Levorg; NA defaults for BRZ/FR-S/86). Custom gauge edits persist cleanly across restarts.
- **Built-in Log Tools:** Export RomRaider/Datazap/MegaLogViewer-compatible CSVs (VIN stripped on share), view interactive multi-panel **Log Charts**, run automated **Log Checks** (knock, AFR, boost overshoot), and update SUBUDS definitions directly from GitHub in one tap.

### ECU ROM Backup, Flashing & Recovery
- **Fast 3.98 KB Single-Pass ROM Read:** Reads a full 2.5 MB 2019–2021 WRX ROM in ~2.5 min over USB (~6–7 min over OBDX Bluetooth) with automatic checksum and header marker verification.
- **Direct Tune Import (`.bin`):** Import emailed tunes straight from Downloads or Google Drive with size, plaintext, encryption, calibration ID, and checksum validation.
- **VIN-Grouped ROM Library & Notes:** Tag saved ROMs (e.g., *"Stock Backup"*, *"93oct Stage 1 Rev3"*) with sidecar metadata (never modifying `.bin` bytes), auto-grouped by VIN with a prominent **VIN-mismatch warning** before flashing.
- **Automatic Checksum Repair & Hardware Verification:** Repairs ROM checksums before every flash and verifies the ECU's internal hardware checksum (`0x0202`) afterward.
- **Boot-Loop Recovery Flash:** Recovers Hitachi SH72543R/SH72544R and Denso SH72531 ECUs stuck in their onboard kernel after an interrupted flash.
- **Pre-Flash & Post-Flash Safety:** Live battery voltage banner inside Write/Recovery dialogs (blocks below `12.0 V`), engine-off enforcement, and a one-shot post-flash ignition key-cycle confirmation dialog.

### Live ROM Features *(WRX, Forester XT, BRZ / FR-S / 86)*
- **On-the-Fly Launch Control RPM (No Reflash Required):**
  - **2015–2021 Manual WRX:** Supports both **Kind A** (single launch RPM, `00 03 48`–`00 03 4D`) and **Kind B** (per-map launch RPM for 2-map / 4-map tunes, `00 03 37`–`00 03 47`) — **both confirmed on a real 2020 WRX**.
  - **2013–2020 Manual BRZ / FR-S / 86 *(Beta, untested on a real car)*:** Supports **Kind C** per-map launch RPM over UDS `0x23`/`0x3D` (`000E5700`, `FFF8FF98`, and KEPT RAM).
  - Enforces engine running (`> 500 RPM`), car stopped (`0 mph`), dynamic ECU-reported min/max limits, 50 RPM steps, readback confirmation, and strict code-level address whitelisting.
- **Read-Only Flex Fuel / Ethanol Content *(Beta, untested on a real car)*:**
  - Auto-detects RayTuned Flex Fuel ROMs on **2015–2021 WRX (MT & CVT)** and **2014–2018 Forester XT (CVT)** via `0xA8` (`00 03 30`–`00 03 35`), and on **US 2013–2020 BRZ / FR-S / 86 (MT & AT)** (`ZA1JB01C`, `ZA1JD00C`, `ZA1JF40C`, `ZA1JK00C`, `ZA1JN10C`, `ZA1JN20C`, `ZA1JS10C`, `ZA1JV00C`, `ZA1JB01D`, `ZA1JF00D`, `ZA1JV01D`) via UDS `0x23` (`000EE000` / `FFF8FFB6`). Stays completely hidden on non-flex tunes.
  - Displays live **Ethanol %**, **Sensor Status** (with 2-second debounced sensor-lost and over-limit warnings), **Ethanol Map Mix %**, **Fuel Added vs E10**, and expandable **Voltage / CAN Slot (or CAN Box status on BRZ/86)** details.
  - Logs all 6 channels on the slower `0xF300` overflow poll so they never take a 100 Hz fast-logging slot.

### Performance & Diagnostics
- **Virtual Dyno:** Physics-based road dyno with SAE J1349 atmospheric correction, exact 5,252 RPM WHP/WTQ crossover, **automatic gear detection** from logged/live RPM + Vehicle Speed, local-linear Gaussian regression (immune to Bluetooth timestamp bunching), DBW Accelerator Pedal + Throttle Position pull detection, before/after overlay, and shareable dyno slips.
- **Drag Timer:** GPS + OBD run timer for `0–60 mph`, `1/8 mile`, `1/4 mile`, and `60–130 mph` with run history.
- **Diagnostics (Codes Tab):** Read and clear stored, pending, and permanent DTCs with freeze-frame and readiness monitor details.

---

## Supported Vehicles

| Vehicle | Engine / ECU | Logging | ROM Read | ROM Write & Recovery | Real-Car Status |
|---|---|---|---|---|---|
| **2015–2018 Subaru WRX (VA)** *(6MT & CVT / JDM S4)* | FA20DIT 2.0T · Hitachi SH72543R (2.0 MB) | SUBUDS (`0x2A` + `0x22`) | Yes (USB & BT) | Yes (USB) + Checksum + Recovery | Protocol shared w/ tested 2020 WRX |
| **2019–2021 Subaru WRX (VA)** *(6MT & CVT / JDM S4)* | FA20DIT 2.0T · Hitachi SH72544R (2.5 MB) | SUBUDS (`0x2A` + `0x22`) | Yes (USB & BT) | Yes (USB) + Checksum + Recovery | **Verified on real 2020 WRX (`LF9G002T`)** |
| **2014–2018 Subaru Forester XT (SJ)** | FA20DIT 2.0T · Hitachi SH72543R (2.0 MB) | SUBUDS (`0x2A` + `0x22`) | Yes (USB & BT) | Yes (USB) + Checksum + Recovery | Protocol shared w/ VA WRX |
| **2015–2020 Subaru Levorg (VM)** *(JDM / AUDM / EDM)* | FB16DIT / FA20DIT · Hitachi SH7254x (2/2.5 MB) | SUBUDS (`0x2A` + `0x22`) | Yes (USB & BT) | Yes (USB) + Checksum + Recovery | Protocol shared w/ VA WRX |
| **2013–2020 BRZ / FR-S / GT86 (Gen 1)** | FA20D 2.0L NA · Denso SH72531 (1.25 MB) | SUBUDS (`H4NA`) + OBD-II | Yes (USB & BT) | Yes (USB) + Checksum + OBK Recovery | FastECU-ported; awaiting real-car test |
| **2015–2021 Subaru WRX STI (VA)** | EJ257 2.5T · Denso SH7058 (1.0 MB) | OBD-II | No | No | Logging & DTCs only |
| **2022+ Subaru WRX (VB)** | FA24DIT 2.4T · Renesas RH850 (4.0 MB) | SUBUDS + Mode 22 | In Dev | No | Logging & DTCs |
| **2022+ BRZ / Toyota GR86 (Gen 2)** | FA24D 2.4L NA · Denso (4.0 MB) | OBD-II | No | No | Logging & DTCs only |
| **Other Subarus** *(Forester NA, Outback, Impreza, Legacy, XV)* | Various | OBD-II | No | No | Logging & DTCs only |

---

## Supported Adapters

| Adapter | Connection | Fast Logging (`0x2A` + `0x22`) | ROM Read | ROM Write & Recovery | DTCs |
|---|---|---|---|---|---|
| **OBDX Pro VX** *(Recommended)* | USB (Native DVI) | ✓ 100 Hz CAN + 50 ms overflow | ✓ Fast 3.98 KB | ✓ Yes | ✓ |
| **OBDX Pro VX** | Bluetooth (Native DVI) | ✓ 100 Hz CAN + 50 ms overflow | ✓ Fast 3.98 KB | ✗ Disabled for safety | ✓ |
| **Tactrix OpenPort 2.0** | USB-OTG | ✓ SUBUDS & OBD-II | ✓ Yes | ✓ Yes | ✓ |
| **ELM327 / STN** *(OBDLink MX+/LX, vLinker)* | Bluetooth | Standard OBD-II / `0xA8` only | ✗ No | ✗ No | ✓ |

---

## Safety Architecture

- **Wired USB Required for Flashing:** ROM writes and recovery flashes are strictly blocked over Bluetooth — a dropped wireless packet mid-erase will never be risked.
- **Pre-Flight Protections:** Every flash verifies engine off (`≤ 50 RPM`), battery voltage (`≥ 12.0 V`), ECU family identity (`0x6000` marker on normal write), ROM size, plaintext validity, and checksums before erasing a single byte.
- **Strict RAM Write Whitelisting:** Service `0xB8` writes (WRX) and `0x3D` writes (BRZ/86) are hard-coded in [LaunchRpm.kt](app/src/main/java/com/raytunes/protocol/LaunchRpm.kt) to **only** allow the detected Launch Control addresses (`00 03 48`–`49` for Kind A, `00 03 40`–`47` for Kind B, `KEPT + 4..11` for Kind C) — never arbitrary ECU RAM. Flex Fuel (`00 03 30`–`35` / `000EE000` / `FFF8FFB6`) is strictly read-only.
- **Zero ROMs Shipped:** No copyrighted factory ROM images are included in the app or repository (`*.bin`, `*.hex`, `*.rom` are git-ignored).
- **Privacy First:** Shared CSV logs strip the VIN from `.meta.json`, and diagnostic reports mask the VIN.

---

## Building from Source

### Requirements
- Android Studio (Ladybug / Hedgehog+) or JDK 17–21 + Android SDK 34
- Android device running **Android 8.0 (API 26)** or newer

### Build & Test
```bash
git clone https://github.com/RayTheSavage/RayTuned-Android.git
cd RayTuned-Android

# Run all 278 unit tests
./gradlew testDebugUnitTest

# Build debug APK
./gradlew assembleDebug

# Install directly to a USB-connected Android device
./gradlew installDebug
```

The built APK is output to `app/build/outputs/apk/debug/app-debug.apk`.

---

## Project Structure & Technical Docs

| Path | Description |
|---|---|
| `app/src/main/java/com/raytunes/transport/` | Adapter drivers: OBDX Pro VX DVI (USB & BT), Tactrix OpenPort 2.0, SLCAN, ELM327/STN |
| `app/src/main/java/com/raytunes/protocol/` | ISO-TP, OBD-II, SUBUDS (`0x2A` + `0x22`), SSM, `LaunchRpm` (Kind A & B), `FlexFuel` |
| `app/src/main/java/com/raytunes/rom/` | Seed/key security, FastECU Feistel flash ciphers, checksums, ROM importer & VIN metadata store |
| `app/src/main/java/com/raytunes/session/` | `EcuSession`, Hitachi SH7254x & Denso SH72531 readers/flashers, pre-flight checks |
| `app/src/main/java/com/raytunes/perf/` | `VirtualDyno` physics engine, `DynoSession`, `DragTimer` |
| `app/src/main/java/com/raytunes/logging/` | CSV writer/reader, `LogCheck`, `MafAssist`, `LogShare` |
| `app/src/main/java/com/raytunes/ui/` | Jetpack Compose Material 3 OLED UI screens |
| `app/src/main/java/com/raytunes/sim/` | `SimulatedEcu` for offline unit testing (OBD-II, SSM, Launch Control A/B, Flex Fuel) |

**Deep-Dive Documentation:**
- [RAYTUNED_SUPPORT.txt](RAYTUNED_SUPPORT.txt) — Full vehicle, adapter, and feature matrix
- [FAST_LOGGING.md](FAST_LOGGING.md) — Hybrid `0x2A` 100 Hz + `0x22` overflow logging architecture
- [ECU_READ_WRITE_OBDX_2019_2021.md](ECU_READ_WRITE_OBDX_2019_2021.md) — Hitachi SH7254x read/write/recovery protocol notes
- [HITACHI_BOOTLOADER_READ.md](HITACHI_BOOTLOADER_READ.md) — Single-pass 3.98 KB bootloader read design
- [OBDX_DVI.md](OBDX_DVI.md) — Native OBDX Pro VX DVI framing & hardware CAN filtering
- [LOG_FORMAT.md](LOG_FORMAT.md) — CSV + `.meta.json` log specification

---

## Credits & License

RayTuned is licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE).

- **Bootloader Protocols, Seed/Key & Flash Ciphers:** Hitachi SH72543R/SH72544R and Denso SH72531 CAN bootloader sequences, Feistel seed/key algorithms, and 4-round payload ciphers are derived from **[FastECU](https://github.com/miikasyvanen/fastecu)** (GPL-3.0).
- **SUBUDS Logger Definitions:** Built-in `DIT_Logger_SUBUDS.xml` and `H4NA_Logger_SUBUDS.xml` (and one-tap GitHub updates) are from **[subaru-dit-defs](https://github.com/Jengacat/subaru-dit-defs)** and **[subaru-h4na-defs](https://github.com/Jengacat/subaru-h4na-defs)** by **Jengacat** and contributors (GPL-3.0).

*RayTuned is an independent open-source project and is not affiliated with Subaru Corporation, Denso, Hitachi, COBB Tuning, or Tactrix. Use at your own risk.*
