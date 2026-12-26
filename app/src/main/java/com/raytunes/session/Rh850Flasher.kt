package com.raytunes.session

import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.FlashException
import com.raytunes.protocol.Rh850Gateway
import com.raytunes.protocol.SecurityAccessException
import com.raytunes.protocol.SubUds
import com.raytunes.protocol.UdsFlash
import com.raytunes.rom.RomLayouts
import com.raytunes.rom.Ssm4Cipher
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Reads and writes the 2022+ WRX (FA24DIT, RH850) engine ECU's flash directly over UDS — no kernel
 * upload, the way the factory/FastECU flow does. From FastECU's RH850 module (its own notes say
 * this was checked against stock images and a live flash session), generalised onto this app's
 * existing UDS/cipher primitives:
 *
 *   1. [Rh850Gateway.disarm] — the central gateway must let diagnostic traffic through first.
 *   2. Extended session + SecurityAccess on the engine's own address (0x7A2), level 5 to read,
 *      level 1 to flash (see [com.raytunes.rom.EngineProfile.WRX_FA24_2022_PLUS]).
 *   3. Read: ReadMemoryByAddress (0x23), plaintext, [FLASH_BASE]..+0x3F0000.
 *      Write: RoutineControl erase (0xFF00), RequestDownload (0x34, dataFormatIdentifier 0x04 —
 *      FastECU's own marker for this ECU's cipher), TransferData (0x36) with each block run through
 *      [Ssm4Cipher] (the same key as the 2015–2021 bootloader — FastECU's "Feistel transport" is the
 *      same algorithm), RequestTransferExit (0x37), a best-effort checksum-verify routine (0xFF01).
 *
 * NEVER RUN ON REAL HARDWARE: every step above is unconfirmed by RayTuned itself. Gated by the same
 * [EngineFlasher.WRITE_ENABLED] switch as the 2015–2021 write path.
 */
object Rh850Flasher {
    /** CPU address of file offset 0 (the image excludes the 64 KB boot block; see [RomLayouts.FA24DIT_RH850]). */
    const val FLASH_BASE = 0x10000
    const val READ_CHUNK = 0x32
    private const val ERASE_ROUTINE = 0xFF00
    private const val VERIFY_ROUTINE = 0xFF01

    class Result(val bytesWritten: Int)

    /** Reads the live calibration ID (UDS 0x22 F194), e.g. "LHBKC40M". Null if nothing answers. */
    suspend fun readCalId(link: EcuLink): String? {
        for ((tester, ecuId) in listOf(SubUds.RH850_TESTER_ID to SubUds.RH850_ECU_ID, 0x7DF to 0x7E8)) {
            val resp = runCatching { EcuClient(link, tester, ecuId).request(byteArrayOf(0x22, 0xF1.toByte(), 0x94.toByte()), 1000) }.getOrNull()
                ?: continue
            if (resp.size < 4 || resp.u(0) != 0x62 || resp.u(1) != 0xF1 || resp.u(2) != 0x94) continue
            val id = String(resp.copyOfRange(3, resp.size), Charsets.US_ASCII).trim('\u0000', ' ')
            if (id.isNotEmpty()) return id
        }
        return null
    }

    /**
     * Reads [maxLength] bytes (default: the whole 0x3F0000 image) from the ECU's flash. Disarms the
     * gateway and unlocks level 5 itself, every call — simple and safe, at the cost of repeating a
     * little CAN traffic (SecurityAccess answers an all-zero seed, and returns at once, if already
     * unlocked this session).
     */
    suspend fun read(
        session: EcuSession,
        maxLength: Int = RomLayouts.FA24DIT_RH850.size,
        onNote: (String) -> Unit = {},
        onProgress: (Double) -> Unit = {},
    ): ByteArray {
        val ecu = EcuClient(session.link, SubUds.RH850_TESTER_ID, SubUds.RH850_ECU_ID)
        var inExtendedSession = false
        try {
            try {
                Rh850Gateway.disarm(session.link, onNote)
                UdsFlash.sessionControl(ecu, UdsFlash.EXTENDED_SESSION)
                inExtendedSession = true
                session.unlockEngineSecurity(level = 5, target = ecu)
            } catch (e: SecurityAccessException) {
                throw RomReadException("Couldn't unlock this ECU to read it: ${e.message}")
            }

            val size = minOf(RomLayouts.FA24DIT_RH850.size, maxLength)
            val rom = ByteArray(size)
            var a = 0
            while (a < size) {
                currentCoroutineContext().ensureActive()
                val n = minOf(READ_CHUNK, size - a)
                val block = try {
                    UdsFlash.readMemoryByAddress(ecu, FLASH_BASE + a, n)
                } catch (e: FlashException) {
                    throw RomReadException("The ECU stopped answering at file offset 0x%06X: ${e.message}".format(a), address = a, partial = rom.copyOf(a))
                }
                block.copyInto(rom, a)
                a += n
                if (a % (READ_CHUNK * 64) == 0 || a >= size) onProgress(a.toDouble() / size)
            }
            return rom
        } finally {
            if (inExtendedSession) {
                withContext(NonCancellable) {
                    runCatching { UdsFlash.sessionControl(ecu, UdsFlash.DEFAULT_SESSION) }
                }
            }
        }
    }

