# Fast logging on the OBDX Pro VX via native DVI mode

RayTuned logs from the car through an OBD adapter. On the **OBDX Pro VX** we drive the
adapter in its native **DVI** (Direct Vehicle Interface) binary mode instead of the usual
ELM327 text mode. Over the USB cable this roughly doubles the logging rate — about **25 Hz
in DVI vs ~16 Hz in ELM** (and ~3 Hz on the very first SSM-only builds). This document is
what DVI is, how we set it up, the protocol facts we rely on, and the one bug that cost us a
day — kept so we don't relearn it.

## Why DVI is faster

ELM327 is a request/response *text* protocol: the host sends an ASCII command, the adapter
replies, and the adapter will not accept the next command until it has printed its `>`
prompt. Every sample pays that round-trip. DVI is *binary* and *asynchronous*: the adapter
pushes received CAN frames to the host as they arrive, with no prompt to wait for. That
removes the per-sample ceiling the `>` prompt imposes.

The remaining ~40 ms/sample at 25 Hz is mostly the ECU itself (SUBUDS defines the DIDs once,
then each sample is one `22 <dids>` request and its multi-frame reply). The only lever left
for materially more speed is UDS **ReadDataByPeriodicIdentifier (0x2A)**, if the Subaru ECU
supports it — unverified, and a bigger change.

## Hardware

- **OBDX Pro VX**: an STM32-based adapter. Over USB it enumerates as a CDC virtual COM port
  (VID `0x0483` / PID `0x5740`). It also has classic-Bluetooth SPP and a Wi-Fi mode.
- It is **powered by the car's OBD-II port**, not by USB. Unplugging the USB cable from the
  phone does **not** power-cycle it; unplugging it from the car does.

## Architecture — where DVI fits

DVI hands us **raw CAN frames**, so it slots in underneath the existing CAN stack and
everything above it runs unchanged:

```
ObdxVxLink  (picks DVI, else falls back to ELM; shares one open port between them)
  └─ CanLink
       └─ ObdxDviTransport : CanTransport   <-- the new piece
            └─ IsoTp  (our own ISO-TP: flow control, multi-frame reassembly)
                 └─ EcuClient / SSM / SUBUDS  (unchanged)
```

- **`ObdxDviTransport`** (`app/.../transport/ObdxDviTransport.kt`) drives the VX in DVI and
  exposes received CAN frames on a channel. It is modelled on `SlcanTransport` (a reader
  thread feeding an unbounded channel), because DVI's async push maps onto that design.
- **`ObdxVxLink`** (same file) is the wrapper the UI actually creates. It opens the USB/BT
  port **once**, tries DVI, and on any failure falls back to ELM327 over the *same* port.
  It also carries the capability flags (see Safety below) and the "Interface" row label
  (`DVI mode (fast)` vs `ELM mode`) so you can tell at a glance which path connected.
- Because IsoTp does its own flow control (it sends `30 00 00` itself), the adapter's
  auto-formatting must be turned **off** so it hands us untouched frames (see the config
  sequence below).

## The DVI wire protocol

Cross-checked against the working `gocan` OBDX driver
(`github.com/roffe/gocan`, `pkg/dvi`). **Caveat:** gocan's source is the **Wi-Fi (TCP)**
variant and the reference manual is the **VT**, so the VX USB can differ — which is exactly
how we got burned on the CAN filter (below). Trust the on-car behaviour over the reference.

### Frame format

```
[command] [length] [data … length bytes] [checksum]
```

