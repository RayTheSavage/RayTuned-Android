package com.raytunes

import com.raytunes.rom.RomFingerprint
import com.raytunes.rom.RomStatus
import com.raytunes.rom.RomVerifier
import com.raytunes.rom.StockRom
import com.raytunes.rom.StockRomList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Uses fake 64 KB "ROMs": random code/data with the last 8 KB unused (0xFF), like real flash.
 * RayTuned embeds no signature of its own, so a ROM is only ever verified-stock or unverified.
 */
class RomCheckTest {

    private val stock: ByteArray = ByteArray(0x10000).also { rom ->
        Random(7).nextBytes(rom)
        for (i in 0xE000 until rom.size) rom[i] = 0xFF.toByte()
    }
    private val stockList = StockRomList(listOf(StockRom("4A10C0D007", RomFingerprint.hex(RomFingerprint.sha256(stock)), "test stock")))
    private val verifier = RomVerifier(stockList)

    @Test
    fun factoryRomIsVerifiedStock() {
        val status = verifier.classify(stock, "4A10C0D007")
        assertTrue(status is RomStatus.VerifiedStock)
    }

    @Test
    fun anUnknownRomIsUnverified() {
        val foreign = stock.copyOf().also { it[0x4000] = 0x55 } // same ROM ID, one byte changed
        val status = verifier.classify(foreign, "4A10C0D007")
        assertTrue(status is RomStatus.Unverified)
    }

    @Test
    fun badChecksumsAreAlwaysBlocked() {
        val status = verifier.classify(stock, "4A10C0D007", checksumsValid = false)
        assertTrue(status is RomStatus.Damaged)
    }

    @Test
    fun stockListParsesCsv() {
        val list = StockRomList.parse(
            "# comment\nromId,sha256,description\n4A10C0D007,${"ab".repeat(32)},2017 WRX MT\nbad,line\n",
        )
        assertEquals(1, list.entries.size)
        assertEquals("2017 WRX MT", list.entries[0].description)
    }
}
