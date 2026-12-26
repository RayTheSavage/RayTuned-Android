package com.raytunes.session

import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.FlashException
import com.raytunes.protocol.IsoTpException
import com.raytunes.protocol.SecurityAccessException
import com.raytunes.protocol.Ssm
import com.raytunes.protocol.UdsFlash
import com.raytunes.rom.EngineProfile
import com.raytunes.rom.FlashBlockCipher
import com.raytunes.rom.FlashRegion
import com.raytunes.rom.RomFiles
import com.raytunes.rom.SUBARU_SH72543_ID_BYTES
import com.raytunes.rom.SUBARU_SH72543_ID_PLAINTEXT
import com.raytunes.transport.EcuLink
import com.raytunes.transport.toHex
import com.raytunes.transport.u
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Writes to the SH72543/SH72544 bootloader the way FastECU's own Hitachi CAN bootloader source
 * actually does it (`modules/ecu/flash_ecu_subaru_hitachi_sh72543r_can.cpp`, commit `5ed3768`,
 * "enable 2.5 MB write (untested)") — confirmed by reading that file directly, not reconstructed
 * from protocol notes the way an earlier version of this class was. The real sequence, in order:
 *
 *   1. **Vendor session `0x10 0x43`** — NOT the standard extended session (`0x03`) [EngineFlasher]
 *      and the read path use; this bootloader uses its own session codes for writing.
 *   2. **SecurityAccess unlock** (`0x27`, level 1) — same [EcuSession.unlockEngineSecurity] as
 *      everywhere else; its Feistel cipher/key table already matches FastECU's seed/key function
 *      byte-for-byte (independently confirmed earlier).
 *   3. **Vendor session `0x10 0x42`** — "jump to the onboard kernel"; a second, different session
 *      switch, AFTER SecurityAccess, that the standard-UDS version of this class never had.
 *   4. **One `RequestDownload` (`0x34`) for the WHOLE region**, not per block: 3-byte address
 *      ([RomFiles.CODE_START], `0x6000` — the ROM file's own 0-based addressing, not
 *      [FlashRegion.addressFor]'s CPU-mapped `0xFFF8xxxx`; this bootloader's addresses are too
 *      big to fit the 3-byte field it actually uses), 3-byte length, `dataFormatIdentifier = 0x04`
 *      for the encrypted blocks to come.
 *   5. **Erase** (`RoutineControl 0x31 0x01`, routine `0x0201`, params `0F FF FF FF`) — same bytes
 *      for 2 MB and 2.5 MB; can take 5-30s, [UdsFlash.routineControl] already keeps the session
 *      alive while it waits.
 *   6. **Per 256-byte block** (not 8192): `SubaruTransferRequest` (`0xB6`) only — no RequestDownload
 *      and no RequestTransferExit per block, both of those happen once, outside this loop. The
 *      whole region is encrypted in ONE pass before the loop starts ([FlashBlockCipher.encrypt]
 *      already supports this — it has no block-to-block chaining, each 4-byte word is independent).
 *   7. **One `RequestTransferExit` (`0x37`) for the whole region**, retried up to 20 times.
 *   8. **Checksum verify** (`RoutineControl 0x31 0x01`, routine `0x0202`, param `01`), also retried
 *      up to 20 times — this, not a per-block check, is FastECU's own way of confirming the write
 *      actually landed.
 *
 * FastECU itself does NOT check each block's `0xB6` reply at all (fire-and-forget, relying solely
 * on the final checksum), and sends no TesterPresent keep-alive anywhere in this file. This class
 * is stricter than that on purpose: each block's reply IS checked and retried (up to 4 attempts,
 * short growing delay — same reasoning [HitachiBootloaderReader] uses on the read path for a flaky
 * link), and a keep-alive goes out if more than 2 seconds pass between blocks. Both are strictly
 * additional safety, not a deviation from the real sequence: resending the identical block to the
 * identical address on a reply mismatch is idempotent, never a double-write of different data.
 * There's still no smaller-block retry — 256 bytes is already small, and splitting a single
 * `SubaruTransferRequest` isn't something the real protocol does.
 *
 * FastECU sends no ECUReset and no session-control call at the very end, either — the write
 * function just returns once the checksum verifies. There's nothing here that makes the ECU
 * "pick up" the new flash contents on its own; that was an earlier, wrong assumption. Until a real
 * write confirms otherwise, assume the car needs its ignition cycled afterward.
 *
 * [EngineFlasher] is kept around because it's a reasonable generic-UDS implementation and its
 * tests still pass, but ITS WRITE PROTOCOL DOES NOT MATCH THE REAL ECU — don't point it at real
 * hardware. This class is the one grounded in the real bootloader's own source.
 *
 * [RomFiles.CODE_START] (`0x6000`) and [FlashRegion.size] as the download window are now confirmed
 * two independent ways, by Jengacat: directly from FastECU's own `kernelmemorymodels.h`
 * (`fblocks[1]` is exactly `{0x6000, 0x1FA000}` for the 2 MB chip and `{0x6000, 0x27A000}` for the
 * 2.5 MB one — the `fblocks[1].start`/`.len` the header this file's earlier docs couldn't reach
 * 404'd on), and separately by disassembling a real 2020 WRX's (LF9G002T) own boot block: its
 * RequestDownload guard enforces `addr >= 0x6000`, `size <= 0x27A000` (`0x1FA000` on the 2 MB
 * variant), `end < 0x280000` — read straight off the ECU's own code, not inferred.
 * ONE window for the whole region is also now confirmed correct, not just simpler-and-assumed:
 * FastECU issues exactly one RequestDownload (`fblocks[1]` only — `fblocks[0]`, the protected
 * `0x0`-`0x6000` boot area, is never written), and the ECU's own resident routine switches its
 * internal flash-bank select as the address crosses the 1 MB/2 MB boundaries, so the tester never
 * needs to segment the download itself even on the 2.5 MB chip.
 *
 * STILL NOT CONFIRMED ON REAL HARDWARE by RayTuned OR by FastECU itself (its own commit message
 * for 2.5 MB write says "untested"; Jengacat confirms the same on their side). The sequence itself
 * checks out byte-for-byte now, on both counts above — what would actually show a real problem is
 * the final checksum (the ROM's `0x5AA5`-sum-plus-correction-word must land right, or the ECU flags
 * it after flashing), which is exactly why a known-good backup stays mandatory before any write.
 *
 * All of the above is specifically about [FlashRegion.ROM_CODE_2MB]/[FlashRegion.ROM_CODE_2_5MB].
 * [FlashRegion.EEPROM] isn't covered by the file this was checked against at all — it lives at a
 * completely different address (`0x80100000`) that can't even fit this bootloader's 3-byte address
 * field, so it can't be the same `fblocks` entry. [writeEeprom] keeps the OLDER, still-unconfirmed
 * per-block sequence (standard extended session, 4-byte addressing, 8192-byte blocks,
 * per-block RequestDownload/Exit) this class used before today's rewrite — nothing here makes
 * that any more or less trustworthy than it already was.
 */
object SubaruEcuFlasher {
    class Result(val bytesWritten: Int)

    /** Multiplier for inter-frame quieting/waking pauses and retry backoffs (1L on hardware; 0L in unit tests). */
    @Volatile internal var delayScale: Long = 1L

    private fun isSh72543Identity(bytes: ByteArray?): Boolean =
        bytes != null && (bytes.contentEquals(SUBARU_SH72543_ID_PLAINTEXT) || bytes.contentEquals(SUBARU_SH72543_ID_BYTES))

    /**
     * Confirms the connected ECU is the SH72543/SH72544 family the SSM4 key in this file applies
     * to, by reading 4 bytes at ROM-file offset 0x6000 (same address [FlashRegion.ROM_CODE_2MB]'s
     * absoluteStart lines up with) over the existing SSM read path. The flash holds 55 55 FF FF
     * there ([SUBARU_SH72543_ID_PLAINTEXT], same on every real ROM checked); the encrypted form
     * F1 35 FA 11 ([SUBARU_SH72543_ID_BYTES]) is also accepted in case an adapter returns it raw.
     * Do this before writing with this key — a match on some other ECU would mean the key
     * doesn't apply to it.
     */
    suspend fun confirmEcuIdentity(ecu: EcuClient): Boolean {
        val bytes = Ssm.readBlock(ecu, address = 0x6000, length = 4) ?: return false
        return isSh72543Identity(bytes)
    }

    /**
     * Confirms the connected ECU is an SH72543/SH72544: tries the fast SSM 0xA0 read at 0x6000
     * first (2015–2018 ECUs), and if SSM 0xA0 is refused or times out (2019–2021 UDS-only ECUs
     * such as the 2020 WRX SH72544R), falls back to reading 4 bytes at 0x6000 over UDS 0x23
     * (`10 03` -> SecurityAccess level 1 -> `23 24 00006000 0004` -> `10 01`), matching
     * [HitachiBootloaderReader]'s read-only bootloader path.
     */
    suspend fun confirmEcuIdentity(session: EcuSession, profile: EngineProfile? = null): Boolean {
        val ecu = session.ecu
        val ssmBytes = try {
            Ssm.readBlock(ecu, address = 0x6000, length = 4)
        } catch (_: IsoTpException) {
            null
        }
        if (ssmBytes != null) return isSh72543Identity(ssmBytes)

        var inExtended = false
        return try {
            UdsFlash.sessionControl(ecu, UdsFlash.EXTENDED_SESSION)
            inExtended = true
            session.unlockEngineSecurity(level = 1, profileOverride = profile)
            val udsBytes = UdsFlash.readMemoryByAddress(ecu, address = 0x6000, length = 4, addressBytes = 4, lengthBytes = 2)
            isSh72543Identity(udsBytes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        } finally {
            if (inExtended) {
                withContext(NonCancellable) {
                    runCatching { UdsFlash.sessionControl(ecu, UdsFlash.DEFAULT_SESSION) }
                }
            }
        }
    }

    /**
     * Writes [data] (which must be exactly [FlashRegion.size] bytes — the code region only, not
     * the protected boot area) to [region], using [cipher] to encrypt the whole region first if
     * [FlashRegion.encrypted] is true (pass null only for [FlashRegion.EEPROM], which is
     * plaintext). [FlashRegion.ROM_CODE_2MB]/[ROM_CODE_2_5MB] go through [writeRomCode] (the
     * sequence confirmed from FastECU's source — see the class doc); [FlashRegion.EEPROM] goes
     * through [writeEeprom] (the older, separately unconfirmed sequence). Writing
     * [FlashRegion.BOOTLOADER] isn't supported by either.
     *
     * [profile] overrides [EcuSession.engineSecurityProfile] the same way [EngineFlasher.write]'s
     * does — for a bench rig whose CalID RayTuned can't auto-detect.
     */
    suspend fun write(
        session: EcuSession,
        region: FlashRegion,
        data: ByteArray,
        cipher: FlashBlockCipher?,
        securityLevel: Int = 1,
        profile: EngineProfile? = null,
        recoveryOnly: Boolean = false,
        onNote: (String) -> Unit = {},
        onProgress: (Double) -> Unit = {},
    ): Result {
        if (!EngineFlasher.WRITE_ENABLED) {
            throw FlashException("Writing is turned off (EngineFlasher.WRITE_ENABLED = false). Bench ECU only.")
        }
        require(data.size == region.size) { "${region.name} is ${region.size} bytes, got ${data.size}." }
        if (region.encrypted) {
            requireNotNull(cipher) { "${region.name} needs its blocks encrypted (SSM4) — pass a cipher." }
        }

        return when (region) {
            FlashRegion.ROM_CODE_2MB, FlashRegion.ROM_CODE_2_5MB ->
                writeRomCode(session, region, data, cipher!!, securityLevel, profile, recoveryOnly, onNote, onProgress)
            FlashRegion.EEPROM -> {
                if (recoveryOnly) throw FlashException("Boot-loop recovery only applies to the main ROM code region.")
                writeEeprom(session, region, data, securityLevel, profile, onProgress)
            }
            FlashRegion.BOOTLOADER ->
                throw FlashException("Writing the bootloader itself isn't supported by this class.")
        }
    }

    /** The confirmed FastECU sequence — see the class doc. [cipher] must already be the right one; [write] checks that. */
    private suspend fun writeRomCode(
        session: EcuSession,
        region: FlashRegion,
        data: ByteArray,
        cipher: FlashBlockCipher,
        securityLevel: Int,
        profile: EngineProfile?,
        recoveryOnly: Boolean,
        onNote: (String) -> Unit,
        onProgress: (Double) -> Unit,
    ): Result {
        val ecu = session.ecu
        // The bootloader addresses this region by the ROM FILE's own 0-based offset (it starts at
        // RomFiles.CODE_START, 0x6000), NOT FlashRegion.addressFor's CPU-mapped 0xFFF8xxxx address
        // — that's what the read path and confirmEcuIdentity use, but it doesn't fit this
        // bootloader's 3-byte address field. See the class doc for why these numbers are trusted.
        val baseAddress = RomFiles.CODE_START
        // fd801dc's image-size guard (the image must be exactly the region size, so the kernel's
        // single erase-the-whole-window step can't leave the flash half-written) is already enforced
        // one level up by write()'s `require(data.size == region.size)` — nothing to add here.
        val toSend = cipher.encrypt(data, 0)
        var carQuieted = false

        try {
            // fd801dc boot-loop recovery: an interrupted write leaves the ECU stuck in its onboard
            // kernel. A healthy ECU refuses a bare RequestDownload sent before a session (7F 34); one
            // already running the kernel ACCEPTS it (74 20). When it's accepted we skip the session /
            // security / jump handshake — the kernel is already live and won't take it again — and go
            // straight to re-opening the window and rewriting. Mirrors FastECU's connect_bootloader().
            val kernelAlive = probeDownloadWindow(ecu, baseAddress, region.size) == DownloadProbe.ACCEPTED

            if (recoveryOnly) {
                if (!kernelAlive) {
                    throw FlashException(
                        "No ECU responded in boot-loop recovery mode (RequestDownload 0x34 was not accepted). " +
                            "Make sure ignition is ON and the USB cable is plugged in. " +
                            "If the car connects normally, use Write ROM instead.",
                    )
                }
                onNote("Boot-loop / onboard kernel detected (74 20). Proceeding with recovery flash...")
            } else if (kernelAlive) {
                onNote("Onboard kernel is already running — skipping session/security handshake.")
            } else {
                enterKernelSession(session, securityLevel, profile, onNote) { carQuieted = true }
            }

            // fd801dc wrong-model guard (2 MB image only): a real 2 MB chip refuses the 2.5 MB window
            // (7F 34); a 2.5 MB chip accepts it. If it's accepted, this is a 2.5 MB ECU and a 2 MB
            // image would under-flash it — stop before the erase. The reverse case (a 2.5 MB image on
            // a 2 MB chip) is caught by requestDownloadWindow below rejecting the full window.
            if (region == FlashRegion.ROM_CODE_2MB) {
                when (probeDownloadWindow(ecu, baseAddress, FlashRegion.ROM_CODE_2_5MB.size)) {
                    DownloadProbe.ACCEPTED -> throw FlashException(
                        "This ECU accepted a 2.5 MB flash window but the ROM is 2 MB — it's a 2.5 MB ECU and this is the wrong ROM. Nothing was erased.",
                    )
                    DownloadProbe.REFUSED -> Unit // genuinely a 2 MB chip — proceed
                    DownloadProbe.UNEXPECTED -> throw FlashException(
                        "Couldn't confirm the ECU's flash size before writing. Stopping rather than risk a wrong-size flash. Nothing was erased.",
                    )
                }
            }

            onNote("Opening flash window (0x34) and erasing flash (routine 0x0201)…")
            requestDownloadWindow(ecu, baseAddress, region.size, region)
            UdsFlash.routineControl(ecu, UdsFlash.ROUTINE_START, ERASE_ROUTINE_ID, ERASE_PARAMS)

            onNote("Erase complete. Writing ${data.size / 1024} KB of flash blocks…")
            var offset = 0
            var lastKeepAlive = System.currentTimeMillis()
            while (offset < toSend.size) {
                currentCoroutineContext().ensureActive()
                // The vendor session can time out on its own S3 clock if the ECU goes too long
                // without ANY diagnostic request. Back-to-back blocks normally prevent that, but a
                // slow link can still leave a wide-enough gap — FastECU itself sends no keep-alive
                // here at all, but adding one is strictly extra safety, never a protocol deviation.
                val now = System.currentTimeMillis()
                if (now - lastKeepAlive > 2000) {
                    runCatching { UdsFlash.testerPresent(ecu) }
                    lastKeepAlive = now
                }
                val n = minOf(BLOCK, toSend.size - offset)
                val address = baseAddress + offset
                val chunk = toSend.copyOfRange(offset, offset + n)

                // FastECU doesn't check this reply at all (fire-and-forget) and relies solely on the
                // checksum verify at the end. This checks it and retries instead — resending the same
                // block to the same address on a failure is idempotent, never a double-write of
                // different data, so it's strictly safer, not a deviation from the real sequence.
                var lastError: Exception? = null
                var sent = false
                for (attempt in 0 until 4) {
                    if (attempt > 0) {
                        val wait = 50L * attempt * delayScale
                        if (wait > 0L) delay(wait)
                    }
                    try {
                        UdsFlash.subaruTransferRequest(ecu, address, chunk)
                        sent = true
                        break
                    } catch (e: FlashException) {
                        lastError = e
                    } catch (e: IsoTpException) {
                        lastError = e
                    }
                    currentCoroutineContext().ensureActive()
                }
                if (!sent) {
                    throw FlashException(
                        "The ECU stopped answering writing the block at 0x%06X: %s. Stopping rather than risk a half-written ROM.".format(
                            Locale.US, address, lastError?.message,
                        ),
                    )
                }
                offset += n
                lastKeepAlive = System.currentTimeMillis()
                onProgress(offset.toDouble() / toSend.size)
            }

            onNote("All blocks sent. Closing transfer (0x37)…")
            val exitErr = retrying(20) { UdsFlash.requestTransferExit(ecu) }
            if (exitErr != null) {
                throw FlashException("The ECU never confirmed closing the transfer after the write: ${exitErr.message}")
            }

            onNote("Verifying written flash checksum (routine 0x0202)…")
            var lastChecksumError: Exception? = null
            var checksumOk = false
            for (attempt in 0 until 20) {
                currentCoroutineContext().ensureActive()
                if (attempt > 0) {
                    val wait = 150L * delayScale
                    if (wait > 0L) delay(wait)
                }
                try {
                    UdsFlash.routineControl(ecu, UdsFlash.ROUTINE_START, CHECKSUM_ROUTINE_ID, CHECKSUM_PARAMS)
                    checksumOk = true
                    break
                } catch (e: FlashException) {
                    // 7F 31 22 is the SH7254x kernel's "the flash does not add up to 0x5AA5" — retrying cannot change it.
                    if (e.nrc == 0x22) {
                        throw FlashException(
                            "ROM checksum error: the ECU reports the written flash does not add up (NRC 0x22).",
                            nrc = 0x22,
                        )
                    }
                    lastChecksumError = e
                } catch (e: IsoTpException) {
                    lastChecksumError = e
                }
            }
            if (!checksumOk) {
                throw FlashException(
                    "The ECU's checksum never verified after the write${lastChecksumError?.message?.let { ": $it" } ?: "."}",
                )
            }
            onNote("ECU confirmed written flash checksum.")
        } catch (e: SecurityAccessException) {
            throw FlashException("Couldn't unlock the ECU: ${e.message}")
        } finally {
            if (carQuieted) {
                withContext(NonCancellable) {
                    runCatching { onNote("Waking vehicle modules…") }
                    runCatching { broadcastFrames(session.link, ecu.responseId, wake = true) }
                }
            }
        }
        // FastECU sends neither an ECUReset nor a session-control call at the end — it just returns
        // once the checksum verifies. There's no confirmed way to make the ECU resume on its own.
        return Result(data.size)
    }

    private class BroadcastFrame(val id: Int, val payload: ByteArray, val waitMs: Long)

    /**
     * Quiets (`wake = false`) or wakes (`wake = true`) the other modules on the car's CAN bus around
     * an in-car flash entry — exact CAN IDs, payloads, and inter-frame delays from FastECU's
     * `FlashEcuSubaruHitachiSH72543rCan::broadcast_frames()`.
     */
    internal suspend fun broadcastFrames(link: EcuLink, rxId: Int, wake: Boolean) {
        val frames = if (wake) AWAKE_FRAMES else QUIET_FRAMES
        for (f in frames) {
            link.sendUnacknowledged(f.id, rxId, f.payload)
            val wait = f.waitMs * delayScale
            if (wait > 0L) delay(wait)
        }
    }

    /**
     * Puts the ECU into a programming session where RequestDownload hands off to the onboard kernel,
     * matching FastECU's `enter_kernel_session()`:
     *  - Bench attempt: `10 43` -> SecurityAccess -> `10 42`.
     *  - In-car fallback (when `10 43` or `10 42` is refused with a UDS NRC): quiet other modules via
     *    [broadcastFrames], SecurityAccess (falling back to explicit `7E0 10 03` if the ECU didn't
     *    take the broadcast `7DF 10 03`), `10 02`, then FastECU's 900 ms pause before RequestDownload.
     *
     * Calls [onCarQuieted] immediately before sending the first quiet frame so the caller's `finally`
     * always wakes vehicle modules even on error or cancellation. Returns `true` if modules were quieted.
     */
    private suspend fun enterKernelSession(
        session: EcuSession,
        securityLevel: Int,
        profile: EngineProfile?,
        onNote: (String) -> Unit,
        onCarQuieted: () -> Unit,
    ): Boolean {
        val ecu = session.ecu
        onNote("Trying bench programming entry (10 43 -> SecurityAccess -> 10 42)…")
        val benchRefused: FlashException? = try {
            UdsFlash.sessionControl(ecu, WRITE_SESSION)
            session.unlockEngineSecurity(securityLevel, profile)
            UdsFlash.sessionControl(ecu, KERNEL_SESSION)
            onNote("Entered programming kernel via bench sequence (10 43 / 10 42).")
            null
        } catch (e: FlashException) {
            if (e.nrc != null) e else throw e
        }
        if (benchRefused == null) return false

        onNote("Bench entry refused (NRC 0x%02X); switching to in-car programming entry…".format(Locale.US, benchRefused.nrc))
        onNote("Quieting other vehicle modules (ABS/TCU/cluster)…")
        onCarQuieted()
        broadcastFrames(session.link, ecu.responseId, wake = false)

        val unlockedAfterBroadcast = try {
            session.unlockEngineSecurity(securityLevel, profile)
            true
        } catch (e: IsoTpException) {
            false
        } catch (e: FlashException) {
            false
        } catch (e: SecurityAccessException) {
            // If 27 01 was refused because the ECU didn't take broadcast 7DF 10 03, send 7E0 10 03 directly.
            // Never retry on wrong key (27 02) or lockout/delay.
            val msg = e.message.orEmpty()
            val seedRefused = msg.contains("while requesting the seed") &&
                !msg.contains("locked", ignoreCase = true) &&
                !msg.contains("delay", ignoreCase = true)
            if (seedRefused) false else throw e
        }
        if (!unlockedAfterBroadcast) {
            onNote("ECU did not take broadcast extended session; sending 7E0 10 03 directly…")
            UdsFlash.sessionControl(ecu, UdsFlash.EXTENDED_SESSION)
            session.unlockEngineSecurity(securityLevel, profile)
        }

        onNote("Entering in-car programming session (10 02)…")
        try {
            UdsFlash.sessionControl(ecu, UdsFlash.PROGRAMMING_SESSION)
        } catch (e: FlashException) {
            if (e.nrc == 0x22) {
                throw FlashException(
                    "The ECU refused the programming session (10 02, NRC 0x22: conditions not correct) — check battery voltage, make sure the engine is off and the car is stationary. Nothing was erased.",
                    nrc = 0x22,
                )
            }
            throw e
        }
        val pause = 900L * delayScale
        if (pause > 0L) delay(pause)
        onNote("Entered programming kernel via in-car sequence (10 03 / 10 02).")
        return true
    }

    /**
     * EEPROM's old, still-unconfirmed sequence — [FlashRegion.EEPROM] isn't covered by the FastECU
     * source [writeRomCode] is grounded in (see the class doc), so this is unchanged from before
     * today's rewrite: standard extended session, 4-byte CPU-mapped addressing, per-block
     * RequestDownload/SubaruTransferRequest/RequestTransferExit, retried up to 4 times each with a
     * keep-alive if more than 2 seconds pass between blocks.
     */
    private suspend fun writeEeprom(
        session: EcuSession,
        region: FlashRegion,
        data: ByteArray,
        securityLevel: Int,
        profile: EngineProfile?,
        onProgress: (Double) -> Unit,
    ): Result {
        val ecu = session.ecu
        try {
            UdsFlash.sessionControl(ecu, UdsFlash.EXTENDED_SESSION)
            session.unlockEngineSecurity(securityLevel, profile)
            UdsFlash.routineControl(ecu, UdsFlash.ROUTINE_START, EEPROM_ERASE_ROUTINE_ID)

            var offset = 0
            var lastKeepAlive = System.currentTimeMillis()
            while (offset < data.size) {
                currentCoroutineContext().ensureActive()
                val now = System.currentTimeMillis()
                if (now - lastKeepAlive > 2000) {
                    runCatching { UdsFlash.testerPresent(ecu) }
                    lastKeepAlive = now
                }
                val n = minOf(EEPROM_BLOCK, data.size - offset)
                val address = region.addressFor(offset)
                val chunk = data.copyOfRange(offset, offset + n)

                var lastError: Exception? = null
                var written = false
                for (attempt in 0 until 4) {
                    if (attempt > 0) delay(50L * attempt)
                    try {
                        UdsFlash.requestDownload(ecu, address, n, dataFormatIdentifier = 0x00, addressBytes = 4, lengthBytes = 4)
                        UdsFlash.subaruTransferRequest(ecu, address, chunk)
                        UdsFlash.requestTransferExit(ecu)
                        written = true
                        break
                    } catch (e: FlashException) {
                        lastError = e
                    } catch (e: IsoTpException) {
                        lastError = e
                    }
                    currentCoroutineContext().ensureActive()
                }
                if (!written) {
                    throw FlashException(
                        "The ECU stopped answering writing the block at 0x%08X: %s. Stopping rather than risk a half-written write.".format(
                            address, lastError?.message,
                        ),
                    )
                }
                offset += n
                lastKeepAlive = System.currentTimeMillis()
                onProgress(offset.toDouble() / data.size)
            }
        } catch (e: SecurityAccessException) {
            throw FlashException("Couldn't unlock the ECU: ${e.message}")
        }
        UdsFlash.sessionControl(ecu, UdsFlash.DEFAULT_SESSION)
        return Result(data.size)
    }

    /**
     * RequestDownload (0x34 04 33) for the whole ROM/CODE window, sent directly here rather than
     * through [UdsFlash.requestDownload]: that generic helper insists on parsing a
     * maxNumberOfBlockLength field out of the reply, which is normal, generic UDS, but FastECU's own
     * check of this exact reply is only its first two bytes (`74 20`) — Jengacat confirmed FastECU
     * never reads a length field here at all, because [BLOCK] is a fixed constant, never negotiated
     * from this reply. Requiring a fully-formed one would have risked failing the whole write before
     * the erase even starts, for no benefit — this matches FastECU's own leniency exactly now.
     */
    private suspend fun requestDownloadWindow(ecu: EcuClient, address: Int, length: Int, region: FlashRegion) {
        val resp = ecu.request(downloadWindowRequest(address, length), 3000)
        if (resp.size >= 2 && resp.u(0) == 0x74 && resp.u(1) == 0x20) return
        if (resp.isNotEmpty() && resp.u(0) == 0x7F) {
            val nrc = if (resp.size >= 3) resp.u(2) else null
            // fd801dc: a chip that should take the full 2.5 MB window but refuses it (NRC 0x34) is
            // really a 2 MB SH72543R, or the ROM is wrong. The erase hasn't run yet — ROM untouched.
            val hint = if (region == FlashRegion.ROM_CODE_2_5MB && nrc == 0x34) {
                " — the ECU rejected the full 2.5 MB window, so it's most likely a 2 MB SH72543R or the wrong ROM. Nothing was erased."
            } else {
                ""
            }
            throw FlashException("ECU refused the download-window request: NRC 0x%02X (%s)%s".format(Locale.US, nrc ?: -1, resp.toHex(), hint), nrc = nrc)
        }
        throw FlashException("Unexpected answer to the download-window request: ${if (resp.isEmpty()) "nothing" else resp.toHex()}")
    }

    /** The RequestDownload (0x34 04 33) bytes for a whole-region window at [address] of [length] bytes. */
    private fun downloadWindowRequest(address: Int, length: Int): ByteArray = byteArrayOf(
        0x34, 0x04, 0x33,
        (address shr 16).toByte(), (address shr 8).toByte(), address.toByte(),
        (length shr 16).toByte(), (length shr 8).toByte(), length.toByte(),
    )

    private enum class DownloadProbe { ACCEPTED, REFUSED, UNEXPECTED }

    /**
     * Sends a RequestDownload window and classifies the reply WITHOUT throwing — the two fd801dc
     * safety probes (kernel-alive detection and the 2 MB/2.5 MB size check) use it. [ACCEPTED] =
     * `74 20`; [REFUSED] = a 7F negative reply (healthy ECU that needs a session first, or a window
     * too big for the chip); [UNEXPECTED] = no answer or anything else. A probe only negotiates — it
     * never erases or writes — so sending one before the session is side-effect-free.
     */
    private suspend fun probeDownloadWindow(ecu: EcuClient, address: Int, length: Int): DownloadProbe {
        val resp = try {
            ecu.request(downloadWindowRequest(address, length), 3000)
        } catch (e: FlashException) {
            return DownloadProbe.UNEXPECTED
        } catch (e: IsoTpException) {
            return DownloadProbe.UNEXPECTED
        }
        return when {
            resp.size >= 2 && resp.u(0) == 0x74 && resp.u(1) == 0x20 -> DownloadProbe.ACCEPTED
            resp.isNotEmpty() && resp.u(0) == 0x7F -> DownloadProbe.REFUSED
            else -> DownloadProbe.UNEXPECTED
        }
    }

    /** Up to [attempts] tries of [step], returning null on success or the last error if all failed. */
    private suspend fun retrying(attempts: Int, step: suspend () -> Unit): Exception? {
        var lastError: Exception? = null
        repeat(attempts) { attempt ->
            currentCoroutineContext().ensureActive()
            if (attempt > 0) {
                val wait = 150L * delayScale
                if (wait > 0L) delay(wait)
            }
            try {
                step()
                return null
            } catch (e: FlashException) {
                lastError = e
            } catch (e: IsoTpException) {
                lastError = e
            }
        }
        return lastError ?: FlashException("no response")
    }

    private val QUIET_FRAMES = listOf(
        BroadcastFrame(0x7A2, byteArrayOf(0x10, 0xC0.toByte()), 500L),
        BroadcastFrame(0x7DF, byteArrayOf(0x10, 0x03), 1000L),
        BroadcastFrame(0x7E1, byteArrayOf(0x04), 50L),
        BroadcastFrame(0x7B0, byteArrayOf(0x10, 0x03), 50L),
        BroadcastFrame(0x7B0, byteArrayOf(0x85.toByte(), 0x02), 50L),
        BroadcastFrame(0x7DF, byteArrayOf(0x85.toByte(), 0x02), 200L),
        BroadcastFrame(0x7B0, byteArrayOf(0x85.toByte(), 0x02), 50L),
        BroadcastFrame(0x7DF, byteArrayOf(0x85.toByte(), 0x02), 200L),
        BroadcastFrame(0x7DF, byteArrayOf(0x28, 0x03, 0x01), 200L),
    )

    private val AWAKE_FRAMES = listOf(
        BroadcastFrame(0x7DF, byteArrayOf(0x28, 0x00, 0x01), 50L),
        BroadcastFrame(0x7DF, byteArrayOf(0x85.toByte(), 0x01), 50L),
        BroadcastFrame(0x7DF, byteArrayOf(0x10, 0x01), 50L),
    )

    // Vendor-specific session types the ROM/CODE write path uses — NOT the standard UDS
    // extended/programming session IDs (0x03/0x02) the read path, EngineFlasher, and writeEeprom
    // use. Confirmed from FastECU's erase_mem(): 0x43 before SecurityAccess, then 0x42 ("jump to
    // onboard kernel") after it, before RequestDownload.
    private const val WRITE_SESSION = 0x43
    private const val KERNEL_SESSION = 0x42

    /** ROM/CODE flash erase routine, confirmed from FastECU's erase_mem() — same bytes for 2 MB and 2.5 MB. */
    private const val ERASE_ROUTINE_ID = 0x0201
    private val ERASE_PARAMS = byteArrayOf(0x0F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())

    /** Post-write checksum routine, confirmed from FastECU's reflash_block(). */
    private const val CHECKSUM_ROUTINE_ID = 0x0202
    private val CHECKSUM_PARAMS = byteArrayOf(0x01)

    /** ROM/CODE write block size, confirmed from FastECU's reflash_block() — 256 bytes, not the 8192 this file used to assume. */
    private const val BLOCK = 0x100

    /** EEPROM's own erase routine — unrelated to [ERASE_ROUTINE_ID], unconfirmed, unchanged from before today's rewrite. */
    private const val EEPROM_ERASE_ROUTINE_ID = 0xFF00

    /** EEPROM's own block size — unconfirmed, unchanged from before today's rewrite. */
    private const val EEPROM_BLOCK = 0x2000
}
