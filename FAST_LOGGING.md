# Fast Logging Implementation Guide (100 Hz Hybrid UDS `0x2A` + `0x22` over OBDX Pro VX DVI)

Complete technical specification for achieving **100 Hz live data logging** on **2015–2021 Subaru WRX (FA20DIT, Hitachi SH72543R/SH72544R)** ECUs over an **OBDX Pro VX** (USB or Bluetooth) — written so any desktop/Windows or mobile app can implement the exact working protocol without rediscovering the hardware quirks.

All protocol behaviors and timings below were verified on a real **2020 Subaru WRX (`LF9G002T` / ECU ID `CD29B07087`, stock ROM)** using RayTuned, achieving a **100.1 Hz CAN frame stream** (500 CAN frames/sec across 5 periodic slots, 10.0 ms latency) with **~25 Hz real unique ECU RAM updates** across 23 channels.

> **Important Real-World ECU Refresh Note:** While the Hitachi SH7254x `0x2A` transmitter genuinely pushes all 5 CAN frames every **10.0 ms (100.0 Hz)**, the stock WRX ECU's own internal diagnostic RAM variables (`DIT_Logger_SUBUDS.xml`) only refresh roughly every **~40 ms (~25 Hz)** — meaning 3 out of every 4 raw `0x2A` sweeps contain identical bytes. RayTuned deduplicates unchanged sweeps before writing CSV rows and counting displayed Hz (with a 500 ms KOEO heartbeat), keeping **10 ms timestamp precision** on every real change while avoiding 4x duplicate CSV bloat. Tools that claim "70–100 Hz" either report the raw `0x2A` CAN sweep rate without deduplication or use a custom-patched ROM that logs faster internal RTOS/crank-sync variables.

---

## 1. Why normal logging is slow — and how we reach 100 Hz

### Measured baseline on a real 2020 WRX (`LF9G002T`)

| Method | Connection | Rate | Time / sample | Bottleneck |
|---|---|---:|---:|---|
| Plain `0x22` SUBUDS (20–24 params, 5–6 CAN frames) | USB (DVI) | **21–25 Hz** | ~42 ms | ECU `0x22` tick (~18 ms `tx→ff`) + 4–5 CFs (~21 ms) |
| Plain `0x22` SUBUDS (1 param, 1 CAN frame) | USB (DVI) | **~48 Hz** | 20.5 ms | Single ECU `0x22` tick; no Flow Control / CFs |
| Plain `0x22` SUBUDS (20–24 params, 5–6 CAN frames) | Bluetooth (DVI) | **2–12 Hz** | 81–165 ms | 2 BT round-trips (~40 ms + ~40 ms) + dropped CFs |
| **Hybrid UDS `0x2A` (5 slots) + `0x22 F300` overflow** | **USB / BT (DVI)** | **100.0 Hz** | **10.0 ms** | **ECU pushes 8-byte CAN frames every 10.0 ms on `0x771–0x775` with zero per-sample requests** |

### Why standard `0x22` polling hits a wall
1. **Android/PC USB I/O is NOT the bottleneck:** Sending a Flow Control frame (`30 00 00`) takes `< 1 ms` over USB (`0.6 ms` measured). Writing a lower-level USB driver alone cannot break ~25 Hz on multi-frame `0x22`.
2. **The ECU's UDS `0x22` task runs on a ~20 ms cadence:** Every multi-frame `22 F300` sample pays ~18–20 ms for `TX → First Frame` plus ~21 ms for `Flow Control → Consecutive Frames` (~41 ms total). Over classic Bluetooth SPP, each hop adds another ~20 ms (~81 ms = 12 Hz max, plus CF drops).
3. **The breakthrough — UDS Service `0x2A` (`ReadDataByPeriodicIdentifier`):**
   - Unlike `0x22` (one request per sample), `0x2A` instructs the ECU to **push 8-byte raw CAN frames continuously every 10.0 ms (100.0 Hz)** on dedicated CAN IDs **`0x771–0x775`**.
   - **Zero per-sample requests, zero ISO-TP segmentation, zero Flow Control.**
   - Works over both **USB** and **Bluetooth** (one-way push removes the Bluetooth round-trip ceiling).
   - Because `0x2A` is hardware-capped at **5 simultaneous slots**, we run a **hybrid** architecture:
     - **Top 5 priority contiguous RAM windows** (~8–10 fast transient params: RPM+MAF, Throttle+Timing, Boost, Feedback Knock, STFT+AFR) stream at **100.0 Hz** via `0x2A` (`0xF200–0xF204` on `0x771–0x775`).
     - **All remaining overflow parameters** (Coolant, IAT, LTFT, DAM, FLK, Fuel Rail, Target Boost, WGDC, EGR, Battery V, etc.) are packed into `0xF300` (`0x22`) and refreshed concurrently on `0x7E0/0x7E8` every **50 ms (~16–20 Hz)** inside the same `10 03` diagnostic session.

