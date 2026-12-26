package com.raytunes

import com.raytunes.rom.Ssm4Cipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/**
 * Verifies the reconstructed SSM4 cipher (see FlashBlockCipher.kt) against the one real-world
 * data point available — CUSTOM_ROMS.md's note that empty/erased flash (FF FF FF FF) encrypted
 * to 94 14 78 D7 in a real capture — plus internal encrypt/decrypt round-trip consistency.
 */
class Ssm4CipherTest {

    private val encryptor = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY)

    @Test
    fun `matches the real captured empty-flash ciphertext`() {
        val emptyFlash = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val result = encryptor.encrypt(emptyFlash, 0)
        assertEquals("941478D7", result.toHexUpper())
    }

    @Test
    fun `encrypt then decrypt recovers the original for many random blocks`() {
        val random = Random(1)
        repeat(2000) {
            val plain = ByteArray(4) { random.nextInt(256).toByte() }
            val cipher = encryptor.encrypt(plain, 0)
            val recovered = Ssm4TestInverse.invert(cipher)
            assertArrayEquals(plain, recovered)
        }
    }

    @Test
    fun `encrypts a multi-block buffer 4 bytes at a time independently`() {
        val plain = ByteArray(16) { it.toByte() }
        val encrypted = encryptor.encrypt(plain, 0)
        // Same as encrypting each 4-byte quad on its own (ECB-style, no chaining).
        for (i in 0 until 4) {
            val quad = plain.copyOfRange(i * 4, i * 4 + 4)
            val expected = encryptor.encrypt(quad, 0)
            assertArrayEquals(expected, encrypted.copyOfRange(i * 4, i * 4 + 4))
        }
    }

    private fun ByteArray.toHexUpper() = joinToString("") { "%02X".format(it) }
}
