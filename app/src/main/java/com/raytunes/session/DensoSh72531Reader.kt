package com.raytunes.session

import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.IsoTpException
import com.raytunes.protocol.SecurityAccess
import com.raytunes.protocol.SecurityAccessException
import com.raytunes.protocol.UdsFlash
import com.raytunes.rom.DensoSh72531PayloadCipher
import com.raytunes.rom.DensoSh72531SeedKey
import com.raytunes.transport.EcuLink
import com.raytunes.transport.toHex
import com.raytunes.transport.u
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Reads a 2013–2020 Subaru BRZ / Scion FR-S / Toyota 86 (Denso SH72531, 1.25 MB) ROM over CAN
 * (`0x7E0 / 0x7E8`) using the ECU's onboard Denso bootloader — ported directly from FastECU's
 * `modules/ecu/flash_ecu_subaru_denso_sh72531_can.cpp` (`sub_ecu_denso_sh72531_can` / `subarubrz`).
 *
 * Read-only: nothing is erased or written. No external kernel upload is required — the ECU jumps
 * into its resident onboard kernel, dumps `0x008000..0x13FEFF` (`0x137F00` bytes) in 256-byte
 * encrypted pages via `0xB7`, and RayTuned decrypts the payload with [DensoSh72531PayloadCipher]
 * and pads the `0x8000`-byte bootloader prefix and `0x100`-byte trailer with `0xFF` to produce a
 * standard 1.25 MB (`0x140000`) ROM image.
 */
object DensoSh72531Reader {
    const val ROM_SIZE = 0x140000
    const val READ_START = 0x00008000
    const val READ_LENGTH = 0x00137F00
    const val PAGE_SIZE = 0x100
    const val SECURITY_LEVEL = 0x61

    /** Multiplier for inter-frame pauses and retry backoffs (1L on hardware; 0L in unit tests). */
    @Volatile internal var delayScale: Long = 1L

    private class BroadcastStep(val id: Int, val payload: ByteArray, val waitMs: Long = 50L)

    /** Exact in-car module quieting sequence from FastECU `connect_bootloader()`. */
    private val IN_CAR_QUIET_FRAMES = listOf(
        BroadcastStep(0x7A2, byteArrayOf(0x10, 0xC0.toByte())),
        BroadcastStep(0x7E0, byteArrayOf(0x10, 0x63)),
        BroadcastStep(0x7DF, byteArrayOf(0x10, 0x03)),
        BroadcastStep(0x7E1, byteArrayOf(0x10, 0x03)),
        BroadcastStep(0x7B0, byteArrayOf(0x10, 0x03)),
        BroadcastStep(0x7B0, byteArrayOf(0x85.toByte(), 0x02)),
        BroadcastStep(0x7DF, byteArrayOf(0x85.toByte(), 0x02)),
        BroadcastStep(0x7B0, byteArrayOf(0x85.toByte(), 0x02)),
        BroadcastStep(0x7DF, byteArrayOf(0x85.toByte(), 0x02)),
        BroadcastStep(0x7DF, byteArrayOf(0x28, 0x03, 0x01)),
    )

    suspend fun backup(
        session: EcuSession,
        onNote: (String) -> Unit = {},
        onProgress: (String, Double) -> Unit = { _, _ -> },
    ): RomBackup {
        val rom = read(
            session = session,
            onNote = onNote,
            onProgress = { p -> onProgress("Reading BRZ ROM", p) },
        )
        onNote("BRZ / 86 ROM read complete (${rom.size / 1024} KB, decrypted & assembled).")
        return RomBackup(rom, stoppedAt = null)
    }

    suspend fun read(
        session: EcuSession,
        length: Int = READ_LENGTH,
        onNote: (String) -> Unit = {},
        onProgress: (Double) -> Unit = {},
    ): ByteArray {
        require(length > 0 && length <= READ_LENGTH && length % PAGE_SIZE == 0) {
            "length must be a positive multiple of $PAGE_SIZE up to $READ_LENGTH, got $length"
        }
        val ecu = session.ecu
        var carQuieted = false
        var transferActive = false
        var stoppedCleanly = false

        try {
            connectBootloader(session, onNote) { carQuieted = true }

            onNote("Configuring Denso SH72531 dump window (0x%06X, %d KB)…".format(Locale.US, READ_START, length / 1024))
            setupDumpWindow(ecu, READ_START, length)
            transferActive = true

            val encrypted = ByteArray(length)
            var offset = 0
            var lastProgressOffset = 0
            while (offset < length) {
                currentCoroutineContext().ensureActive()
                val addr = READ_START + offset
                val page = readPageWithRetry(ecu, addr)
                    ?: throw RomReadException(
                        "The BRZ ECU stopped answering at address 0x%06X. Check the connection and try again.".format(Locale.US, addr),
                        address = addr,
                    )
                page.copyInto(encrypted, offset)
                offset += PAGE_SIZE
                if (offset - lastProgressOffset >= PAGE_SIZE * 32 || offset >= length) {
                    lastProgressOffset = offset
                    onProgress(offset.toDouble() / length)
                }
            }

            onNote("Stopping dump session (0x37)…")
            stoppedCleanly = stopDump(ecu)
            transferActive = false

            onNote("Decrypting SH72531 ROM payload…")
            val decrypted = DensoSh72531PayloadCipher.decrypt(encrypted)

            // Assemble standard 1.25 MB (0x140000) ROM: 0x8000 boot pad + decrypted code + 0x100 end pad.
            val romSize = if (length == READ_LENGTH) ROM_SIZE else READ_START + length
            val rom = ByteArray(romSize) { 0xFF.toByte() }
            decrypted.copyInto(rom, destinationOffset = READ_START)
            return rom
        } finally {
            withContext(NonCancellable) {
                if (transferActive && !stoppedCleanly) {
                    runCatching { stopDump(ecu) }
                }
                val drain = 150L * delayScale
                if (drain > 0L) delay(drain)
                if (carQuieted) {
                    runCatching { SubaruEcuFlasher.broadcastFrames(session.link, ecu.responseId, wake = true) }
                }
                runCatching { UdsFlash.sessionControl(ecu, UdsFlash.DEFAULT_SESSION) }
            }
        }
    }

