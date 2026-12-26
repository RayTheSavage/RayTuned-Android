package com.raytunes.rom

/**
 * A ROM file made ready to write: always the full plaintext ECU image. [full] is the whole ROM from
 * address 0. If the file held only the code region the first 0x6000 bytes (the bootloader area, which is
 * never written) are 0xFF.
 */
class WriteImage(
    val layout: RomLayout,
    val region: FlashRegion,
    val full: ByteArray,
    /** The file held only the code region (0x1FA000 / 0x27A000 bytes), not the boot area. */
    val codeOnly: Boolean,
)

/**
 * ROM files RayTuned works with are plaintext: a full 2 MB / 2.5 MB image (what the app reads and the
 * web editor saves), or just the plaintext code region. Files another tuning tool saves ENCRYPTED
 * (its captures start F1 35 FA 11) are refused, never decrypted: RayTuned doesn't open other tools' maps.
 * Writing needs the plaintext code region, which [SubaruEcuFlasher] encrypts itself for the bootloader.
 */
object RomFiles {
    /** Where the code region starts in a full image (after the 3 bootloader blocks). */
    const val CODE_START = 0x6000

    /** What the user is told when they pick another tool's encrypted file. */
    const val ENCRYPTED_FILE_MESSAGE =
        "This file is encrypted the way other tuning tools save their ROMs. RayTuned doesn't open " +
            "other tools' files. Use a ROM read by RayTuned or saved by the RayTuned editor."

    /** The code region of a full ROM image (empty if it's too short to have one). */
    fun codeOf(full: ByteArray): ByteArray =
        if (full.size > CODE_START) full.copyOfRange(CODE_START, full.size) else ByteArray(0)

    /**
     * An encrypted ROM file from another tool: a known ROM size whose first code bytes are the encrypted
     * form of the 55 55 FF FF header (F1 35 FA 11) instead of the header itself.
     */
    fun isOtherToolsEncryptedFile(bytes: ByteArray): Boolean {
        val codeAt = when (bytes.size) {
            FlashRegion.ROM_CODE_2MB.size, FlashRegion.ROM_CODE_2_5MB.size, RomLayouts.FA24DIT_RH850.size -> 0
            FlashRegion.ROM_CODE_2MB.size + CODE_START, FlashRegion.ROM_CODE_2_5MB.size + CODE_START -> CODE_START
            RomLayouts.FA24DIT_RH850.size + 0x10000 -> 0x10000
            else -> return false
        }
        return bytes.copyOfRange(codeAt, codeAt + 4).contentEquals(SUBARU_SH72543_ID_BYTES)
    }

    /**
     * A ROM file as the table viewer wants it: the plaintext image its definitions are addressed in.
     *  - 2015–2021: a plaintext code-only file becomes the full image.
     *  - 2022+: a 4 MB image loses its 64 KB boot block (the definitions use the 4032 KB image), only if
     *    a 2022+ calibration ID is then found.
     * Anything else (including other tools' encrypted files) is returned unchanged.
     */
    fun forViewing(bytes: ByteArray): ByteArray {
        if (isOtherToolsEncryptedFile(bytes)) return bytes
        forWrite(bytes)?.let { img -> return if (img.codeOnly) img.full else bytes }
        val fa24 = RomLayouts.FA24DIT_RH850
        if (bytes.size != fa24.size + 0x10000) return bytes
        val image = bytes.copyOfRange(0x10000, bytes.size)
        return if (fa24.calId(image) != null) image else bytes
    }

    /** Null if the file isn't a ROM RayTuned knows how to write (wrong size, encrypted, or no known layout). */
    fun forWrite(bytes: ByteArray): WriteImage? {
        if (isOtherToolsEncryptedFile(bytes)) return null
        val full2 = FlashRegion.ROM_CODE_2MB
        val full25 = FlashRegion.ROM_CODE_2_5MB
        val (region, codeOnly) = when (bytes.size) {
            full2.size + CODE_START -> full2 to false
            full25.size + CODE_START -> full25 to false
            full2.size -> full2 to true
            full25.size -> full25 to true
            else -> return null
        }
        val full = if (codeOnly) {
            ByteArray(region.size + CODE_START).also { it.fill(0xFF.toByte()); bytes.copyInto(it, CODE_START) }
        } else bytes.copyOf()
        val layout = RomLayouts.all.firstOrNull { it.size == full.size && it.calId(full) != null } ?: return null
        return WriteImage(layout, region, full, codeOnly = codeOnly)
    }
}