- `length` = number of data bytes.
- `checksum` = `~(command + length + sum(data)) & 0xFF` (one's complement of the 8-bit sum).
  Unit-tested in `ObdxDviTest.checksum_is_ones_complement_of_sum`.

### Commands we use

| cmd  | meaning                                             |
|------|-----------------------------------------------------|
| 0x10 | send one raw CAN frame (4-byte big-endian id + payload) |
| 0x08 | a received CAN frame, pushed by the adapter         |
| 0x31 | select protocol / set networking on-off             |
| 0x34 | adapter config (bus speed, auto-formatting, filters)|
| 0x24 | options (e.g. network write-response status)        |
| 0x22 | info read (firmware/model) — used as a liveness probe |
| 0x25 | reset — **avoid** (re-enumerates the USB CDC port)  |

### Entering DVI (the handshake)

The switch from ELM text mode to DVI is done with **ASCII** commands, then confirmed with a
binary read:

```
ATE0\r     echo off   (see "cold boot" below)
ATAR\r     auto-detect protocol
DXDP1\r    switch ELM -> DVI
22 01 01   firmware read  }  binary probe: any valid DVI frame back = we are in binary mode
22 01 02   model read     }
```

If no binary frame comes back within ~1.2 s, `ObdxVxLink` falls back to ELM — so a VX that
doesn't speak DVI is never worse than before.

**Why `ATE0` first (cold boot):** a freshly power-cycled VX boots with echo **on** and a
startup banner pending. Those extra bytes can swallow the `DXDP1` switch. `ATE0` quiets the
echo so the switch lands. (Do **not** use `ATWS`/`ATZ` to clean up instead — a reset reboots
the adapter for ~1-2 s and eats the `DXDP1` that follows it. We tried; it broke DVI.)

### Configuring the bus (after DVI is confirmed)

These are what make the adapter give us **raw** frames for our own IsoTp. Order matters;
networking is enabled **last**:

```
31 01 02   protocol = HS-CAN
34 15 06   bus speed 500 kbit
34 0F 00   no TX auto-formatting
34 0B 00   no RX auto-processing   (raw frames)
34 0E 00   no padding
24 01 00   no network write-response status
34 ...     per-id acceptance filters (see note)
31 02 01   enable networking (ON)
```

The exact bytes are pinned in `ObdxDviTest.init_frames_match_reference`.

### CAN acceptance filters

The VX appears to pass **no** received frames until an acceptance filter is installed, so we
install one per response id we listen on: `0x7E8` (engine, 2015-2021, incl. the 2020 WRX),
`0x7AA` (RH850 UDS), `0x76B` (2022+ gateway). The filter frame is cmd `0x34` with a 17-byte
payload (slot, 11-bit frame, pass-type, enabled, big-endian id, mask `0x000007FF`), pinned
in `ObdxDviTest.filter_frame_for_7e8_matches_reference`. `onFrame` also filters by id in
software as a backstop, in case the hardware filter form is wrong on the VX.

### Leaving DVI

On close we send `31 02 00` (networking off) then `31 02 06 00` (switch DVI -> ELM). We do
**not** send the `0x25` reset: on the VX a reset re-enumerates the USB CDC port, which left
the *next* connection's writes failing with `rc=-1`.

## The bug that cost a day — parser resync

Symptom: after a refactor (adding Bluetooth + a speed tweak) DVI stopped engaging and always
fell back to ELM, even though it had worked at 25 Hz before.

The on-car capture proved the VX *did* switch and *did* answer in binary — the probe got
`7F 02 22 05 57`, a correctly-checksummed DVI frame. The fault was in **our frame parser**:
the ELM `OK\r\n>` acks from the `ATAR`/`DXDP1` switch sit in the receive buffer *ahead* of
that first binary reply. The parser read an ASCII byte (e.g. `T` = `0x54` = **84**) as a
frame *length*, decided the frame was 84 bytes long, and waited forever for bytes that never
came — never reaching the valid reply right behind it. So `sawFrame` stayed false and the
link fell back.

**Fix (the important line):** a real DVI/CAN frame never carries more than a CAN frame's
worth of data (4-byte id + 8 payload = 12). Any "length" larger than that is a stray byte —
skip it and resync, instead of stalling:

```kotlin
if (len > MAX_FRAME_DATA) { pos += 1; continue }   // MAX_FRAME_DATA = 12
```

Pinned by `ObdxDviTest.ascii_switch_acks_do_not_stall_the_parser`, which feeds the exact
`E0\r\nOK\r\n>OK\r\n>OK\r\n>` preamble captured from the car and asserts the CAN frame behind
it still arrives.

Lesson: a binary parser that shares a stream with earlier text responses must treat an
out-of-range length field as desync, not as a real header.

## USB vs Bluetooth

- **USB**: DVI works, ~25 Hz. This is the win. Wired, trusted — tune writes are allowed here.
- **Bluetooth** (classic SPP): DVI connects but measures ~**12 Hz** — no gain over ELM. BT is
  round-trip-latency bound, and in ELM mode the adapter reassembles multi-frame replies
  locally (saving radio round-trips), so DVI's raw-frame approach buys nothing over the air.
  Left on the ELM path in practice.
- **Wi-Fi**: not implemented. The app has no TCP transport, so the VX's Wi-Fi mode isn't
  reachable at all. (Ironically it's the variant gocan targets, so it would be the closest
  match to the reference if ever added — it would need a TCP `ElmIo` and would be
  logging-only, like Bluetooth.)

## Safety

- **No tune writes over any wireless link.** `ObdxVxLink.bluetooth` sets `canWriteTunes =
  false`; only the USB link may write. A dropped wireless link mid-write can brick an ECU.
  Bluetooth may still *read* the ROM and log.
- DVI is strictly additive — it never regresses the proven ELM path. Anything that fails the
  DVI probe logs over ELM exactly as before.

## Diagnosing DVI on the car

Turn on **Show raw traffic** before connecting; the traffic console shows the handshake
(`DVI>` sends, `DVI<` decoded replies, `TX`/`RX` CAN frames) and the mode it settled on.

When we needed byte-level ground truth and the phone's logcat buffer was rolling over too
fast to catch it, we temporarily wrote the handshake trace to a file in the app's external
files dir and pulled it over USB (`adb pull .../files/dvi-trace.txt`). That scaffolding was
removed once the bug was found; if a future VX issue needs it again, re-add a small
file-trace the same way rather than fighting logcat rollover.

## Where the code lives

- `app/src/main/java/com/raytunes/transport/ObdxDviTransport.kt` — transport + `ObdxVxLink`.
- `app/src/test/java/com/raytunes/ObdxDviTest.kt` — framing + parser regression tests.
- `app/src/main/java/com/raytunes/transport/Elm327Link.kt` — `over()`, the shared-pipe ELM
  fallback.
- `MainViewModel.createLink()` — picks `ObdxVxLink.usb` / `ObdxVxLink.bluetooth`.
