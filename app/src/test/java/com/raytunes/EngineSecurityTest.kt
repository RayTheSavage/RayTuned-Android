package com.raytunes

import com.raytunes.rom.EngineProfile
import com.raytunes.rom.FeistelCipher
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Verifies [FeistelCipher] for Hitachi SH72543R/SH72544R (FastECU, GPL-3.0) against known
 * seed 0x11223344 test vectors at SecurityAccess levels 1, 3 and 5.
 */
class EngineSecurityTest {

    private val seed = byteArrayOf(0x11, 0x22, 0x33, 0x44)
    private val keys = EngineProfile.WRX_FA20_2015_2021.keysByLevel

    @Test
    fun `level 1 matches expected Feistel seed-key vector`() {
        val key = FeistelCipher(keys.getValue(1), 1).computeKey(seed)
        assertEquals("58CA0642", key.toHexUpper())
    }

    @Test
    fun `level 3 matches expected Feistel seed-key vector`() {
        val key = FeistelCipher(keys.getValue(3), 3).computeKey(seed)
        assertEquals("A01E91C4", key.toHexUpper())
    }

    @Test
    fun `level 5 matches expected Feistel seed-key vector`() {
        val key = FeistelCipher(keys.getValue(5), 5).computeKey(seed)
        assertEquals("9E8313AC", key.toHexUpper())
    }

    @Test
    fun `CalID prefixes resolve to the right profile`() {
        assertEquals(EngineProfile.WRX_FA20_2015_2021, EngineProfile.forCalId("LV9N101C"))
        assertEquals(EngineProfile.WRX_FA20_2015_2021, EngineProfile.forCalId("LF75300H"))
        assertEquals(EngineProfile.WRX_FA20_2015_2021, EngineProfile.forCalId("LF9D010h"))
        assertEquals(EngineProfile.WRX_FA20_2015_2021, EngineProfile.forCalId("LF9G100T"))
        assertEquals(EngineProfile.WRX_FA20_2015_2021, EngineProfile.forCalId("LF9J001T"))
        assertEquals(EngineProfile.WRX_FA20_2015_2021, EngineProfile.forCalId("LF9K001T"))
        assertEquals(null, EngineProfile.forCalId("unknown"))
        assertEquals(null, EngineProfile.forCalId(null))
    }

    @Test
    fun `rejects a wrong-size seed or key`() {
        try {
            FeistelCipher(keys.getValue(1), 1).computeKey(byteArrayOf(1, 2, 3))
            error("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // expected: seed must be 4 bytes
        }
    }

    private fun ByteArray.toHexUpper() = joinToString("") { "%02X".format(it) }
}
