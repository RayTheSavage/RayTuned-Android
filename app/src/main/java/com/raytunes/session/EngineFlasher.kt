package com.raytunes.session

import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.FlashException
import com.raytunes.protocol.SecurityAccessException
import com.raytunes.protocol.UdsFlash
import com.raytunes.rom.EngineProfile
import com.raytunes.rom.FlashBlockCipher
import com.raytunes.rom.NoFlashEncryption
import com.raytunes.rom.RomLayout

/**
 * Writes a whole ROM to the engine ECU over the bootloader: unlock -> programming session ->
 * RequestDownload -> TransferData (one call per block) -> RequestTransferExit -> reset.
 *
 * **SUPERSEDED for real hardware (2026-11-16):** this used generic UDS flashing (standard
 * TransferData 0x36 with a block counter, 3-byte ROM-file-relative addressing) as a reasonable
 * guess before the real protocol was known. read_write.txt / write_areas.txt now show the real
 * SH72543/SH72544 bootloader uses a different, Subaru-specific sequence — see
 * [SubaruEcuFlasher], which is the one grounded in the real documented protocol (custom
 * SubaruTransferRequest 0xB6, 32-bit absolute addressing, per-block RequestDownload/Exit).
 * This class is kept because it's still a working generic-UDS reference and its tests pass, but
 * **don't point it at real hardware** — use [SubaruEcuFlasher] instead.
 *
 * Both still need the real SSM4 block cipher before an encrypted region can actually be written
 * to a real car (see FlashBlockCipher.kt).
 *
 * [WRITE_ENABLED] is the one on/off switch the UI should check before offering a write at all —
 * flip it off again if you're not actively bench testing. [SubaruEcuFlasher] checks the same flag.
 */
object EngineFlasher {
    /** Master switch gating ROM write UI and flash execution across all flashers. */
    @Volatile var WRITE_ENABLED = true

    class Result(val bytesWritten: Int)

    /**
     * Writes [rom] (which must already satisfy [layout]'s checksum) to the ECU starting at
     * address 0. [securityLevel] picks which SecurityAccess level to unlock first (see
     * [EcuSession.unlockEngineSecurity]); [cipher] encrypts each block before it's sent.
     *
     * [profile] overrides which security profile/key to use, for a bench rig that doesn't echo a
     * real calibration ID so [EcuSession.engineSecurityProfile] can't auto-detect it. Leave it
     * null on a real car — only the operator of a known test rig should be picking this manually.
     */
    suspend fun write(
        session: EcuSession,
        rom: ByteArray,
        layout: RomLayout,
        securityLevel: Int = 1,
        cipher: FlashBlockCipher = NoFlashEncryption,
        profile: EngineProfile? = null,
        onProgress: (Double) -> Unit = {},
    ): Result {
        if (!WRITE_ENABLED) {
            throw FlashException("Writing is turned off (EngineFlasher.WRITE_ENABLED = false). Bench ECU only — read the warning above it before flipping it on.")
        }
        require(layout.checksum.isValid(rom)) { "Won't write a ROM whose checksums are wrong." }
        require(rom.size == layout.size) { "ROM is ${rom.size} bytes, expected ${layout.size} for ${layout.name}." }

        val ecu = session.ecu
        try {
            session.unlockEngineSecurity(securityLevel, profile)
            UdsFlash.sessionControl(ecu, UdsFlash.PROGRAMMING_SESSION)
            val maxBlock = UdsFlash.requestDownload(ecu, address = 0, length = rom.size, dataFormatIdentifier = cipher.dataFormatIdentifier)
            // 2 bytes of every TransferData are the service id and block counter, not payload.
            val chunkSize = (maxBlock - 2).coerceIn(1, rom.size.coerceAtLeast(1))

            var offset = 0
            var counter = 1
            while (offset < rom.size) {
                val n = minOf(chunkSize, rom.size - offset)
                val plain = rom.copyOfRange(offset, offset + n)
                UdsFlash.transferData(ecu, counter, cipher.encrypt(plain, offset))
                offset += n
                counter = (counter + 1) and 0xFF
                onProgress(offset.toDouble() / rom.size)
            }
            UdsFlash.requestTransferExit(ecu)
        } catch (e: SecurityAccessException) {
            throw FlashException("Couldn't unlock the ECU: ${e.message}")
        }
        UdsFlash.ecuReset(ecu)
        return Result(rom.size)
    }
}