    /**
     * Probes whether the Denso SH72531 Onboard Kernel (OBK) is already active (`10 5F -> 50 5F`),
     * matching FastECU's `connect_bootloader()` recovery check. Side-effect-free on a healthy ECU.
     */
    internal suspend fun probeObkActive(ecu: EcuClient): Boolean {
        val resp = try {
            ecu.request(byteArrayOf(0x10, 0x5F), 1000)
        } catch (_: IsoTpException) {
            return false
        }
        return resp.size >= 2 && resp.u(0) == 0x50 && resp.u(1) == 0x5F
    }

    /**
     * Enters the SH72531 onboard kernel, matching FastECU's `connect_bootloader()`:
     *   0. Check if OBK is already active (`10 5F -> 50 5F`). If so, skip session/security entry.
     *   1. Probe access mode (`10 5F` + `22 10 1D`): response byte `[3] != 0xFF` means in-car,
     *      `0xFF` means bench.
     *   2. In-car: quiet other modules → `27 61/62` → `10 5F` (expect `50 63`) → `22 10 1D` → `10 62` (expect `50 62`).
     *   3. Bench: `10 43` (expect `50 43`) → `27 61/62` → `10 42` (expect `50 42`).
     */
    internal suspend fun connectBootloader(
        session: EcuSession,
        onNote: (String) -> Unit,
        onCarQuieted: () -> Unit,
    ) {
        val ecu = session.ecu
        onNote("Checking BRZ / SH72531 access method…")

        val probe10 = try {
            ecu.request(byteArrayOf(0x10, 0x5F), 1500)
        } catch (e: IsoTpException) {
            throw RomReadException("BRZ ECU did not respond to bootloader probe (10 5F): ${e.message}")
        }
        if (probe10.size >= 2 && probe10.u(0) == 0x50 && probe10.u(1) == 0x5F) {
            onNote("BRZ Onboard Kernel (OBK) is already active (50 5F).")
            return
        }
        if (probe10.size < 2) {
            throw RomReadException("BRZ ECU returned an empty response to bootloader probe (10 5F).")
        }

        val probe22 = try {
            ecu.request(byteArrayOf(0x22, 0x10, 0x1D), 1500)
        } catch (e: IsoTpException) {
            throw RomReadException("BRZ ECU did not respond to access-mode check (22 10 1D): ${e.message}")
        }
        if (probe22.size < 4 || probe22.u(0) != 0x62 || probe22.u(1) != 0x10) {
            throw RomReadException("Unexpected access-mode response from BRZ ECU: ${probe22.toHex()}")
        }

        val inCar = probe22.u(3) != 0xFF
        if (inCar) {
            onNote("In-car BRZ mode detected — quieting vehicle modules and unlocking bootloader…")
            pause(500L)

            // Confirm default/probe session before broadcasting quiet frames (matches FastECU).
            val preQuiet = try {
                ecu.request(byteArrayOf(0x10, 0x5F), 1500)
            } catch (e: IsoTpException) {
                throw RomReadException("BRZ ECU stopped responding before module quiet: ${e.message}")
            }
            if (preQuiet.size < 2) {
                throw RomReadException("BRZ ECU returned an empty response to 10 5F before module quiet.")
            }

            onCarQuieted()
            sendQuietSequence(session.link, ecu.responseId)

            unlockDensoSecurity(ecu)

            val prepKernel = ecu.request(byteArrayOf(0x10, 0x5F), 2000)
            if (prepKernel.size < 2 || prepKernel.u(0) != 0x50 || prepKernel.u(1) != 0x63) {
                throw RomReadException("BRZ ECU refused kernel-prep session (10 5F, expected 50 63): ${prepKernel.toHex()}")
            }

            val check22 = ecu.request(byteArrayOf(0x22, 0x10, 0x1D), 2000)
            if (check22.size < 2 || check22.u(0) != 0x62 || check22.u(1) != 0x10) {
                throw RomReadException("BRZ ECU refused kernel-ready check (22 10 1D): ${check22.toHex()}")
            }

            onNote("Jumping to SH72531 onboard kernel (10 62)…")
            val jump = ecu.request(byteArrayOf(0x10, 0x62), 5000)
            if (jump.size < 2 || jump.u(0) != 0x50 || jump.u(1) != 0x62) {
                throw RomReadException("BRZ ECU did not enter onboard kernel (10 62, expected 50 62): ${jump.toHex()}")
            }
            onNote("Entered SH72531 onboard kernel (in-car).")
        } else {
            onNote("Bench BRZ mode detected — entering bench bootloader (10 43)…")
            pause(500L)

            val sess43 = ecu.request(byteArrayOf(0x10, 0x43), 2000)
            if (sess43.size < 2 || sess43.u(0) != 0x50 || sess43.u(1) != 0x43) {
                throw RomReadException("BRZ ECU refused bench session (10 43): ${sess43.toHex()}")
            }

            unlockDensoSecurity(ecu)

            onNote("Jumping to SH72531 onboard kernel (10 42)…")
            val jump = ecu.request(byteArrayOf(0x10, 0x42), 5000)
            if (jump.size < 2 || jump.u(0) != 0x50 || jump.u(1) != 0x42) {
                throw RomReadException("BRZ ECU did not enter bench kernel (10 42, expected 50 42): ${jump.toHex()}")
            }
            onNote("Entered SH72531 onboard kernel (bench).")
        }
    }

