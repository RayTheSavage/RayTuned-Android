package com.raytunes.session

import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.FlashException
import com.raytunes.protocol.IsoTpException
import com.raytunes.rom.DensoSh72531PayloadCipher
import com.raytunes.transport.toHex
import com.raytunes.transport.u
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Writes a 1.25 MB (`0x140000`) plaintext ROM to a **2013–2020 Subaru BRZ / Scion FR-S / Toyota 86**
 * (Denso SH72531) over CAN (`0x7E0 / 0x7E8`), ported directly from FastECU's
 * `modules/ecu/flash_ecu_subaru_denso_sh72531_can.cpp` (`sub_ecu_denso_sh72531_can`).
 *
 * Also supports **OBK Boot-Loop Recovery** (`recoveryOnly = true`): if a previous flash was
 * interrupted, the ECU's untouched `0x0000..0x7FFF` Onboard Kernel (OBK) responds `10 5F -> 50 5F`,
 * skipping normal OBD/security entry and re-flashing the stock ROM directly over USB.
 *
 * Exact FastECU write sequence:
 *   1. Check OBK active (`10 5F -> 50 5F`); if not active (and `!recoveryOnly`), run
 *      [DensoSh72531Reader.connectBootloader] (in-car quiet + `27 61/62` + `10 62`, or bench `10 43` + `10 42`).
 *   2. RequestDownload (`34 04 44 00 00 80 00 00 13 7F 00` -> `74 20 01 05`).
 *   3. Erase flash (`31 01 02 01 FF FF FF FF` -> `71 01 02`, waiting through `7F 31 78` pending).
 *   4. Encrypt `0x008000..0x13FEFF` with [DensoSh72531PayloadCipher.encrypt] and send 256-byte
 *      pages via `B6 00 <a2> <a1> <a0> <256B>` (expect `F6`, retrying each page up to 4 times).
 *   5. RequestTransferExit (`37` -> `77`, up to 6 tries).
 *   6. Hardware checksum verify (`31 01 02 02 01` -> `71 01 02`, handling `7F 31 78` pending and
 *      failing immediately on `7F 31 22`).
 */
object DensoSh72531Flasher {
    const val ROM_SIZE = DensoSh72531Reader.ROM_SIZE
    const val WRITE_START = DensoSh72531Reader.READ_START
    const val WRITE_LENGTH = DensoSh72531Reader.READ_LENGTH
    const val PAGE_SIZE = DensoSh72531Reader.PAGE_SIZE

    /** Multiplier for pauses and retry backoffs (1L on hardware; 0L in unit tests). */
    @Volatile internal var delayScale: Long = 1L

    class Result(val bytesWritten: Int)

    suspend fun write(
        session: EcuSession,
        fullRom: ByteArray,
        writeLength: Int = WRITE_LENGTH,
        recoveryOnly: Boolean = false,
        onNote: (String) -> Unit = {},
        onProgress: (Double) -> Unit = {},
    ): Result {
        if (!EngineFlasher.WRITE_ENABLED) {
            throw FlashException("Writing is turned off (EngineFlasher.WRITE_ENABLED = false).")
        }
        require(fullRom.size == ROM_SIZE) { "BRZ / SH72531 ROM must be $ROM_SIZE bytes (1.25 MB), got ${fullRom.size}." }
        require(writeLength > 0 && writeLength <= WRITE_LENGTH && writeLength % PAGE_SIZE == 0) {
            "writeLength must be a positive multiple of $PAGE_SIZE up to $WRITE_LENGTH, got $writeLength"
        }

        val ecu = session.ecu
        val plainRegion = fullRom.copyOfRange(WRITE_START, WRITE_START + writeLength)
        val encryptedRegion = DensoSh72531PayloadCipher.encrypt(plainRegion)
        var carQuieted = false

        try {
            val obkActive = DensoSh72531Reader.probeObkActive(ecu)
            if (recoveryOnly) {
                if (!obkActive) {
                    throw FlashException(
                        "No BRZ / 86 ECU responded in Onboard Kernel recovery mode (10 5F -> 50 5F). " +
                            "Make sure ignition is ON and the USB cable is plugged in. Nothing was erased.",
                    )
                }
                onNote("BRZ Onboard Kernel (OBK) detected (50 5F). Proceeding with recovery flash…")
            } else if (obkActive) {
                onNote("BRZ Onboard Kernel (OBK) is already active (50 5F) — skipping session/security handshake.")
            } else {
                try {
                    DensoSh72531Reader.connectBootloader(session, onNote) { carQuieted = true }
                } catch (e: RomReadException) {
                    throw FlashException(e.message ?: "Failed to enter BRZ SH72531 bootloader.")
                }
            }

            onNote("Opening SH72531 download window (0x%06X, %d KB)…".format(Locale.US, WRITE_START, writeLength / 1024))
            requestDownload(ecu, WRITE_START, writeLength)

            onNote("Erasing BRZ ECU flash (do not turn off ignition or unplug)…")
            eraseFlash(ecu)

            onNote("Writing %d KB encrypted flash blocks…".format(Locale.US, writeLength / 1024))
            val totalPages = writeLength / PAGE_SIZE
            var lastProgressPage = -1
            for (pageIdx in 0 until totalPages) {
                currentCoroutineContext().ensureActive()
                val offset = pageIdx * PAGE_SIZE
                val addr = WRITE_START + offset
                val pageData = encryptedRegion.copyOfRange(offset, offset + PAGE_SIZE)
                writePageWithRetry(ecu, addr, pageData)
                if (pageIdx - lastProgressPage >= 32 || pageIdx == totalPages - 1) {
                    lastProgressPage = pageIdx
                    onProgress((pageIdx + 1).toDouble() / totalPages)
                }
            }

            onNote("Closing flash transfer (0x37)…")
            requestTransferExit(ecu)

            pause(100L)
            onNote("Verifying ECU hardware checksum (0x0202)…")
            verifyChecksum(ecu)
            onNote("BRZ / 86 flash complete and checksum verified!")
            return Result(writeLength)
        } finally {
            if (carQuieted) {
                withContext(NonCancellable) {
                    runCatching { SubaruEcuFlasher.broadcastFrames(session.link, ecu.responseId, wake = true) }
                }
            }
        }
    }

