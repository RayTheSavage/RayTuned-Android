package com.raytunes.session

import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.Ssm
import com.raytunes.rom.RomLayouts
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * A ROM read stopped. If the ECU stopped answering partway, [partial] holds everything up to
 * [address]. [sidRefused] is set only when the ECU refused the live SSM read outright before any
 * data came back at all — some 2019+ ECUs need [HitachiBootloaderReader] instead (see [EcuSession.backupRom]).
 */
class RomReadException(message: String, val address: Int? = null, val partial: ByteArray? = null, val sidRefused: Boolean = false) : Exception(message)

/** A finished backup: read twice and identical. [stoppedAt] is set when the ECU wouldn't answer past that address. */
class RomBackup(val rom: ByteArray, val stoppedAt: Int?)

/**
 * Reads the ECU's ROM with SSM block reads (0xA0). Read-only: nothing on the ECU changes.
 * Same method as the website (Session.readRom in website/js/logger-core.js).
 * Cancelling the coroutine stops it between blocks.
 */
object RomReader {
    /** Possible ROM sizes, smallest first. 2 MB = 2015–2018 WRX, 2.5 MB = 2019–2021 WRX. */
    val ROM_SIZES = intArrayOf(0x80000, 0x100000, 0x140000, 0x180000, 0x200000, 0x280000, 0x300000, 0x400000)
    const val BLOCK = 256

    /**
     * Fallback block size. A 256-byte answer arrives as a burst of 37 CAN frames; some phones' USB
     * adapters can drop part of a burst that big. 64-byte blocks (10 frames) are slower but safe.
     */
    const val SMALL_BLOCK = 64

    /** A partial read is only kept if it reached at least this far (enough to hold a calibration). */
    const val MIN_PARTIAL = 0x100000

    /**
     * One pass over the ROM. Works out the size first: the ROM ends where reads stop working, and the
     * LAST such edge is taken, so an unreadable area in the middle (as some 2019+ ECUs may have) shows
     * up as a stopped read with its address, not as a short ROM.
     */
    suspend fun read(
        ecu: EcuClient,
        maxLength: Int = Int.MAX_VALUE,
        onSmallerBlocks: () -> Unit = {},
        onProgress: (Double) -> Unit = {},
    ): ByteArray {
        suspend fun ok(a: Int) = runCatching { Ssm.readBlock(ecu, a, 4) != null }.getOrDefault(false)
        if (!ok(0)) {
            throw RomReadException(
                "This ECU didn't allow reading its memory over plain SSM.",
                sidRefused = true,
            )
        }
        var size: Int? = null
        for (s in ROM_SIZES) if (ok(s - 4) && !ok(s)) size = s
        if (size == null) throw RomReadException("Couldn't work out the ROM size, so the read was stopped.")
        size = minOf(size, maxLength)

        val rom = ByteArray(size)
        var blockSize = BLOCK
        var a = 0
        while (a < size) {
            currentCoroutineContext().ensureActive()
            var n = minOf(blockSize, size - a)
            var block: ByteArray? = null
            for (attempt in 0 until 4) {
                // A short pause lets any half-received answer drain before asking again.
                if (attempt > 0) delay(50L * attempt)
                block = runCatching { Ssm.readBlock(ecu, a, n) }.getOrNull()
                if (block != null) break
                currentCoroutineContext().ensureActive()
                // Big blocks keep failing: use small ones for the rest of this read.
                if (attempt == 1 && blockSize > SMALL_BLOCK) {
                    blockSize = SMALL_BLOCK
                    n = minOf(blockSize, size - a)
                    onSmallerBlocks()
                }
            }
            if (block == null) {
                throw RomReadException(
                    "The ECU stopped answering at address 0x%06X. Check the cable and try again.".format(a),
                    address = a,
                    partial = rom.copyOf(a),
                )
            }
            block.copyInto(rom, a)
            a += n
            if (a % (BLOCK * 32) == 0 || a >= size) onProgress(a.toDouble() / size)
        }
        return rom
    }

    /**
     * A backup: reads the ROM once and verifies it against the ECU layout's built-in checksum and
     * fixed header/footer markers (single-pass). For partial reads, unknown layouts, or a checksum
     * mismatch, falls back to a second pass and requires both reads to match byte-for-byte.
     * [onProgress] gets (step text, 0..1).
     */
    suspend fun backup(
        ecu: EcuClient,
        onNote: (String) -> Unit = {},
        onProgress: (String, Double) -> Unit = { _, _ -> },
    ): RomBackup {
        val smaller = { onNote("Some big blocks didn't come through cleanly; reading in smaller blocks (slower).") }
        var stoppedAt: Int? = null
        val first = try {
            read(ecu, onSmallerBlocks = smaller) { onProgress("Reading ROM", it) }
        } catch (e: RomReadException) {
            val partial = e.partial
            val at = e.address
            if (partial == null || at == null || at < MIN_PARTIAL) throw e
            stoppedAt = at
            partial
        }
        if (stoppedAt == null && RomLayouts.hasValidChecksum(first)) {
            onNote("Built-in ROM checksum verified — single-pass read complete.")
            return RomBackup(first, stoppedAt = null)
        }
        val second = read(ecu, first.size, smaller) { onProgress("Reading again to check", it) }
        if (!first.contentEquals(second)) throw RomReadException("The two reads don't match. Check the cable and try again.")
        return RomBackup(first, stoppedAt)
    }
}