---

## 2. Layer 1 — OBDX Pro VX DVI Transport (Binary Raw CAN)

Do **not** use ELM327 text mode for `0x2A`: ELM mode is strictly request/response and cannot receive unsolicited 100 Hz frames on `0x771–0x775` while concurrently polling `0x7E8`. Use the OBDX Pro VX's native binary **DVI** mode.

### 2.1 Wire framing
Every DVI frame is:
```text
[cmd: 1B] [len: 1B] [data: len bytes] [checksum: 1B]
checksum = ~(cmd + len + sum(data)) & 0xFF   // one's complement of 8-bit sum
```
- `0x10` = TX one raw CAN frame: `data = [canId_BE: 4B][payload: 0..8B]` (`len <= 12`).
- `0x08` = RX one raw CAN frame pushed asynchronously by the VX: `data = [canId_BE: 4B][payload: 0..8B]`.
- `0x31` = Protocol / networking control.
- `0x34` = Bus config & hardware CAN acceptance filters.
- `0x24` = Options.
- `0x22` = Adapter info (liveness probe).
- `0x25` = Reset (**AVOID** — re-enumerates USB CDC and breaks subsequent opens).

### 2.2 Entering DVI mode (cold-boot safe)
1. Open USB CDC virtual COM port (STM32 VID `0x0483`, PID `0x5740`, nominal 115200 8N1; **assert RTS=true and DTR=true** or CDC stays silent) or classic Bluetooth SPP (`00001101-0000-1000-8000-00805F9B34FB`).
2. Start a dedicated **blocking** background RX reader thread (never poll `available()` with `sleep()`).
3. Switch ELM text mode → DVI binary mode with ASCII commands (do **not** send `ATZ`/`ATWS` before `DXDP1` — a reset reboots for 1–2 s and swallows `DXDP1`):
   ```text
   (sleep 150 ms)
   "ATE0\r"    (sleep 90 ms)   // echo off
   "ATAR\r"    (sleep 50 ms)   // auto-receive
   "DXDP1\r"   (sleep 160 ms)  // switch to DVI binary mode
   ```
4. Confirm binary mode by sending firmware/model probes:
   - `22 02 01 01 D9` (`cmd=0x22, data=[0x01, 0x01]`)
   - `22 02 01 02 D8` (`cmd=0x22, data=[0x01, 0x02]`)
   - Wait up to 1.2 s for any valid checksummed DVI frame.
5. **CRITICAL parser resync rule:** Leftover ELM ASCII acks (`E0\r\nOK\r\n>OK\r\n>`) sit ahead of the first binary reply. Because a raw CAN DVI frame never has `len > 12`, **treat any `len > 12` as desync and advance `pos += 1` immediately** (do not wait for `len` bytes or the parser stalls forever). On checksum mismatch, also advance `pos += 1`.

### 2.3 Configuring HS-CAN 500k + hardware acceptance filters
Send these DVI frames in order (**enable networking LAST**; ~20 ms spacing between config frames):

```text
31 02 01 02 C9      // Protocol = HS-CAN
34 02 15 06 AE      // Bitrate = 500 kbit/s
34 02 0F 00 BA      // TX auto-formatting OFF (raw CAN)
34 02 0B 00 BE      // RX auto-processing OFF (raw CAN)
34 02 0E 00 BB      // Padding OFF (host pads to 8 bytes)
24 02 01 00 D8      // Network write-response status OFF
```

