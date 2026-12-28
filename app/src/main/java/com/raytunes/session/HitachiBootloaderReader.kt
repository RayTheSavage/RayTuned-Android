package com.raytunes.session

import com.raytunes.protocol.FlashException
import com.raytunes.protocol.IsoTpException
import com.raytunes.protocol.SecurityAccessException
import com.raytunes.protocol.UdsFlash
import com.raytunes.rom.RomLayouts
import com.raytunes.vehicle.Platform
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Reads a 2015-2021 WRX (FA20DIT, Hitachi SH72543R/SH72544R) ECU's ROM through its UDS bootloader —
 * DiagnosticSessionControl (0x10 0x03) -> SecurityAccess level 1 -> ReadMemoryByAddress (0x23) in
 * 1024-byte blocks -> back to the default session — instead of the plain live SSM read [RomReader]
 * normally uses, for the ECUs that refuse that live read outright (see [EcuSession.backupRom]).
 *
 * The sequence and the level-1 key/cipher ([com.raytunes.rom.EngineProfile.WRX_FA20_2015_2021])
 * both come straight from FastECU's own Hitachi CAN bootloader source
 * (modules/ecu/flash_ecu_subaru_hitachi_sh72543r_can.cpp, shared by the SH72544R — only the ROM
 * size differs), not reverse-engineered or guessed here: that file's "Normal2" seed/key table and
 * S-box are byte-for-byte the same as the key this project already had, independently documented as
 * matching its own test vectors.
 *
 * Read-only: nothing is erased or written. SecurityAccess only ever unlocks reading at this level,
 * and the session always returns to default afterwards, success or not.
 *
 * NOT YET CONFIRMED ON REAL HARDWARE by RayTuned itself.
 */
object HitachiBootloaderReader {
    /**
     * Fast read chunk (~3.98 KB, 0x0FF0): max 16-byte-aligned payload that fits inside one standard
     * 4095-byte ISO-TP transfer (1-byte 0x63 SID + 4080 data bytes = 4081 bytes). Auto-probed at
     * address 0 on wired USB links; cuts round-trips by ~4x when the ECU accepts it.
     */
    const val FAST_BLOCK = 0x0FF0
    const val BLOCK = 1024

    /**
     * Fallback block size. A 1024-byte UDS answer arrives as a burst of 140+ CAN frames; a flaky link
     * (an OBDX Pro VX over Bluetooth, say) can drop part of a burst that big. 128-byte blocks (~18
     * frames) are slower but safer — the same reasoning [RomReader.SMALL_BLOCK] uses for a big USB burst.
     */
    const val SMALL_BLOCK = 128

    /** 2014-2018 FA20DIT (SH72543R) is 2 MB; 2019-2021 (SH72544R) and anything unrecognised default to 2.5 MB, the newer chip. */
    private fun romSize(platform: Platform?, year: Int?): Int = when (platform) {
        Platform.WRX_VA, Platform.FORESTER_XT_SJ -> RomLayouts.FA20DIT_HITACHI_2MB.size
        Platform.LEVORG_VM -> if (year != null && year <= 2018) RomLayouts.FA20DIT_HITACHI_2MB.size else RomLayouts.FA20DIT_HITACHI_2_5MB.size
        else -> RomLayouts.FA20DIT_HITACHI_2_5MB.size
    }