    private suspend fun sendQuietSequence(link: EcuLink, rxId: Int) {
        for (step in IN_CAR_QUIET_FRAMES) {
            link.sendUnacknowledged(step.id, rxId, step.payload)
            pause(step.waitMs)
        }
    }

    private suspend fun unlockDensoSecurity(ecu: EcuClient) {
        try {
            SecurityAccess.unlock(ecu, SECURITY_LEVEL, DensoSh72531SeedKey)
        } catch (e: SecurityAccessException) {
            throw RomReadException("Couldn't unlock BRZ ECU bootloader (0x27 0x61): ${e.message}")
        }
    }

    private suspend fun setupDumpWindow(ecu: EcuClient, start: Int, length: Int) {
        val req34 = windowRequest(0x34, start, length)
        val resp34 = try {
            ecu.request(req34, 3000)
        } catch (e: IsoTpException) {
            throw RomReadException("BRZ ECU did not answer dump setup (0x34): ${e.message}")
        }
        if (resp34.size < 4 || resp34.u(0) != 0x74 || resp34.u(1) != 0x20 || resp34.u(2) != 0x01 || resp34.u(3) != 0x05) {
            throw RomReadException("BRZ ECU rejected dump setup (0x34): ${resp34.toHex()}")
        }

        val req35 = windowRequest(0x35, start, length)
        val resp35 = try {
            ecu.request(req35, 3000)
        } catch (e: IsoTpException) {
            throw RomReadException("BRZ ECU did not answer upload setup (0x35): ${e.message}")
        }
        if (resp35.size < 4 || resp35.u(0) != 0x75 || resp35.u(1) != 0x20 || resp35.u(2) != 0x01 || resp35.u(3) != 0x01) {
            throw RomReadException("BRZ ECU rejected upload setup (0x35): ${resp35.toHex()}")
        }
    }

    private fun windowRequest(sid: Int, start: Int, length: Int): ByteArray = byteArrayOf(
        sid.toByte(), 0x04, 0x44,
        (start ushr 24).toByte(), (start ushr 16).toByte(), (start ushr 8).toByte(), start.toByte(),
        (length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte(),
    )

    private suspend fun readPageWithRetry(ecu: EcuClient, addr: Int): ByteArray? {
        val req = byteArrayOf(
            0xB7.toByte(),
            0x00,
            ((addr ushr 16) and 0xFF).toByte(),
            ((addr ushr 8) and 0xFF).toByte(),
            (addr and 0xFF).toByte(),
        )
        for (attempt in 0 until 4) {
            if (attempt > 0) pause(50L * attempt)
            val resp = try {
                ecu.request(req, 3000)
            } catch (_: IsoTpException) {
                null
            }
            if (resp != null && resp.size == 1 + PAGE_SIZE && resp.u(0) == 0xF7) {
                return resp.copyOfRange(1, 1 + PAGE_SIZE)
            }
            currentCoroutineContext().ensureActive()
        }
        return null
    }

    private suspend fun stopDump(ecu: EcuClient): Boolean {
        repeat(6) { attempt ->
            if (attempt > 0) pause(200L)
            val resp = try {
                ecu.request(byteArrayOf(0x37), 1000)
            } catch (_: IsoTpException) {
                null
            }
            if (resp != null && resp.isNotEmpty() && resp.u(0) == 0x77) return true
        }
        return false
    }

    private suspend fun pause(ms: Long) {
        val wait = ms * delayScale
        if (wait > 0L) delay(wait)
    }
}