Install **hardware acceptance filters** (`cmd=0x34`, 17-byte data):
```text
data = [
  0x00, slot,               // filter slot index (0, 1, 2, 3...)
  0x00,                     // FRAME_TYPE_11BIT
  0x00,                     // FILTER_TYPE_PASS
  0x01,                     // FILTER_STATUS_ON (0x00 = OFF)
  id3, id2, id1, id0,       // 32-bit big-endian CAN ID pattern
  m3,  m2,  m1,  m0,        // 32-bit big-endian CAN ID mask
  0x00, 0x00, 0x00, 0x00    // flow-control ID (unused in raw mode)
]
```
Install 4 slots (the VX passes **no** RX frames without acceptance filters):
- **Slot 0:** `id = 0x000007E8`, `mask = 0x000007FF` (2015–2021 engine ECU diagnostic replies)
- **Slot 1:** `id = 0x000007AA`, `mask = 0x000007FF` (2022+ RH850 UDS replies)
- **Slot 2:** `id = 0x0000076B`, `mask = 0x000007FF` (2022+ central gateway)
- **Slot 3:** **`id = 0x00000770`, `mask = 0x000007F0`** (single masked filter capturing **all** Subaru `0x2A` periodic IDs `0x770..0x77F`, i.e. `0x771–0x775`!)

Then enable networking:
```text
31 02 02 01 C9      // Networking ON
```

### 2.4 Dual-channel RX routing & thread-safe TX (CRITICAL!)
- **Separate RX queues:** In the DVI frame parser (`cmd == 0x08`):
  - If `(canId & 0x7F0) == 0x770`: push to **`periodicQueue`** (NEVER into the diagnostic `isoTpQueue`!).
  - Else if `canId` is in `{0x7E8, 0x7AA, 0x76B}`: push to **`isoTpQueue`**.
  - Keeping `0x77x` isolated from `0x7E8` lets the background `0x22 F300` refresher (and `2A 04` / `2C 03` / `10 01`) run over ISO-TP on `0x7E0/0x7E8` **concurrently** while `0x771–0x775` streams at 100 Hz with zero interference!
- **Synchronize TX writes:** Put a mutex/lock around the serial port `write()` so concurrent `0x22 F300` TX and `3E 80` keep-alives cannot interleave bytes on the wire.
- **Clean close:** Send `31 02 02 00 CA` (networking OFF), sleep 20 ms, send `31 02 06 00 C6` (switch DVI → ELM), then close the port. Never send `0x25`.

---

## 3. Layer 2 — Confirmed Hitachi SH7254x UDS `0x2A` Protocol & Hardware Quirks

Every fact below was experimentally verified on a real **2020 WRX (`LF9G002T`)**:

1. **UDS `0x2A` requires SecurityAccess Level 5 (`0x27 05` / `0x27 06`) inside Extended Session (`10 03`):**
   - Without `0x27`, `2C 02 F200` succeeds (`6C 02 F2 00`), but `2A 03 00` returns **`7F 2A 33`** (`securityAccessDenied`).
   - Unlocking **Level 5** (`27 05` → 4-byte seed → `27 06 <key>` → `67 06`) unlocks `0x2A` cleanly — **both with ignition ON (engine off) AND with the engine running!**
   - Level 5 is the read-only memory/diagnostic level (stays in `10 03`, never enters programming session `10 02`, never touches flash).
2. **Exact 5-slot hardware limit:**
   - Starting `2A 03 00`, `01`, `02`, `03`, `04` all return **`6A`**.
   - Starting a 6th slot (`2A 03 05`) returns **`7F 2A 22`** (`conditionsNotCorrect`).
   - Hard cap = **5 simultaneous `0x2A` periodic DIDs (`0xF200–0xF204`)**.
3. **One PDID per `2A 03` request:**
   - Sending multiple PDIDs in one request (`2A 03 00 01 02 03`) returns **`7F 2A 31`** (`requestOutOfRange`).
   - Send them **one at a time**: `2A 03 00` → `6A`, `2A 03 01` → `6A`, ..., `2A 03 04` → `6A`.
