# Reading a 2015-2021 WRX ECU when plain SSM won't

Most 2015-2021 WRX (FA20DIT, Hitachi SH72543R/SH72544R) ECUs let RayTuned read their whole
ROM over plain, unlocked SSM (`RomReader.kt`, SID `0xA0`) — this has always worked and
remains the default path. Some ECUs on this same platform (confirmed on a real 2020 WRX,
2.5 MB SH72544R) flatly refuse it: `SSM 0xA0` gets "NO DATA" back, the same way `SSM 0xBF`
("ECU init") does. Live SSM parameter reads (`0xA8`) and standard OBD2 still work fine on
these same ECUs — only the bulk-memory-read SIDs are refused.

For those ECUs, RayTuned instead goes through the ECU's **UDS bootloader**: a
SecurityAccess-gated path that's otherwise only used for writing
(`SubaruEcuFlasher.write`). This document is how that read path works, and where its pieces
came from.

## Where this came from

Nothing here was reverse-engineered or guessed against a real car. It's built from the
open-source Subaru tuning tool **FastECU**
(`github.com/miikasyvanen/FastECU`, and Jengacat's fork `github.com/Jengacat/FastECU`),
specifically `modules/ecu/flash_ecu_subaru_hitachi_sh72543r_can.cpp` — the same class drives
both the SH72543R (2 MB, 2015-2018) and SH72544R (2.5 MB, 2019-2021); only the ROM size
table entry differs (`kernelmemorymodels.h`: SH72544R is explicitly annotated "Subaru 2019+
FA20DIT, e.g. ... WRX LF9G...", which matches the real car this was confirmed against).

A real, successful FastECU read of this exact ECU (shared as a screenshot) showed this
sequence, which is what led to checking the source instead of guessing:

```
Connecting to Subaru ECU Hitachi CAN bootloader, please wait...
Checking if OBK is already running...
OBK not active, initialising ECU...
Requesting ECU ID -> ECU ID: CD29B07107
Requesting VIN -> JF1VA1C63L9825173
Requesting CAL ID -> CAL ID: LF9G002T
Requesting CVN -> CVN: FE6CEAA7
Initializing bootloader...
Test script complete
Reading ROM from sub_ecu_hitachi_sh72544r_can_2_5mb using CAN
Setting dump start & length...
Starting seed request... Seed request ok
Sending seed key 09 4b 76 e5... Seed key ok
Start reading ROM, please wait...
```

## Identification: proving this is a readable Subaru ECU

`EcuSession.identify()` (`session/EcuSession.kt`) already tries, in order:

1. **SSM "ECU init"** (`0xBF`) — gives a ROM ID directly. Refused on the affected ECUs.
2. **UDS `22 F1 82`** on the plain engine address (`0x7E0`/`0x7E8`) — `SubUds.identify(ecu)`.
   This is the same request FastECU's CAN identification uses, and the same function
   RayTuned already had for 2022+ (RH850) cars on their own address. A reply here (a 5-byte
   ECU ID) is accepted as proof this is a real, readable Subaru engine ECU even with no SSM
   ROM ID — see `EcuInfo.isSubaruEcu`.
3. **Calibration ID**, two ways: the existing SSM-memory-address lookup
   (`EcuSession.readCalId`), or — if that also comes back empty — standard OBD2 **Mode 09
   PID 04** (`Obd2.readCalId`), the same request FastECU uses. PID 06 (`Obd2.readCvn`) reads
   the Calibration Verification Number the same way, for diagnostics; it isn't used for
   matching.

   Mode 09 PID 04/06 replies on this adapter come back as `49 04 <count> <ASCII calid>` /
   `49 06 <count> <CVN bytes>` — a 3-byte header, like `Obd2.readVin`'s `49 02 <count>`, NOT
   the 4-byte address header FastECU's raw CAN frames show. Getting this offset wrong
   silently truncates the CalID (`LF9G002T` came back as `002T` the first time) and breaks
   the SecurityAccess profile match below, with no crash — if CalID/CVN parsing ever needs
   touching again, verify the exact offset against a real reply before trusting it.

Only 2015-2021 Subarus take this UDS-identify fallback; it's gated off for 2022+ (RH850) so
it can't make `EcuSession.availableParams()` wrongly treat a 2022+ car as an SSM one (RH850
already has its own, separate UDS-based identification).

## The read itself: `HitachiBootloaderReader.kt`

Used automatically: `EcuSession.backupRom()` tries `RomReader.backup()` (plain SSM) first,
and only falls back to this when `RomReader` reports the SSM read was refused outright
(`RomReadException.sidRefused`), not for an ordinary dropped-mid-read failure.

1. **`DiagnosticSessionControl` (`0x10 0x03`)** — extended diagnostic session.
2. **SecurityAccess, level 1** (`UdsFlash`'s `0x27` helper, via
   `EcuSession.unlockEngineSecurity(level = 1)`):
   - Seed request (`27 01`) → ECU replies with a 4-byte seed.
   - The seed goes through `EngineProfile.WRX_FA20_2015_2021`'s level-1 key and
     `FeistelCipher` (`rom/EngineSecurity.kt`) — a 16-round Feistel cipher with a 32-entry
     S-box, already in this project for the write path. Its key table and S-box are
     byte-for-byte identical to FastECU's own "Normal2" seed/key table — confirmed by
     direct comparison, not assumed.
   - Key send (`27 02` + 4-byte key) → ECU accepts, unlocking memory reads.
3. **`ReadMemoryByAddress` (`0x23`)**, looped: `UdsFlash.readMemoryByAddress(ecu, address,
   length, addressBytes = 4, lengthBytes = 2)` — wire format `23 24 00 <addr hi> <addr mid>
   <addr lo> <len hi> <len lo>`, matching FastECU's `23 24 00 ...` exactly. Default block
   size is 1024 bytes; address 0 upward until the platform's ROM size
   (`RomLayouts.FA20DIT_HITACHI_2MB`/`_2_5MB`, picked from the detected `Platform`). A car
   that isn't recognised (a blank or all-zero VIN) is read as 2.5 MB, with no block crossing
   `0x200000`; if the ECU refuses the read right at `0x200000` and the first 2 MB pass the
   2 MB checksum, it is a 2 MB SH72543R and the read ends there.
4. **`DiagnosticSessionControl` (`0x10 0x01`)** — back to the default session, always (a
   `finally` block), whether the read finished or failed.

Nothing is erased or written. SecurityAccess at this level only ever unlocks reading.

### Keeping it alive over a flaky link (Bluetooth)

Two reliability measures, both added after they were needed on a real OBDX Pro VX over
Bluetooth — not defensive guesses:

- **TesterPresent keep-alive**: the extended session (and the SecurityAccess unlock with it)
  can time out on its own S3 clock if the ECU goes too long without *any* diagnostic
  request. Back-to-back block reads normally prevent that by themselves, but a slow link can
  still leave a wide-enough gap, so `UdsFlash.testerPresent(ecu)` goes out proactively if
  more than 2 seconds have passed since the last request.
- **Retry + smaller blocks**: a 1024-byte UDS answer is 140+ CAN frames in one burst, and a
  flaky adapter can drop part of a burst that big (the same reasoning as
  `RomReader.SMALL_BLOCK` for a big USB burst). Each block gets up to 4 attempts with a short
  growing delay; if the big block size keeps failing, the rest of that read drops to
  128-byte blocks (`SMALL_BLOCK`), slower but far more likely to land cleanly.

A first attempt without these (bare loop, no retry, no keep-alive) reliably failed around
1.5-3% in — `Adapter error: STOPPED` or a flat timeout, reproducible but at a different
address each time. With both fixes, a full 2.5 MB read completed cleanly end to end on a
real car over Bluetooth.

## Known gaps

- The two SSM `0xA8` pings FastECU's own `connect_bootloader()` sends before the UDS session
  starts ("Initializing bootloader...", addresses `0x0000D7`/`0x00013B`) are **not**
  replicated here. Their purpose isn't explained in FastECU's own source, and the UDS
  sequence above has worked without them on the one real ECU this has been tried against —
  if a different ECU ever refuses the session/SecurityAccess step outright, these are the
  first thing to try adding back.
- Confirmed on a 2.5 MB SH72544R (2019-2021), and on one 2 MB ECU that reports an all-zero
  VIN (read through the 2 MB fallback above). A 2 MB SH72543R that the VIN does identify
  hasn't been tried on real hardware yet.
- `SMALL_BLOCK` (128) and the 2-second keep-alive interval are tuned against one real
  Bluetooth link (OBDX Pro VX). A wired cable may not need either, but there's no reason to
  special-case it: both are cheap when nothing is actually going wrong.