    private suspend fun requestDownload(ecu: EcuClient, start: Int, length: Int) {
        val req = byteArrayOf(
            0x34, 0x04, 0x44,
            (start ushr 24).toByte(), (start ushr 16).toByte(), (start ushr 8).toByte(), start.toByte(),
            (length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte(),
        )
        val resp = try {
            ecu.request(req, 3000)
        } catch (e: IsoTpException) {
            throw FlashException("BRZ ECU did not answer RequestDownload (0x34): ${e.message}")
        }
        if (resp.size >= 4 && resp.u(0) == 0x74 && resp.u(1) == 0x20 && resp.u(2) == 0x01 && resp.u(3) == 0x05) return
        val nrc = if (resp.size >= 3 && resp.u(0) == 0x7F) resp.u(2) else null
        throw FlashException("BRZ ECU rejected RequestDownload (0x34): ${resp.toHex()}", nrc = nrc)
    }

    private suspend fun eraseFlash(ecu: EcuClient) {
        val req = byteArrayOf(
            0x31, 0x01, 0x02, 0x01,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        )
        // EcuClient.request automatically waits through 0x7F 31 78 ResponsePending up to its 60 s deadline.
        val resp = try {
            ecu.request(req, 30_000)
        } catch (e: IsoTpException) {
            throw FlashException("BRZ flash erase timed out: ${e.message}")
        }
        if (resp.size >= 3 && resp.u(0) == 0x71 && resp.u(1) == 0x01 && resp.u(2) == 0x02) return
        val nrc = if (resp.size >= 3 && resp.u(0) == 0x7F) resp.u(2) else null
        throw FlashException("BRZ flash erase failed: ${resp.toHex()}", nrc = nrc)
    }

    private suspend fun writePageWithRetry(ecu: EcuClient, addr: Int, pageData: ByteArray) {
        val req = ByteArray(5 + PAGE_SIZE)
        req[0] = 0xB6.toByte()
        req[1] = 0x00
        req[2] = ((addr ushr 16) and 0xFF).toByte()
        req[3] = ((addr ushr 8) and 0xFF).toByte()
        req[4] = (addr and 0xFF).toByte()
        pageData.copyInto(req, destinationOffset = 5)

        var lastResp: String = "no response"
        for (attempt in 0 until 4) {
            if (attempt > 0) pause(50L * attempt)
            val resp = try {
                ecu.request(req, 3000)
            } catch (e: IsoTpException) {
                lastResp = e.message ?: "timeout"
                null
            }
            if (resp != null && resp.isNotEmpty() && resp.u(0) == 0xF6) return
            if (resp != null) lastResp = resp.toHex()
            currentCoroutineContext().ensureActive()
        }
        throw FlashException(
            "BRZ ECU stopped acknowledging write block at 0x%06X ($lastResp). Keep ignition ON and use Recovery Flash with your stock ROM.".format(Locale.US, addr),
        )
    }

    private suspend fun requestTransferExit(ecu: EcuClient) {
        repeat(6) { attempt ->
            if (attempt > 0) pause(200L)
            val resp = try {
                ecu.request(byteArrayOf(0x37), 1500)
            } catch (_: IsoTpException) {
                null
            }
            if (resp != null && resp.isNotEmpty() && resp.u(0) == 0x77) return
        }
        throw FlashException("BRZ ECU did not acknowledge RequestTransferExit (0x37).")
    }

    private suspend fun verifyChecksum(ecu: EcuClient) {
        val req = byteArrayOf(0x31, 0x01, 0x02, 0x02, 0x01)
        val resp = try {
            ecu.request(req, 15_000)
        } catch (e: IsoTpException) {
            throw FlashException("BRZ checksum verification timed out: ${e.message}")
        }
        if (resp.size >= 3 && resp.u(0) == 0x71 && resp.u(1) == 0x01 && resp.u(2) == 0x02) return
        if (resp.size >= 3 && resp.u(0) == 0x7F && resp.u(1) == 0x31 && resp.u(2) == 0x22) {
            throw FlashException(
                "BRZ ECU reported ROM checksum error (7F 31 22) — flash checksum does not match. Do not turn off ignition; run Recovery Flash with your stock ROM.",
                nrc = 0x22,
            )
        }
        val nrc = if (resp.size >= 3 && resp.u(0) == 0x7F) resp.u(2) else null
        throw FlashException("BRZ checksum verification failed: ${resp.toHex()}", nrc = nrc)
    }

    private suspend fun pause(ms: Long) {
        val wait = ms * delayScale
        if (wait > 0L) delay(wait)
    }
}
