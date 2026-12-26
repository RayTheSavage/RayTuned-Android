# Reading and writing a 2019–2021 WRX ECU with the OBDX adapter

A step-by-step replication guide for the exact read and write sequences the RayTuned Android
app uses on the **2019–2021 WRX** (FA20DIT, Hitachi **SH72544R**, 2.5 MB flash), and how the
**OBDX Pro VX** adapter is driven underneath them. The same code path also drives the
**2015–2018 WRX** (SH72543R, 2 MB) — only the ROM-size numbers change (noted inline).

Everything here is grounded in FastECU's own Hitachi CAN bootloader source
(`modules/ecu/flash_ecu_subaru_hitachi_sh72543r_can.cpp`) and confirmed against a real 2020 WRX
(CalID `LF9G002T`, ECU ID `CD29B07107`). **Status:** the read path is confirmed end-to-end on
real hardware over an OBDX Pro VX; the 2.5 MB **write** sequence is byte-for-byte correct but
**not yet confirmed on a real car** (FastECU's own 2.5 MB-write commit says "untested") — a
known-good full backup before any write is therefore mandatory.

> All CAN IDs, SIDs and byte values below are literal wire bytes. Multi-byte numbers are
> big-endian. "L1" = SecurityAccess level 1.

---

## 1. The big picture

```
Identify  ->  Read ROM (backup)  ->  [edit the ROM]  ->  Preflight  ->  Write ROM  ->  cycle ignition
```

- **Engine ECU CAN addressing:** request id **`0x7E0`**, response id **`0x7E8`** (standard
  11-bit Subaru engine). Everything in this doc talks to `0x7E0/0x7E8`.
- **Read** uses a SecurityAccess-gated **UDS bootloader read** (`0x23 ReadMemoryByAddress`) —
  needed because many 2019–2021 ECUs refuse the plain SSM bulk read (`SSM 0xA0`). It never
  erases or writes.
- **Write** uses the SH7254x **onboard-kernel reflash** sequence: a vendor programming session,
  SecurityAccess, one whole-region `RequestDownload`, an erase routine, then 256-byte
  `SubaruTransferRequest` (`0xB6`) blocks, a transfer-exit, and a checksum routine.
- The **OBDX Pro VX** is just the transport. It hands the stack raw CAN frames; the UDS/SSM
  logic above it is adapter-independent.

### Source-file map (RayTuned Android)

| Concern | File |
|---|---|
| Connect / identify / orchestration | `session/EcuSession.kt` |
| Request/response channel (`0x7E0/0x7E8`, ISO-TP, keep-alive) | `protocol/EcuClient.kt` |
| Bootloader **read** | `session/HitachiBootloaderReader.kt` (+ notes in `HITACHI_BOOTLOADER_READ.md`) |
| Plain SSM read (tried first) | `session/RomReader.kt` |
| **Write** (the real SH7254x sequence) | `session/SubaruEcuFlasher.kt` |
| Generic UDS services (`0x10/0x27/0x34/0x36/0xB6/0x37/0x31/0x23/0x3E`) | `protocol/UdsFlash.kt` |
| SecurityAccess seed/key (Feistel = FastECU "Normal2") | `rom/EngineSecurity.kt`, `protocol/SecurityAccess.kt` |
| Flash regions, sizes, ECU-identity bytes | `rom/SubaruFlashRegions.kt`, `rom/RomFiles.kt` |
| Block cipher (SSM4) | `rom/FlashBlockCipher.kt` |
| Pre-erase safety checks | `session/WritePreflight.kt` |
| OBDX Pro VX DVI transport | `transport/ObdxDviTransport.kt` (+ `OBDX_DVI.md`) |
| Write enable switch | `session/EngineFlasher.kt` (`WRITE_ENABLED`) |

---

## 2. The OBDX Pro VX adapter

- **Hardware:** STM32-based. Over USB it enumerates as a CDC virtual COM port
  (**VID `0x0483` / PID `0x5740`**). It also has classic-Bluetooth SPP and a Wi-Fi mode.
- **Power:** it is powered by the **car's OBD-II port**, not USB. Unplugging USB does *not*
  power-cycle it; unplugging it from the car does.
- **Two modes:**
  - **ELM327 text mode** — the usual request/response ASCII protocol. Works everywhere; this is
    the proven path and is what the real 2020 WRX **read** was captured on (over Bluetooth).
  - **DVI (Direct Vehicle Interface) binary mode** — the adapter's native mode. It pushes raw
    CAN frames asynchronously, which roughly doubles logging throughput (~25 Hz vs ~16 Hz) over
    USB. Used for fast logging; for ROM read/write either mode works, because both deliver the
    same CAN frames to the stack above.

> **Note for FastECU readers:** FastECU does **not** use DVI — there's no DVI/OBDX code in its
> tree. It talks to adapters through **J2534 PassThru** (`serial_port/serial_port_actions_direct.cpp`
> — a `J2534` object with `PassThruIoctl`/`PassThruSetProgrammingVoltage`), with special handling
> for the Tactrix OpenPort, or a plain direct-serial path. An OBDX used with FastECU on Windows goes
> through the **OBDX's own J2534 driver**, which hides the low-level binary protocol behind the
> standard J2534 API. RayTuned drives DVI itself only because it runs on **Android**, where no
> Windows J2534 DLL can be loaded — so it opens the OBDX's USB-CDC/serial port directly and switches
> it into native binary mode with `DXDP1`. This is a platform difference, not a faster protocol
> (see §10).

### Transport stack (where the adapter sits)

```
ObdxVxLink   (opens the port once; tries DVI, falls back to ELM on the same port)
  └─ CanLink
       └─ ObdxDviTransport : CanTransport      (DVI)   | or Elm327Link (ELM text)
            └─ IsoTp   (our own ISO-TP: we send flow control 30 00 00, reassemble multi-frame)
                 └─ EcuClient / SSM / SUBUDS    (unchanged, adapter-independent)
```

Because our own ISO-TP does the flow control, the adapter's auto-formatting must be **off** so it
gives us untouched frames (see the DVI config below).

### Link capability gates (safety)

- **Read ROM** is allowed on any **wired** cable *or* an OBDX Pro VX (USB **or** Bluetooth).
  (`EcuSession.canReadRom` → `link.canReadRom`.)
- **Write ROM** is allowed on a **wired, trusted** link only (`link.canWriteTunes`). **No tune
  writes over any wireless link** — a dropped radio link mid-write can brick an ECU. Over the VX
  this means **USB only** for writing.

### DVI handshake (only if you drive the VX in binary mode)

Switch ELM→DVI with ASCII commands, then confirm with a binary read:

```
ATE0\r       echo off  (a freshly power-cycled VX boots with echo ON + a banner that can
                        swallow the switch; ATE0 quiets it. Do NOT use ATWS/ATZ to reset —
                        the reboot eats the DXDP1 that follows.)
ATAR\r       auto-detect protocol
DXDP1\r      switch ELM -> DVI
22 01 01     firmware read }  any valid DVI frame back within ~1.2 s = we are in binary mode
22 01 02     model read    }  (no frame -> fall back to ELM; never worse than before)
```

Then configure the bus (order matters; networking is enabled **last**):

```
31 01 02     protocol = HS-CAN
34 15 06     bus speed 500 kbit
34 0F 00     no TX auto-formatting
34 0B 00     no RX auto-processing   (raw frames)
34 0E 00     no padding
24 01 00     no network write-response status
34 ...       per-id acceptance filter (one per response id you listen on; 0x7E8 for the engine)
31 02 01     enable networking (ON)
```

- The VX passes **no** received frames until an acceptance filter is installed. Install one for
  **`0x7E8`** (engine). Filter frame = cmd `0x34`, 17-byte payload (slot, 11-bit frame, pass-type,
  enabled, big-endian id, mask `0x000007FF`). Also filter by id in software as a backstop.
- **DVI frame format:** `[command][length][data … length bytes][checksum]`, where
  `checksum = ~(command + length + sum(data)) & 0xFF` (one's complement of the 8-bit sum).
  `length` is the data-byte count.
- **Commands used:** `0x10` send one raw CAN frame (4-byte big-endian id + payload);
  `0x08` a received CAN frame pushed by the adapter; `0x31` protocol/networking; `0x34` config;
  `0x24` options; `0x22` info read (liveness). **Avoid `0x25` (reset)** — on the VX it
  re-enumerates the USB CDC port and breaks the *next* connection's writes.
- **Parser gotcha:** a real DVI/CAN frame never carries more than 12 data bytes (4-byte id +
  8 payload). If a decoded `length` is larger than 12, it's a stray byte (e.g. a leftover ELM
  `OK\r\n>` ack sitting ahead of the first binary reply) — **skip one byte and resync**, don't
  stall waiting for bytes that never come.
- **Leaving DVI:** send `31 02 00` (networking off) then `31 02 06 00` (DVI→ELM). Do **not** send
  the `0x25` reset.

---

## 3. The request/response channel (`EcuClient`)

Every UDS/SSM exchange below goes through one helper that:

- Sends the payload to **`0x7E0`**, reads the answer from **`0x7E8`**, one request at a time
  (mutex). ISO-TP multi-frame is handled underneath (we send flow control `30 00 00`).
- Handles **"busy, answer coming"**: a reply `7F <sid> 78` means keep waiting (re-receive) up to
  a 60 s deadline. Common during the erase.
- Optional **keep-alive**: with a keep-alive interval set, it sends `3E 80` (TesterPresent,
  suppress-positive-response) that often while awaiting a long answer (the erase keeps the
  session alive every ~2 s this way).

**Positive-reply rule:** the positive response SID is `request SID + 0x40` (e.g. `0x10`→`0x50`,
`0x27`→`0x67`, `0x34`→`0x74`, `0xB6`→`0xF6`, `0x37`→`0x77`, `0x31`→`0x71`, `0x23`→`0x63`). A reply
starting `0x7F` is a negative response; its 3rd byte is the NRC.

---

## 4. Identify the ECU

Done once on connect (`EcuSession.identify`), in this order. Timeouts ~500 ms per probe.

1. **OBD-II Mode 01 supported-PIDs** — liveness. If nothing answers, the ignition is off or no
   car is connected (stop and retry).
2. **VIN** — OBD-II **Mode 09 PID 02** (`09 02`); reply `49 02 <count> <17 ASCII>`. Used to detect
   the platform/era and to refuse a non-Subaru VIN.
3. **ECU ID** — UDS **`22 F1 82`** on `0x7E0`. On 2019–2021 this answers with a 5-byte ECU ID even
   when the SSM handshake (`SSM 0xBF`) is refused. (2015–2018 SSM-only ECUs answer `SSM 0xBF`
   instead; try UDS first so UDS-only ECUs don't sit through an SSM timeout.)
4. **Calibration ID** — OBD-II **Mode 09 PID 04** (`09 04`); reply `49 04 <count> <ASCII CalID>`
   (a **3-byte header**, then the ASCII — getting this offset wrong silently truncates the CalID).
   Fallback: read the 8-char CalID from known SSM memory addresses. (CVN via `09 06` →
   `49 06 <count> <bytes>`, diagnostics only.)

The CalID selects the SecurityAccess key profile (**`EngineProfile.WRX_FA20_2015_2021`** for this
family). For a bench ECU that echoes no real CalID, the profile is passed in by the operator.

---

## 5. Read the ROM (backup)

`EcuSession.backupRom()` tries the plain SSM read first, then falls back to the bootloader read
only if SSM is **refused outright** (not for an ordinary dropped-mid-read):

1. **SSM `0xA0`** bulk read (`RomReader`) — the default, unlocked path; works on most 2015–2018
   and some 2019–2021 ECUs.
2. If SSM `0xA0` comes back "NO DATA"/refused (confirmed on the 2020 WRX SH72544R), use the
   **UDS bootloader read** below.

### 5a. UDS bootloader read — `HitachiBootloaderReader`

Read-only. SecurityAccess at this level only ever unlocks **reading**.

1. **`10 03`** — DiagnosticSessionControl → extended session. (Expect `50 03`.)
2. **SecurityAccess, L1:**
   - **`27 01`** → ECU replies `67 01 <4-byte seed>`.
   - Compute the key from the seed with the **Feistel cipher** in `rom/EngineSecurity.kt`
     (16 rounds, 32-entry S-box, L1 key table of `EngineProfile.WRX_FA20_2015_2021`). This table
     and S-box are **byte-for-byte identical to FastECU's "Normal2" seed/key function** — confirmed
     by direct comparison.
   - **`27 02 <4-byte key>`** → ECU replies `67 02` (unlocked).
3. **`23 ReadMemoryByAddress`**, looped from address 0 to the full ROM size. Wire format:
   ```
   23 24 <AA AA AA AA> <LL LL>
   ```
   - `0x24` = addressAndLengthFormatIdentifier: **4 address bytes, 2 length bytes**.
   - e.g. 1024 bytes at 0: `23 24 00 00 00 00 04 00`. Reply `63 <data…>` (plaintext — reads are
     never encrypted).
   - **Block size 1024** (`0x400`) by default. Full range is **`0x000000`..`0x200000`** on the
     2 MB chip, **`0x000000`..`0x280000`** on the 2.5 MB chip (the whole ROM, including the boot
     area — reading it is fine; only *writing* the boot area is forbidden).
4. **`10 01`** — back to the default session, **always** (in a `finally`, even on failure).

**Reliability over a flaky link** (both needed on a real VX over Bluetooth):
- **TesterPresent keep-alive:** if more than **2 s** pass since the last request, send `3E 00`
  (answered) proactively so the session's S3 timer can't lapse during a slow burst.
- **Retry + smaller blocks:** each block gets up to **4 attempts** with a short growing delay; if
  the 1024-byte size keeps failing, the rest of the read drops to **128-byte** blocks (slower,
  far more likely to land cleanly). A 1024-byte UDS answer is 140+ CAN frames in one burst, which
  a flaky adapter can clip.

> *Known gap:* FastECU's `connect_bootloader()` sends two SSM `0xA8` pings (addresses `0x0000D7`,
> `0x00013B`) before the UDS session. RayTuned does **not** replicate them and the real 2020 WRX
> didn't need them — add them back first if a different ECU refuses the session/SecurityAccess step.

---

## 6. Write the ROM (flash)

`SubaruEcuFlasher.write()` → `writeRomCode()`. This is the SH7254x onboard-kernel reflash, matching
FastECU's `erase_mem()`/`reflash_block()`. Gated by `EngineFlasher.WRITE_ENABLED` and a wired
(`canWriteTunes`) link.

### 6a. Addressing and the data to send

- The bootloader addresses the code region by the **ROM file's own 0-based offset**, base
  **`0x6000`** (`RomFiles.CODE_START`) — **not** the CPU-mapped `0xFFF8xxxx` address the read path
  uses (that doesn't fit the 3-byte address field this bootloader uses).
- **The boot area `0x0000`..`0x6000` is never written** (protected). You write the code region
  only:
  | Chip | `region.size` | Window = base..base+size |
  |---|---|---|
  | 2 MB SH72543R (2015–2018) | `0x1FA000` | `0x006000`..`0x200000` |
  | 2.5 MB SH72544R (2019–2021) | `0x27A000` | `0x006000`..`0x280000` |
- The image you pass in must be **exactly `region.size` bytes** (the code region, not the full
  file). The kernel erases the whole window in one step, so a wrong-size image is refused before
  the erase.
- **Encrypt the whole region once, up front**, with the **SSM4 block cipher**
  (`FlashBlockCipher`): a per-4-byte-word transform (Feistel, **no block-to-block chaining**, so a
  single pass over the region is correct). Then send the already-encrypted bytes block by block.
  *(SSM4 is not flagged via the `dataFormatIdentifier` field — the download window declares `0x04`
  but the cipher itself is applied by us before sending.)*

### 6b. Enter the programming kernel (`enterKernelSession`)

Try the **bench** sequence first; fall back to the **in-car** sequence if the vendor sessions are
refused with a UDS NRC.

**Bench (preferred, bench ECU on a supply):**
1. **`10 43`** — vendor write session (NOT the standard `0x03`).
2. **SecurityAccess L1** — `27 01` / `27 02` as in §5a.
3. **`10 42`** — vendor "jump to the onboard kernel" (a second session switch, *after*
   SecurityAccess).

**In-car fallback (when `10 43`/`10 42` is refused):** quiet the other bus modules, unlock, enter a
standard programming session:
1. Quiet modules — `broadcastFrames(wake=false)`: send, with the listed inter-frame delays,
   ```
   7A2  10 C0        (500 ms)
   7DF  10 03        (1000 ms)
   7E1  04           (50 ms)
   7B0  10 03        (50 ms)
   7B0  85 02        (50 ms)
   7DF  85 02        (200 ms)
   7B0  85 02        (50 ms)
   7DF  85 02        (200 ms)
   7DF  28 03 01     (200 ms)
   ```
2. **SecurityAccess L1** — after the broadcast `7DF 10 03`; if the seed request is refused because
   the ECU didn't take the broadcast session, send **`7E0 10 03`** directly, then unlock.
3. **`10 02`** — programming session. NRC `0x22` here = "conditions not correct" → check battery
   voltage, engine off, car stationary.
4. Wait **900 ms** before the first RequestDownload.

Always arrange to **wake the modules again afterward** (`broadcastFrames(wake=true)`), even on
error/cancel:
```
7DF  28 00 01   (50 ms)
7DF  85 01      (50 ms)
7DF  10 01      (50 ms)
```

> **Boot-loop recovery:** a bare `RequestDownload` sent before any session tells you the state —
> a healthy ECU refuses it (`7F 34`), one already stuck in its kernel from an interrupted write
> **accepts** it (`74 20`). If accepted, skip the whole session/security/jump handshake (the
> kernel is already live and won't take it again) and go straight to §6c.

### 6c. Open the window, erase, write, verify

4. **RequestDownload for the WHOLE region** (once, not per block):
   ```
   34 04 33 <AA AA AA> <LL LL LL>
   ```
   - `0x04` = dataFormatIdentifier (encrypted blocks follow).
   - `0x33` = addressAndLengthFormatIdentifier: **3 address bytes, 3 length bytes**.
   - address = `0x006000`, length = `region.size`. e.g. 2.5 MB: `34 04 33 00 60 00 27 A0 00`.
   - Expect **`74 20`**. (FastECU checks only these first two bytes — it does **not** parse a
     maxNumberOfBlockLength field here, because the block size is a fixed constant, not
     negotiated.) A `7F 34` to the full **2.5 MB** window means it's really a 2 MB chip or the
     wrong ROM — the erase hasn't run, so the ROM is untouched.
5. **Erase** — RoutineControl start, routine **`0x0201`**, params **`0F FF FF FF`**:
   ```
   31 01 02 01 0F FF FF FF
   ```
   Same bytes for 2 MB and 2.5 MB. Can take **5–30 s**; keep `3E 80` going every ~2 s and treat
   `7F 31 78` as "busy, wait".
6. **Write blocks** — **256 bytes** (`0x100`) each, using **`SubaruTransferRequest 0xB6`** (NOT
   standard TransferData `0x36`; there is **no block sequence counter**):
   ```
   B6 <aa aa aa> <256 encrypted bytes>
   ```
   - `<aa aa aa>` = low 24 bits of the absolute flash address = `0x6000 + offset`.
   - Expect a positive reply starting **`0xF6`**. (FastECU is fire-and-forget here and relies on
     the final checksum; RayTuned additionally checks each reply and **retries the identical block
     to the identical address** up to 4× — idempotent, never a double-write of different data.)
   - Keep `3E 80` going if >2 s pass between blocks. There is **no** per-block
     RequestDownload/TransferExit — those happen once, outside the loop.
7. **RequestTransferExit** — once, retried up to 20×:
   ```
   37
   ```
   Expect `77`.
8. **Checksum verify** — RoutineControl start, routine **`0x0202`**, param **`01`**, retried up to
   20×:
   ```
   31 01 02 02 01
   ```
   This is FastECU's own way of confirming the write landed (the ROM's `0x5AA5` sum-plus-correction
   must come out right). **NRC `0x22`** here = "the flash does not add up" — fatal, retrying won't
   help, and it means the written image's checksum is wrong. (This is exactly why a known-good
   backup is mandatory: a bad checksum is caught here, after the erase.)

9. **No ECUReset, no final session change.** FastECU just returns once the checksum verifies; there
   is no confirmed command that makes the ECU resume the new flash on its own. **Cycle the ignition
   afterward.**

---

## 7. Preflight (before the erase) — `WritePreflight`

Once the erase starts the ECU has no working ROM until the write finishes, so all of this must pass
first:

- **Battery voltage ≥ 12.0 V** (engine off, ignition on; a healthy battery reads ~12.4 V+). An ECU
  that reports no voltage (some bench rigs) isn't auto-refused — warn instead.
- **Engine off** — OBD PID `0x0C` (rpm) must be ≤ 50 rpm.
- **A trusted full backup exists** — either a fresh read-twice-and-compared backup of this exact
  ECU, or a previously-saved full ROM with this ECU's CalID and valid checksums that is then proven
  byte-for-byte identical to the ECU. The backup must be the **whole ROM** and the **same size** as
  the image being written.
- **Wired/trusted link** (`canWriteTunes`) — USB on the VX; never Bluetooth/Wi-Fi.

---

## 8. Constants quick-reference

| Thing | Value |
|---|---|
| Engine CAN request / response id | `0x7E0` / `0x7E8` |
| ROM file code base (`CODE_START`) | `0x6000` |
| Code region size — 2 MB / 2.5 MB | `0x1FA000` / `0x27A000` |
| Protected boot area (never written) | `0x0000`..`0x6000` |
| ECU-identity bytes at file offset `0x6000` | plaintext `55 55 FF FF` (encrypted `F1 35 FA 11`) |
| SecurityAccess level (read & write) | L1, Feistel = FastECU "Normal2" |
| Read service | `0x23` ReadMemoryByAddress, ALFID `0x24` (4-byte addr, 2-byte len), 1024-byte blocks (→128 on failure) |
| Read session enter / exit | `10 03` / `10 01` |
| Write vendor sessions | `10 43` (pre-security), `10 42` (kernel jump) |
| In-car programming session | `10 02` |
| Download window | `34 04 33 <addr3> <len3>`, expect `74 20` |
| Erase routine | `31 01 0201 0F FF FF FF` |
| Block write | `0xB6 <addr3> <256 bytes>`, expect `0xF6`, 256-byte blocks |
| Transfer exit | `37`, expect `77` |
| Checksum routine | `31 01 0202 01`; NRC `0x22` = checksum mismatch (fatal) |
| Keep-alive | `3E 80` (quiet) during long waits / >2 s gaps; `3E 00` (answered) on read |
| Positive reply | request SID + `0x40` |

---

## 9. What is / isn't confirmed on real hardware

- **Read (2.5 MB, SH72544R):** confirmed end-to-end on a real 2020 WRX over an OBDX Pro VX
  (Bluetooth, ELM mode). 2 MB SH72543R uses the same code but hasn't been run on real 2 MB
  hardware yet.
- **Write (2.5 MB):** the sequence is confirmed byte-for-byte two independent ways — FastECU's
  `kernelmemorymodels.h` (`fblocks[1]` = `{0x6000, 0x27A000}` for 2.5 MB, `{0x6000, 0x1FA000}` for
  2 MB) and a disassembly of a real 2020 WRX boot block (`addr >= 0x6000`, `size <= 0x27A000`,
  `end < 0x280000`) — but it is **not yet confirmed to complete on a real car** (FastECU's own
  2.5 MB-write commit is marked "untested"). The final checksum routine is the real safety net;
  the mandatory backup is the recovery path.
- The `broadcastFrames` quiet/wake IDs, payloads and delays are taken verbatim from FastECU's
  `broadcast_frames()`. EEPROM write (region `0x80100000`) is a separate, older, unconfirmed
  sequence and is out of scope here.

---

## 10. Why the write runs in ~3 minutes, not ~10

**First, the honest part: this is not faster than FastECU, and the protocol is not different.** The
sequence above is byte-for-byte FastECU's — same sessions, same whole-region `RequestDownload`,
same erase routine, same 256-byte `0xB6` blocks, same `TransferExit`, same checksum routine, same
cipher — so RayTuned issues the *same* number of ECU operations FastECU does (if anything slightly
more: it checks every block reply and sends a keep-alive, where FastECU is fire-and-forget). The
~3-minute time is simply **the protocol's natural rate on this hardware**: ~2.5 MB streamed as
~10,000 × 256-byte blocks over 500 kbit raw CAN is a few minutes of near-pure bus time, and that's
the floor. You can't go materially below it without a bigger block size or a periodic transfer
mode, which this bootloader doesn't offer.

The earlier ~10 minutes was RayTuned's **own** transport/timing overhead on top of that floor — not
a worse protocol. Getting to ~3 minutes was removing that overhead so the write runs at the rate
the bus allows. No single switch did it; these stack, listed dominant-first. Exact per-change
attribution would need before/after timing on the same car (none is pinned in git history).

1. **Native DVI (raw-CAN) over USB — ELM327 can't flash at all.** A write refuses any link that
   isn't DVI/wired (`canWriteTunes`; "ELM327 fallback cannot flash"). DVI hands the stack raw CAN
   frames with no ELM `>`-prompt round-trip per message and no adapter-side reformatting, at
   500 kbit over USB. This is the foundation the rest build on.
2. **ISO-TP flow control STmin = 0 on a wired link** (`30 00 00` → `separationMs(0) = 0 ms`). Every
   multi-frame transfer — each 256-byte block is a multi-frame send — runs its consecutive frames
   **back-to-back with zero separation**. (On Bluetooth we deliberately space them; on USB we
   don't. `IsoTp.rxStMin`.)
3. **No CAN padding (`34 0E 00`) and raw RX (`34 0B 00`).** Fewer bytes on the wire and no
   adapter-side processing per frame.
4. **No artificial pacing in the write loop.** Blocks stream as fast as the link accepts them —
   the only `delay()`s are retry back-offs (which don't fire when nothing's wrong) and a keep-alive
   that only triggers after a **>2 s** gap between blocks, so it never fires during a healthy
   stream. The erase is one routine (5–30 s) with the keep-alive, not a per-block cost.
5. **The FastECU single-window sequence.** One `RequestDownload` and one `RequestTransferExit` for
   the whole region instead of a per-block handshake, and each block is a single `0xB6` with **no
   block-sequence-counter round-trip** (unlike standard TransferData `0x36`). Fewer control
   exchanges around the bulk data.

The honest short version for anyone who asks: *it's fast because the whole transfer runs over
native DVI raw-CAN on USB with ISO-TP STmin 0, no padding, and no per-block pacing — the ELM text
path can't flash at all, and every other lever just removes per-frame overhead on top of that.*