4. **Each PDID transmits on its own consecutive CAN ID (`0x771 + pdidIndex`):**
   - `0xF200` (`00`) → CAN ID **`0x771`**
   - `0xF201` (`01`) → CAN ID **`0x772`**
   - `0xF202` (`02`) → CAN ID **`0x773`**
   - `0xF203` (`03`) → CAN ID **`0x774`**
   - `0xF204` (`04`) → CAN ID **`0x775`**
   - Exact transmission rate: **100.0 Hz (`10.0 ms` period)** per active PDID.
5. **CRITICAL QUIRK — One contiguous RAM block per `0xF2xx` PDID (up to 7 bytes):**
   - Even though `2C 02 F200` accepts multiple disjoint `(addr, len)` ranges (`6C 02 F2 00`), the ECU's `0x2A` periodic transmitter **only reads ONE contiguous block starting at `range[0].address`** (length = sum of range lengths, max 7 bytes) and **ignores `range[1+]`**!
   - If you pack disjoint addresses into one `0xF2xx`, bytes after `range[0]` silently read adjacent RAM addresses past `range[0].address` and decode garbage.
   - **Rule:** Every `2C 02 F2xx` definition MUST contain **exactly ONE `RamRange(windowStart, windowLen)`** with `windowLen <= 7`.
   - Nearby parameters whose addresses fall within 7 bytes of each other **can** safely share one contiguous window (e.g., on `CD29B07087`: `RPM 0xFFF8C0F8 (2B)` + `MAF 0xFFF8C0FC (2B)` = one 6-byte window `0xFFF8C0F8..FD`; `Throttle 0xFFF8B3E9 (1B)` + `Timing 0xFFF8B3EB (1B)` = one 3-byte window; `STFT 0xFFF8B41F (1B)` + `Lambda 0xFFF8B421 (1B)` = one 3-byte window).
6. **Periodic CAN frame wire layout (8 bytes, unsegmented raw CAN — NO ISO-TP PCI byte):**
   ```text
   Byte 0:     pdidIndex (0x00 for F200 on 0x771, 0x01 for F201 on 0x772, ..., 0x04 for F204 on 0x775)
   Bytes 1..N: contiguous RAM bytes starting at windowStart (N = windowLen, 1..7)
   Bytes N+1..7: unused ECU CAN buffer padding (ignore)
   ```
   A parameter at `addr` (length `L`) inside window `windowStart` sits at:
   `frameOffset = 1 + (addr - windowStart)`, bytes `frame[frameOffset .. frameOffset + L - 1]`.

---

## 4. Layer 3 — Hybrid `0x2A` (100 Hz) + `0x22 F300` (~6 Hz) Algorithm

### 4.1 SecurityAccess Level 5 Feistel Cipher (2015–2021 FA20DIT)
Calibration prefixes: `LF75`, `LF79`, `LF9C`, `LF9D`, `LF9G`, `LF9L` (profile `WRX_FA20_2015_2021` in `app/src/main/java/com/raytunes/rom/EngineSecurity.kt`).
- Request seed: `27 05` → reply `67 05 <s0 s1 s2 s3>` (if all-zero seed, already unlocked).
- 16-round Feistel over 32-byte Level 5 master key (16 big-endian 16-bit round keys `rk[0..15]`, applied in reverse `rk[15 - i]`):
  - Level 5 input byte permutation `O_PERM = [2, 1, 3, 0]`
  - Level 5 output byte permutation `W_PERM = [0, 2, 1, 3]`
  - 32-entry nibble S-box and `rol16(result, 3)` round function `k(s3, s4)` — see exact implementation in `EngineSecurity.kt` (`FeistelCipher`).
- Send key: `27 06 <k0 k1 k2 k3>` → expect `67 06`.

### 4.2 Planning & Packing (`SubUdsPeriodicPlan.build`)
Given selected SUBUDS parameters (each `(key, address32, length)` from `DIT_Logger_SUBUDS.xml`):
1. Sort needs with `length <= 7` by `address` ascending (then `length` descending).
2. **Merge into minimal contiguous `<= 7`-byte windows:**
   - Start `curStart = first.address`, `curEnd = first.address + first.length - 1`.
   - For each next need `n`: if `max(curEnd, nEnd) - curStart + 1 <= 7`, extend `curEnd`; else emit `RamRange(curStart, curEnd - curStart + 1)` and start a new window.
