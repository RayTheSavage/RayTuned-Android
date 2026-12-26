package com.raytunes.rom

/**
 * Encrypts one flash block before it goes out in a TransferData (0x36). The bootloader decrypts
 * each block on the way in with the matching scheme, identified by [dataFormatIdentifier] in the
 * RequestDownload (0x34) that opens the transfer.
 */
interface FlashBlockCipher {
    val dataFormatIdentifier: Int
    fun encrypt(block: ByteArray, blockOffset: Int): ByteArray
}

/**
 * No encryption (dataFormatIdentifier 0x00): sends flash bytes as-is. This is what the ESP32
 * FakeECU/bench simulator accepts (see CUSTOM_ROMS.md — "the FakeECU accepts any key", and it
 * has no cipher implemented either), and it's the right thing to use against the simulator in
 * this repo. It is NOT what a real Subaru bootloader expects.
 */
object NoFlashEncryption : FlashBlockCipher {
    override val dataFormatIdentifier = 0x00
    override fun encrypt(block: ByteArray, blockOffset: Int) = block
}

/**
 * 4-round Feistel flash-block cipher required by the Subaru Hitachi SH72543R/SH72544R bootloader
 * on BOOTLOADER and ROM/CODE blocks (not EEPROM, which is plaintext — see [FlashRegion]).
 *
 * Derived from FastECU (GPL-3.0, `modules/ecu/flash_ecu_subaru_hitachi_sh72543r_can.cpp`,
 * `encrypt_32bit_payload` / `calculate_payload`). Uses the same 32-nibble S-box and 4-round
 * Feistel payload transform as [DensoSh72531PayloadCipher], with the SH72543R/SH72544R 4-word
 * key schedule (`0xB740, 0x42DA, 0xA7CA, 0x5FB1`).
 *
 * ENCRYPT ONLY, on purpose: the ECU's bootloader requires outgoing flash blocks to be encrypted,
 * so RayTuned encrypts its own outgoing ROM during writes and never decrypts third-party locked
 * ROM files (those are refused; see [RomFiles]).
 */
class Ssm4Cipher(private val key: ShortArray) : FlashBlockCipher {
    init {
        require(key.size == 4) { "SH72543/SH72544 flash cipher key schedule must be 4 shorts, got ${key.size}" }
    }

    private val keyInts = IntArray(4) { key[it].toInt() and 0xFFFF }

    /** Hitachi SH72543R / SH72544R 4-word flash encryption key schedule (FastECU, GPL-3.0). */
    object SuperhA {
        val ENCRYPT_KEY = shortArrayOf(0xB740.toShort(), 0x42DA.toShort(), 0xA7CA.toShort(), 0x5FB1.toShort())
    }

    override val dataFormatIdentifier = 0x00 // Bootloader encryption is implicit; see SubaruEcuFlasher

    /** Encrypts outgoing flash blocks 4 bytes at a time using FastECU's 4-round Feistel transform. */
    override fun encrypt(block: ByteArray, blockOffset: Int): ByteArray {
        require(block.size % 4 == 0) { "Flash block cipher encrypts 4 bytes at a time; block size was ${block.size}" }
        return fastEcu4RoundTransform(block, keyInts)
    }
}

/**
 * 4-round Feistel payload cipher used by the 2013–2020 BRZ / FR-S / 86 (Denso SH72531) onboard
 * bootloader for ROM reads (`0xB7`) and writes (`0xB6`).
 *
 * Derived from FastECU (GPL-3.0, `modules/ecu/flash_ecu_subaru_denso_sh72531_can.cpp`,
 * `decrypt_payload` / `encrypt_payload` / `calculate_payload`). Uses the same 32-nibble S-box
 * and 4-round Feistel transform as [Ssm4Cipher], with Denso's 4-word key schedule
 * (`0xC85B, 0x32C0, 0xE282, 0x92A0` encrypt, reversed for decrypt).
 */
object DensoSh72531PayloadCipher {
    private val ENCRYPT_KEYS = intArrayOf(0xC85B, 0x32C0, 0xE282, 0x92A0)
    private val DECRYPT_KEYS = intArrayOf(0x92A0, 0xE282, 0x32C0, 0xC85B)

    fun decrypt(data: ByteArray): ByteArray = fastEcu4RoundTransform(data, DECRYPT_KEYS)

    fun encrypt(data: ByteArray): ByteArray = fastEcu4RoundTransform(data, ENCRYPT_KEYS)
}

/**
 * Shared 4-round Feistel 32-bit payload transform from FastECU (GPL-3.0), used by both
 * Hitachi SH72543R/SH72544R ([Ssm4Cipher]) and Denso SH72531 ([DensoSh72531PayloadCipher]).
 */
private val FASTECU_SUBARU_SBOX = intArrayOf(
    5, 6, 7, 1, 9, 12, 13, 8, 10, 13, 2, 11, 15, 4, 0, 3,
    11, 4, 6, 0, 15, 2, 13, 9, 5, 12, 1, 10, 3, 13, 14, 8,
)

private fun fastEcu4RoundTransform(data: ByteArray, keys: IntArray): ByteArray {
    val len = data.size and 3.inv()
    val out = ByteArray(len)
    var i = 0
    while (i < len) {
        var v = ((data[i].toInt() and 0xFF) shl 24) or
            ((data[i + 1].toInt() and 0xFF) shl 16) or
            ((data[i + 2].toInt() and 0xFF) shl 8) or
            (data[i + 3].toInt() and 0xFF)

        for (ki in 0 until 4) {
            val wordToGenerateIndex = v and 0xFFFF
            val wordToBeEncrypted = (v ushr 16) and 0xFFFF
            var index = (wordToGenerateIndex xor keys[ki]) and 0xFFFF
            index = index or (index shl 16)
            var encKey = 0
            for (n in 0 until 4) {
                encKey = encKey or (FASTECU_SUBARU_SBOX[(index ushr (n * 4)) and 0x1F] shl (n * 4))
            }
            encKey = ((encKey ushr 3) or (encKey shl 13)) and 0xFFFF
            v = ((encKey xor wordToBeEncrypted) and 0xFFFF) or (wordToGenerateIndex shl 16)
        }

        v = (v ushr 16) or (v shl 16)
        out[i] = (v ushr 24).toByte()
        out[i + 1] = (v ushr 16).toByte()
        out[i + 2] = (v ushr 8).toByte()
        out[i + 3] = v.toByte()
        i += 4
    }
    return out
}