    suspend fun read(
        session: EcuSession,
        maxLength: Int = Int.MAX_VALUE,
        onSmallerBlocks: () -> Unit = {},
        onNote: (String) -> Unit = {},
        onProgress: (Double) -> Unit = {},
    ): ByteArray {
        val ecu = session.ecu
        try {
            UdsFlash.sessionControl(ecu, UdsFlash.EXTENDED_SESSION)
            session.unlockEngineSecurity(level = 1)
        } catch (e: SecurityAccessException) {
            withContext(NonCancellable) { runCatching { UdsFlash.sessionControl(ecu, UdsFlash.DEFAULT_SESSION) } }
            throw RomReadException("Couldn't unlock this ECU to read it: ${e.message}")
        }

        val platform = session.info?.vehicle?.platform
        val size = minOf(romSize(platform, session.info?.vehicle?.year), maxLength)
        val rom = ByteArray(size)
        // An unrecognised car (a blank VIN, say) is read as 2.5 MB, but it may be a 2 MB SH72543R. Blocks
        // never cross 0x200000, so such an ECU refuses only the read past its end (handled below). A car
        // the VIN identifies has a known size, so a refusal there stays an error.
        val twoMb = RomLayouts.FA20DIT_HITACHI_2MB
        val sizeIsAGuess = platform == null || platform == Platform.UNKNOWN || platform == Platform.OTHER_SUBARU
        val mayEndAt2Mb = sizeIsAGuess && size > twoMb.size
        var blockSize = BLOCK
        fun blockLength(at: Int) = minOf(blockSize, size - at, if (mayEndAt2Mb && at < twoMb.size) twoMb.size - at else Int.MAX_VALUE)
        var a = 0
        var lastProgressAt = 0
        var lastKeepAlive = System.currentTimeMillis()
        try {
            // Auto-probe 3.98 KB (4080 B) fast read chunk on raw-CAN / native DVI links (USB and OBDX BT DVI).
            if (!session.link.singleFrameReadsOnly && size >= FAST_BLOCK) {
                val probe = try {
                    UdsFlash.readMemoryByAddress(ecu, 0, FAST_BLOCK, addressBytes = 4, lengthBytes = 2)
                } catch (_: FlashException) {
                    null
                } catch (_: IsoTpException) {
                    null
                }
                if (probe != null && probe.size == FAST_BLOCK) {
                    probe.copyInto(rom, 0)
                    a = FAST_BLOCK
                    blockSize = FAST_BLOCK
                    lastKeepAlive = System.currentTimeMillis()
                    onNote("Bigger read chunk: ECU accepted 3.98 KB ($FAST_BLOCK B) per request — using fast read.")
                    onProgress(a.toDouble() / size)
                }
            }
            while (a < size) {
                currentCoroutineContext().ensureActive()
                // The extended session (and the SecurityAccess unlock with it) can time out on its own
                // S3 clock if the ECU goes too long without ANY diagnostic request — back-to-back block
                // reads normally prevent that, but a slower link (Bluetooth) can still leave a wide
                // enough gap, so a keep-alive goes out proactively every couple of seconds regardless.
                val now = System.currentTimeMillis()
                if (now - lastKeepAlive > 2000) {
                    runCatching { UdsFlash.testerPresent(ecu) }
                    lastKeepAlive = now
                }
                var n = blockLength(a)
                var block: ByteArray? = null
                for (attempt in 0 until 4) {
                    // A short pause lets any half-received answer drain before asking again.
                    if (attempt > 0) delay(50L * attempt)
                    block = try {
                        UdsFlash.readMemoryByAddress(ecu, a, n, addressBytes = 4, lengthBytes = 2)
                    } catch (e: FlashException) {
                        null
                    } catch (e: IsoTpException) {
                        null
                    }
                    if (block != null) break
                    currentCoroutineContext().ensureActive()
                    // Big blocks keep failing: step down (4080 -> 1024 -> 128) for the rest of this read.
                    if (attempt == 1 && blockSize > SMALL_BLOCK) {
                        blockSize = if (blockSize > BLOCK) BLOCK else SMALL_BLOCK
                        n = blockLength(a)
                        onSmallerBlocks()
                    }
                }
                if (block == null) {
                    // Refused right at 0x200000, with a whole 2 MB ROM read: the ECU is a 2 MB SH72543R.
                    if (mayEndAt2Mb && a == twoMb.size && twoMb.checksum.isValid(rom.copyOf(a))) {
                        onNote("This ECU's ROM ends at 2 MB (SH72543R); its built-in checksum checks out.")
                        onProgress(1.0)
                        return rom.copyOf(a)
                    }
                    throw RomReadException(
                        "The ECU stopped answering at address 0x%06X. Check the connection and try again.".format(a),
                        address = a, partial = rom.copyOf(a),
                    )
                }
                block.copyInto(rom, a)
                a += n
                lastKeepAlive = System.currentTimeMillis()
                if (a - lastProgressAt >= BLOCK * 32 || a >= size) {
                    lastProgressAt = a
                    onProgress(a.toDouble() / size)
                }
            }
        } finally {
            // Brief pause lets any in-flight multi-frame 0x7E8 burst drain (e.g. if cancelled mid-block)
            // before sending 10 01, so the bus is clean when live logging resumes.
            withContext(NonCancellable) {
                delay(150L)
                runCatching { UdsFlash.sessionControl(ecu, UdsFlash.DEFAULT_SESSION) }
            }
        }
        return rom
    }

    /**
     * A backup: reads the ROM once and returns immediately if it matches a known layout's built-in
     * checksum and marker words. Otherwise falls back to a second pass and verifies both reads match.
     */
    suspend fun backup(
        session: EcuSession,
        onNote: (String) -> Unit = {},
        onProgress: (String, Double) -> Unit = { _, _ -> },
    ): RomBackup {
        onNote("Plain SSM read refused; unlocking the bootloader instead.")
        val smaller = { onNote("Some big blocks didn't come through cleanly; reading in smaller blocks (slower).") }
        val first = read(session, onSmallerBlocks = smaller, onNote = onNote) { onProgress("Reading ROM", it) }
        if (RomLayouts.hasValidChecksum(first)) {
            onNote("Built-in ROM checksum verified — single-pass read complete.")
            return RomBackup(first, stoppedAt = null)
        }
        val second = read(session, onSmallerBlocks = smaller, onNote = onNote) { onProgress("Reading again to check", it) }
        if (!first.contentEquals(second)) throw RomReadException("The two reads don't match. Check the cable and try again.")
        return RomBackup(first, stoppedAt = null)
    }
}