3. **Select up to 5 windows for 100 Hz `0x2A`:**
   - If `windows.size <= 5`: **all** windows go to `0x2A` (`overflowNeeds = empty`, pure 100 Hz!).
   - If `windows.size > 5`: score each window by `sum(priorityWeight[member]) + memberCount * 15` (prioritizing `RPM`, `Boost`, `FBK`, `Timing`, `Throttle`, `MAF`, `Fuel Rail`, `AFR/Lambda`, `FLK`, `WGDC`, `Target Boost`, `STFT`), pick the **top 5 windows**, and sort them by address into `0xF200..0xF204`.
4. **Overflow packing (`0xF300..`):**
   - Put every parameter from the remaining windows into a standard multi-range `SubUds` `0x22` plan (`0xF300`, `0xF301`, ... — `0x22` *does* honor all disjoint ranges inside `0xF300`!).

### 4.3 Startup sequence (all over ISO-TP `0x7E0 → 0x7E8`)
```text
1. 10 03                                    -> 50 03 ...          (Extended session)
2. 27 05 / 27 06 <key>                      -> 67 06              (Level 5 unlock)
3. 2A 04                                    -> 6A                 (Stop any stale periodic schedule)
4. 2C 03                                    -> 6C 03              (Clear all dynamic DIDs)
5. For i in 0 until pdids.size (max 5):
     2C 02 F2 0i 14 <addr4> <len1>          -> 6C 02 F2 0i        (ONE contiguous <= 7B range!)
6. If overflowPlan != null:
     For each F3xx in overflowPlan:
       2C 02 F3 xx 14 {addr4 len1}...       -> 6C 02 F3 xx        (Multi-range allowed for 0x22!)
     22 F3 00 [F3 01 ...]                   -> 62 F3 00 <bytes>   (Initial snapshot so sample #1 is complete)
7. Clear periodicQueue
8. For i in 0 until pdids.size:
     2A 03 0i                               -> 6A                 (ONE PDID per request!)
9. Spawn background overflow task (if overflowPlan != null):
     Every 150 ms (tunable down to 40-50 ms on USB):
       22 F3 00 ... -> update thread-safe latestOverflow map
       (This also refreshes the ECU's ~3 s S3 session timer automatically!)
```

### 4.4 Main 100 Hz streaming loop
- Keep `latestFrames[0..k-1]` (latest 8-byte frame per active PDID), `seenMask = 0`, `allMask = (1 << k) - 1`.
- If running pure `0x2A` (no overflow task), send quiet **`3E 80`** (`sendUnacknowledged` on `0x7E0`, single CAN frame `02 3E 80 00 00 00 00 00`, no reply) every **1.0 s** so the ECU's ~3 s S3 timer never expires.
- Pop next frame from `periodicQueue` (with a 600 ms read timeout / 1,000 ms sample deadline):
  - `pdidIdx = frame.data[0]`. Ignore if out of range or `frame.data.size < 1 + windowLen[pdidIdx]`.
  - `bit = 1 << pdidIdx`.
  - Save `latestFrames[pdidIdx] = frame.data`.
  - **Emit a sample immediately when EITHER:**
    1. `(seenMask | bit) == allMask` (all active PDIDs arrived for this 10 ms tick → reset `seenMask = 0`), **OR**
    2. `(seenMask & bit) != 0` AND `latestFrames` has at least one frame for every PDID (a new 10 ms cycle began while one frame from the previous cycle dropped over Bluetooth → reset `seenMask = bit` and emit without stalling!).
  - Merge decoded periodic values with `latestOverflow`, compute any derived parameters (`AFR = lambda * 14.7`, etc.), write CSV row at full **100 Hz**, and throttle UI gauge redraws to ~20–30 fps so the UI thread never bottlenecks logging.

### 4.5 Clean teardown, error recovery & ROM safety
- **Clean stop** (on disconnect, parameter change, DTC read/clear, or before any ROM read/write):
  1. Cancel and await the background overflow `0x22` task first (so it never races on `0x7E0`).
  2. Send `2A 04` → `2C 03` → `10 01` (stops periodic TX, clears dynamic DIDs, returns to Default Session and re-locks SecurityAccess).
  3. Drain `periodicQueue`.