    /** A backup: reads the ROM twice and only returns it if both reads are identical. */
    suspend fun backup(session: EcuSession, onNote: (String) -> Unit = {}, onProgress: (String, Double) -> Unit = { _, _ -> }): RomBackup {
        val first = read(session, onNote = onNote) { onProgress("Reading ROM", it) }
        val second = read(session, onNote = {}) { onProgress("Reading again to check", it) }
        if (!first.contentEquals(second)) throw RomReadException("The two reads don't match. Check the cable and try again.")
        return RomBackup(first, stoppedAt = null)
    }

    /**
     * Writes [rom] (exactly [RomLayouts.FA24DIT_RH850.size] bytes, checksum already fixed) to the ECU.
     * Bench ECU only — see [EngineFlasher.WRITE_ENABLED]. Erases first: the ECU has no working ROM from
     * that point until this finishes, so a verified backup must exist before calling this.
     */
    suspend fun write(session: EcuSession, rom: ByteArray, onNote: (String) -> Unit = {}, onProgress: (Double) -> Unit = {}): Result {
        if (!EngineFlasher.WRITE_ENABLED) {
            throw FlashException("Writing is turned off (EngineFlasher.WRITE_ENABLED = false). Bench ECU only.")
        }
        require(rom.size == RomLayouts.FA24DIT_RH850.size) { "Expected ${RomLayouts.FA24DIT_RH850.size} bytes, got ${rom.size}" }
        require(RomLayouts.FA24DIT_RH850.checksum.isValid(rom)) { "Won't write a ROM whose checksums are wrong." }

        val ecu = EcuClient(session.link, SubUds.RH850_TESTER_ID, SubUds.RH850_ECU_ID)
        try {
            Rh850Gateway.disarm(session.link, onNote)
            UdsFlash.sessionControl(ecu, UdsFlash.EXTENDED_SESSION)
            session.unlockEngineSecurity(level = 1, target = ecu)

            onNote("Erasing flash (RoutineControl 0xFF00)…")
            UdsFlash.routineControl(ecu, UdsFlash.ROUTINE_START, ERASE_ROUTINE, alfidAddrLen(rom.size))

            val maxBlock = UdsFlash.requestDownload(ecu, FLASH_BASE, rom.size, dataFormatIdentifier = 0x04, addressBytes = 4, lengthBytes = 4)
            require(maxBlock >= 6) { "ECU reported maxNumberOfBlockLength=$maxBlock, too small for 4-byte cipher blocks." }
            // Ssm4Cipher encrypts 4 bytes at a time; keep every chunk a multiple of 4 within maxBlock - 2.
            val chunkSize = ((maxBlock - 2).coerceIn(4, rom.size) / 4) * 4
            val cipher = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY)

            var offset = 0
            var counter = 1
            while (offset < rom.size) {
                currentCoroutineContext().ensureActive()
                val n = minOf(chunkSize, rom.size - offset)
                val plain = rom.copyOfRange(offset, offset + n)
                UdsFlash.transferData(ecu, counter, cipher.encrypt(plain, offset))
                offset += n
                counter = (counter + 1) and 0xFF
                onProgress(offset.toDouble() / rom.size)
            }
            UdsFlash.requestTransferExit(ecu)

            runCatching { UdsFlash.routineControl(ecu, UdsFlash.ROUTINE_START, VERIFY_ROUTINE, alfidAddrLen(rom.size)) }
                .onSuccess { onNote("The ECU's own checksum-verify routine passed.") }
                .onFailure { onNote("The ECU's own checksum-verify routine didn't confirm it (${it.message}); the read-back check is what decides this.") }
        } catch (e: SecurityAccessException) {
            throw FlashException("Couldn't unlock the ECU: ${e.message}")
        }
        runCatching { UdsFlash.ecuReset(ecu) }
        return Result(rom.size)
    }

    /** `[0x44][addr 4 bytes][len 4 bytes]`: the RoutineControl parameters the erase and verify routines take. */
    private fun alfidAddrLen(length: Int): ByteArray {
        val addr = FLASH_BASE
        return byteArrayOf(
            0x44,
            (addr shr 24).toByte(), (addr shr 16).toByte(), (addr shr 8).toByte(), addr.toByte(),
            (length shr 24).toByte(), (length shr 16).toByte(), (length shr 8).toByte(), length.toByte(),
        )
    }
}