- **Transient vs. permanent fallback:**
  - **Permanent ECU refusal** (`SecurityAccessException`, UDS negative response `NRC != null`, missing PDIDs on initial startup): blacklist `0x2A` for that parameter set and fall back cleanly to standard `0x22 F300` polling.
  - **Transient interruption** (app backgrounded / OS sleep / missed keep-alive / temporary ISO-TP timeout): do **not** permanently blacklist `0x2A` — temporarily use `0x22` for a 3-second cooldown, then automatically restart `0x2A` and return to 100 Hz.
  - **Transport disconnect (`IOException` / `rc=-1`):** propagate immediately so the session disconnects cleanly instead of spinning.
- **Keep OBD-II out of the hot loop:** Map standard OBD parameters (`rpm`, `boost`, `throttle`, `coolant`, `iat`, `stft`, `ltft`, `rail`, `speed`, `lambda`, `maf`, etc.) **and** derived parameter inputs (`afr`, `cmdAfr`, `afrError`, `trimTotal`, `loadGrev`) to their SUBUDS RAM twins so OBD Mode 01 adds **0 ms**.

---

## 5. 2015–2021 Vehicle & Adapter Compatibility

- **Confirmed on real hardware:** 2020 WRX (`LF9G002T` / `CD29B07087`, SH72544R 2.5 MB) — **100.4–102.5 Hz** (`9.1–9.4 ms`) hybrid `0x2A + 0x22 F300` over Bluetooth DVI with **23 tuning channels** (`2A:5P/18B + 22:13v@77x`), **2.4 s** total connect time.
- **2015–2021 USDM 6MT WRX (`LF75`, `LF79`, `LF9C`, `LF9D`, `LF9G`, `LF9L`):** Share the same Feistel Level 5 key and Hitachi UDS stack; 2015–2018 (SH72543R 2 MB) is expected to work identically (not yet tested on a physical 2015–2018 car — auto-falls back to `0x22` if any ROM differs).
- **CVT (`LV9N...`), non-USDM, 2022+ VB (RH850):** Stay on `0x22` SUBUDS / Mode 22 polling unless their Level 5 keys & periodic IDs are confirmed.
- **Adapters:** Implemented for **OBDX Pro VX (DVI mode, USB & Bluetooth)**. Raw-CAN adapters (**Tactrix OpenPort 2.0**, J2534 raw CAN) can use the exact same `0x2A` protocol by routing `0x770–0x77F` into `periodicQueue`. Plain ELM327 text adapters stay on `0x22`.

---

## 6. Fast Connect Sequence (11.4 s → 2.4 s BT / ~1 s USB)

On 2019–2021 SH72544R ECUs, plain SSM (`0xBF` ECU init and `0xA0` memory read) is completely unanswered. Calling SSM first burns `1 × 1.5 s + 6 × 1.5 s = 10.5 s` in timeouts on every connect.

**Optimal identification order (`EcuSession.identify()`):**
1. **OBD-II supported PIDs (`01 00`…)** (~60 ms) + **VIN (`09 02`)** (~20 ms).
2. Detect platform from VIN immediately:
   - **2022+ VB WRX (`Platform.WRX_VB`):** Skip `0x7E0` SSM/UDS completely; go straight to `0x7A2/0x7AA` for CalID (`22 F1 94`) and ECU ID (`22 F1 82`).
   - **Confirmed non-Subaru (`Platform.OTHER`):** Stop immediately (note: BRZ / FR-S / GT86 / GR86 VINs start with `JF1` and are treated as Subaru).
3. **2015–2021 Subaru:**
   - Probe **UDS `22 F1 82`** (~20 ms, 500 ms timeout) **FIRST** to get the 5-byte ECU ID (`CD29B07087`). Only call SSM `0xBF` (`Ssm.init`, 500 ms timeout) if UDS didn't answer.
   - Probe **OBD-II Mode 09 PID 04 (`09 04`)** (~20 ms) **FIRST** to get the Calibration ID (`LF9G002T`). Only fall back to SSM `0xA0` ROM address probing if `09 04` returns null — and **break immediately** on the first `0xA0` timeout or negative response instead of retrying all 6 addresses.

---

## 7. SUBUDS Definition Updates & Name-Based Channel Matching

Jengacat's live GitHub repositories host the latest SUBUDS XMLs inside a **`logger/`** subfolder:
- **DIT (WRX / FA20DIT / FA24DIT):** `https://api.github.com/repos/Jengacat/subaru-dit-defs/contents/logger/DIT_Logger_SUBUDS.xml`
- **H4NA (BRZ / GT86 / GR86 / NA H4):** `https://api.github.com/repos/Jengacat/subaru-h4na-defs/contents/logger/H4NA_Logger_SUBUDS.xml`

> **Important pitfall discovered on live update:** Jengacat renumbered `<ecuparam id="...">` from the older `J01..J46` / `L01..L09` IDs to standard RomRaider `P*` / `E*` IDs (e.g., `J01 → P8` Engine Speed, `J08 → P25` Manifold Relative Pressure, `L04 → E10` Feedback Knock Correction, `L05 → E12` Fine Learning Knock Correction, `J14 → P90` Knock Learning DAM, `E6` Target Boost).
>
> **Rule for the Windows port:** Match default-on channels, `0x2A` fast-slot priority weights, gauge alert coloring, and Virtual Dyno/Drag Timer hooks by **normalized parameter name** (as well as both `J*/L*` and `P*/E*` IDs), and validate every downloaded XML with the parser before atomically replacing disk files.

**Verified 23-channel pro-tuner default set (runs at 100.4–102.5 Hz):**
Engine Speed, Calculated Engine Load (OBD), Throttle Position, Accelerator Pedal, Manifold Relative Pressure (Boost), Target Boost, Wastegate Duty, Mass Airflow, MAF Sensor Voltage, Barometric Pressure, A/F Sensor Lambda, Closed Loop Target (Lambda), Fuel Correction (STFT), Long-Term Fuel Trim (Learned Cell), Fuel Rail Pressure, Injector Pulse Width (Injector 1), Ignition Timing, Feedback Knock Correction, Fine Learning Knock Correction, Knock Learning (DAM), Intake Air Temperature, Coolant Temperature, Battery Voltage.

---

## 8. Fast ROM Read (3.98 KB) & FastECU-Compatible Write / Boot-Loop Recovery

Also verified on the 2020 WRX (`LF9G002T`, 2.5 MB SH72544R):

### Fast ROM Read (`HitachiBootloaderReader.kt`)
- **3.98 KB (`4,080 B` / `0x0FF0`) auto-probe:** Standard ISO-TP maxes at `4,095` bytes (`1` byte `0x63` + `4,080` data bytes = `4,081` bytes) — **4× fewer UDS `0x23` round-trips** than stock 1 KB (643 vs. 2,560 requests for 2.5 MB). Probe address `0x0000` with `4,080` bytes on native DVI / raw-CAN links; keep the bytes directly if accepted, and step down automatically (`4080 → 1024 → 128`) if a wireless burst drops.
- **`rxStMin = 0` on both USB and Bluetooth DVI:** Setting `STmin = 2 ms` on Bluetooth added `374,491 frames × 2 ms = 12.5+ min` of artificial wait; with a zero-sleep blocking reader thread, `rxStMin = 0` cut a full 2.5 MB Bluetooth read from **~17–30 min → 6m 53s (`6.2 KB/s`)** (~90% at 3.98 KB in 4m 50s), and **~2–2.5 min** over USB.
- **Single-pass checksum verification:** Verify the ROM's built-in `Sum16Checksum` + fixed markers after Pass 1 (`RomLayouts.hasValidChecksum`). Only fall back to a 2nd read pass if the checksum fails or the layout isn't recognised.
- **Clean cancel teardown:** Pause `150 ms` in `NonCancellable` `finally` before sending `10 01` so leftover `0x7E8` frames drain cleanly and 100 Hz logging resumes immediately.

### FastECU-Compatible Write & Boot-Loop Recovery (`SubaruEcuFlasher.kt`)
- **Stop polling & 100 Hz `0x2A` first** before any ROM read/write (`romJob()` pauses `pollJob` for the entire operation).
- **Wired USB only** (native DVI or OpenPort — never ELM327 fallback, which cannot wait through `0x78` ResponsePending during erases; set `EcuClient` `0x78` timeout to `5,500 ms` with a `60 s` deadline).
- **Preflight:** Engine OFF (`RPM == 0`), battery voltage OK, checksum fixed/valid, and at least one saved backup for that car on disk (checked locally in 0 ms — no redundant pre-write or post-write 2.5 MB CAN reads).
- **Identity check:** Try SSM `0xA0` at `0x6000` (`55 55 FF FF`), falling back to UDS `0x23` in `10 03` + Level 1 for 2019–2021 UDS-only ECUs.
- **Dual entry (`enterKernelSession`):** Try bench (`10 43` → L1 key → `10 42`), automatically falling back to FastECU's in-car sequence (`broadcastFrames` quiet on `0x7A2`/`0x7DF`/`0x7E1`/`0x7B0` → `10 03` → L1 key → `10 02` → 900 ms pause, with `NonCancellable` wake-up in `finally`).
- **Write & verify:** 2 MB vs. 2.5 MB window probe (`0x34`) → erase (`31 01 02 01 0F FF FF FF`) → 256-byte SSM4-encrypted acknowledged `0xB6` blocks → `0x37` → hardware checksum verify (`31 01 02 02 01` → `71 01 02`, failing immediately on `NRC 0x22`).
- **Boot-loop recovery (`recoveryOnly = true`):** Opens USB directly without OBD-II `identify()` or `confirmEcuIdentity()`, probes bare `0x34` (`74 20` = onboard kernel alive), and flashes your saved stock ROM straight back onto the ECU.

---

## 9. Reference Implementation in RayTuned (Android / Kotlin)

When porting to Windows, every piece above has a working, unit-tested reference in this repo:

| File | What to look at |
|---|---|
| `app/src/main/java/com/raytunes/transport/ObdxDviTransport.kt` | DVI handshake, checksum, `len > 12` resync, `0x770/0x7F0` hardware filter, bounded `periodicFrames` channel, synchronized `write()` |
| `app/src/main/java/com/raytunes/transport/EcuLink.kt` | `rxStMin = 0` ISO-TP framing and `sendUnacknowledged()` for `3E 80` keep-alives & module quieting |
| `app/src/main/java/com/raytunes/protocol/SubUds.kt` | `SubUdsPeriodicPlan` (single contiguous ≤ 7B windows, 5-slot priority picker supporting `J*/L*` & `P*/E*`, `0xF300` overflow) & `SubUdsPeriodicReader` |
| `app/src/main/java/com/raytunes/session/EcuSession.kt` | Fast connect (`22 F1 82` + `09 04` before SSM), hybrid `0x2A` fast path, transient auto-resume, `stopFastLogging()` |
| `app/src/main/java/com/raytunes/session/HitachiBootloaderReader.kt` | 3.98 KB (`4,080 B`) auto-probe, `4080 → 1024 → 128` step-down, single-pass checksum verification, clean cancel drain |
| `app/src/main/java/com/raytunes/session/SubaruEcuFlasher.kt` | FastECU-identical bench + in-car entry (`broadcastFrames`), `0x0202` hardware verify (`NRC 0x22` fail-fast), and `recoveryOnly` boot-loop recovery |
| `app/src/main/java/com/raytunes/params/SubUdsStore.kt` & `SubUdsDefinitions.kt` | GitHub updater for `logger/DIT_Logger_SUBUDS.xml` + `logger/H4NA_Logger_SUBUDS.xml`, XML validation, name-based default matching |
| `app/src/main/java/com/raytunes/rom/EngineSecurity.kt` | `WRX_FA20_2015_2021` calibration prefixes & 16-round `FeistelCipher` Level 1/5 key/permutations |
| `app/src/test/java/com/raytunes/SubUdsTest.kt`, `ObdxDviTest.kt`, `HitachiBootloaderReaderTest.kt`, `SubaruEcuFlasherTest.kt` | 250 unit tests pinning DVI framing, `0x77x` channel isolation, window packing, 3.98 KB read, in-car flash, and boot-loop recovery |
