package com.raytunes

import com.raytunes.protocol.FlashException
import com.raytunes.rom.EngineProfile
import com.raytunes.rom.FeistelCipher
import com.raytunes.rom.NoFlashEncryption
import com.raytunes.rom.RomLayouts
import com.raytunes.session.EcuSession
import com.raytunes.session.EngineFlasher
import com.raytunes.session.RomReader
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/**
 * End-to-end bench test, entirely simulated: connect, read the CalID, unlock SecurityAccess with
 * the real Feistel algorithm, write a ROM over the bootloader (0x34/0x36/0x37), reset, then read
 * the ROM back over SSM and confirm it matches what was written. This is CUSTOM_ROMS.md's "step
 * 0" (write a known ROM, read it back, compare) run against a fake ECU — not a real one. See the
 * warnings on [EngineFlasher] and [com.raytunes.rom.FlashBlockCipher] before pointing this at
 * real hardware.
 */
class EngineFlasherTest {

    @After
    fun resetGate() {
        EngineFlasher.WRITE_ENABLED = false
    }

    private val layout = RomLayouts.FA20DIT_HITACHI_2MB
    private val calIdAddress = 0x2F7DD // "LF75300H", from SsmAddressBook.calIdAddresses

    /** A valid, checksummed 2 MB WRX ROM with a known CalID, otherwise random bytes. */
    private fun stockRom(seed: Int = 1): ByteArray {
        val rom = Random(seed).nextBytes(layout.size)
        "LF75300H".toByteArray(Charsets.US_ASCII).copyInto(rom, calIdAddress)
        fun word(at: Int, v: Int) { rom[at] = (v shr 8).toByte(); rom[at + 1] = v.toByte() }
        word(0x6000, 0x5555); word(0x1FFFF2, 0xAAAA); word(0x1FFFE0, 0x5AA5); word(0x1FFFE2, 0x5AA5)
        rom[0x6010] = rom[0x006C]; rom[0x6011] = rom[0x006D] // equalWords: 0x006C == 0x6010
        layout.checksum.fix(rom)
        return rom
    }

    /** A fake bench ECU: OBD-II identify, SSM ROM reads, SecurityAccess, and bootloader flashing. */
    private class FakeBenchEcu(initialRom: ByteArray, maxBlockLen: Int = 0x1002) : EcuLink {
        override val displayName = "fake bench"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null

        var flash: ByteArray = initialRom
        private val maxBlockLenBytes = maxBlockLen
        private var unlockedLevel: Int? = null
        private var inProgrammingSession = false
        private var seed = byteArrayOf(0x11, 0x22, 0x33, 0x44)

        // RequestDownload state
        private var dlAddress = -1
        private var dlRemaining = -1
        private var expectedCounter = 1

        var transferDataCalls = 0; private set
        var sawReset = false; private set

        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)

        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            return when (payload.u(0)) {
                0x01 -> if (payload.size == 2 && payload.u(1) == 0x00) byteArrayOf(0x41, 0x00, 0x80.toByte(), 0, 0, 0) else byteArrayOf(0x7F, 0x01, 0x12)
                0x09 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1VA1A60G9SIM001".toByteArray(Charsets.US_ASCII)
                0xBF -> byteArrayOf(0xFF.toByte(), 0xA2.toByte(), 0x10, 0x11, 0x53, 0x49, 0x4D, 0x30, 0x31) + ByteArray(8) { 0xFF.toByte() }
                0xA0 -> ssmRead(payload)
                0x27 -> securityAccess(payload)
                0x10 -> sessionControl(payload)
                0x34 -> requestDownload(payload)
                0x36 -> transferData(payload)
                0x37 -> transferExit()
                0x11 -> { sawReset = true; inProgrammingSession = false; unlockedLevel = null; byteArrayOf(0x51, 0x01) }
                else -> byteArrayOf(0x7F, payload.u(0).toByte(), 0x11)
            }
        }

        private fun ssmRead(req: ByteArray): ByteArray {
            if (req.size != 6) return byteArrayOf(0x7F, 0xA0.toByte(), 0x13)
            val addr = (req.u(2) shl 16) or (req.u(3) shl 8) or req.u(4)
            val len = req.u(5) + 1
            if (addr + len > flash.size) return byteArrayOf(0x7F, 0xA0.toByte(), 0x31)
            return byteArrayOf(0xE0.toByte()) + flash.copyOfRange(addr, addr + len)
        }

        private fun securityAccess(req: ByteArray): ByteArray {
            if (req.size < 2) return byteArrayOf(0x7F, 0x27, 0x13)
            val sub = req.u(1)
            if (sub % 2 == 1) { // request seed
                return byteArrayOf(0x67, sub.toByte()) + seed
            }
            // send key
            val level = sub - 1
            val key = EngineProfile.WRX_FA20_2015_2021.keysByLevel[level]
                ?: return byteArrayOf(0x7F, 0x27, 0x31)
            val expected = FeistelCipher(key, level).computeKey(seed)
            val got = req.copyOfRange(2, req.size)
            return if (expected.contentEquals(got)) {
                unlockedLevel = level
                byteArrayOf(0x67, sub.toByte())
            } else {
                byteArrayOf(0x7F, 0x27, 0x35) // invalidKey
            }
        }

        private fun sessionControl(req: ByteArray): ByteArray {
            if (req.size < 2) return byteArrayOf(0x7F, 0x10, 0x13)
            if (req.u(1) == 0x02) {
                if (unlockedLevel == null) return byteArrayOf(0x7F, 0x10, 0x33) // securityAccessDenied
                inProgrammingSession = true
                return byteArrayOf(0x50, 0x02)
            }
            return byteArrayOf(0x50, req.u(1).toByte())
        }

        private fun requestDownload(req: ByteArray): ByteArray {
            if (!inProgrammingSession) return byteArrayOf(0x7F, 0x34, 0x22) // conditionsNotCorrect
            if (req.size < 9) return byteArrayOf(0x7F, 0x34, 0x13)
            val addr = (req.u(3) shl 16) or (req.u(4) shl 8) or req.u(5)
            val len = (req.u(6) shl 16) or (req.u(7) shl 8) or req.u(8)
            if (addr < 0 || addr + len > flash.size) return byteArrayOf(0x7F, 0x34, 0x31)
            dlAddress = addr
            dlRemaining = len
            expectedCounter = 1
            return byteArrayOf(0x74, 0x20, (maxBlockLenBytes shr 8).toByte(), maxBlockLenBytes.toByte())
        }

        private fun transferData(req: ByteArray): ByteArray {
            if (dlAddress < 0) return byteArrayOf(0x7F, 0x36, 0x24) // requestSequenceError
            if (req.size < 2) return byteArrayOf(0x7F, 0x36, 0x13)
            val counter = req.u(1)
            if (counter != expectedCounter) return byteArrayOf(0x7F, 0x36, 0x24)
            val data = req.copyOfRange(2, req.size)
            if (data.size > dlRemaining) return byteArrayOf(0x7F, 0x36, 0x31)
            data.copyInto(flash, dlAddress)
            dlAddress += data.size
            dlRemaining -= data.size
            expectedCounter = (expectedCounter + 1) and 0xFF
            transferDataCalls++
            return byteArrayOf(0x76, counter.toByte())
        }

        private fun transferExit(): ByteArray {
            if (dlAddress < 0) return byteArrayOf(0x7F, 0x37, 0x24)
            if (dlRemaining != 0) return byteArrayOf(0x7F, 0x37, 0x24)
            dlAddress = -1
            return byteArrayOf(0x77)
        }
    }

    @Test
    fun refusesToWriteWhenTheGateIsOff() = runBlocking {
        EngineFlasher.WRITE_ENABLED = false
        val rom = stockRom()
        val session = EcuSession(FakeBenchEcu(rom.copyOf()))
        session.connect()
        try {
            EngineFlasher.write(session, rom, layout)
            fail("Should refuse to write while WRITE_ENABLED is false")
        } catch (e: FlashException) {
            assertTrue(e.message!!.contains("WRITE_ENABLED"))
        }
    }

    @Test
    fun refusesAWrongSizeOrBadChecksumRom() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        val goodRom = stockRom()
        val session = EcuSession(FakeBenchEcu(goodRom.copyOf()))
        session.connect()

        val tooShort = ByteArray(100)
        try {
            EngineFlasher.write(session, tooShort, layout)
            fail("Should refuse a wrong-size ROM")
        } catch (e: IllegalArgumentException) {
            // expected
        }

        val badChecksum = goodRom.copyOf().also { it[0x100000] = (it[0x100000] + 1).toByte() }
        try {
            EngineFlasher.write(session, badChecksum, layout)
            fail("Should refuse a ROM with bad checksums")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("checksums"))
        }
    }

    @Test
    fun writesAStockRomBackAndReadsItBackIdentical() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        val toWrite = stockRom(seed = 2)
        // The bench ECU starts with DIFFERENT content, so the test actually proves the write happened.
        val startingFlash = stockRom(seed = 3)
        val fakeEcu = FakeBenchEcu(startingFlash)
        val session = EcuSession(fakeEcu)

        session.connect()
        assertEquals(EngineProfile.WRX_FA20_2015_2021, session.engineSecurityProfile)

        val progress = mutableListOf<Double>()
        val result = EngineFlasher.write(session, toWrite, layout, securityLevel = 1, cipher = NoFlashEncryption) { progress += it }

        assertEquals(toWrite.size, result.bytesWritten)
        assertTrue("should take more than one TransferData call", fakeEcu.transferDataCalls > 1)
        assertTrue(fakeEcu.sawReset)
        assertTrue(progress.isNotEmpty())
        assertEquals(1.0, progress.last(), 0.0)

        // Step 0 of CUSTOM_ROMS.md: read it back and compare.
        val readBack = RomReader.read(session.ecu)
        assertArrayEquals(toWrite, readBack)
    }

    @Test
    fun aWrongKeyIsRejectedAndProgrammingSessionStaysLocked() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        val rom = stockRom()
        val fakeEcu = FakeBenchEcu(rom.copyOf())
        val session = EcuSession(fakeEcu)
        session.connect()

        // Request the seed, then answer with a deliberately wrong key (like a bug or the wrong profile).
        val seedResp = session.ecu.request(byteArrayOf(0x27, 0x01))
        assertEquals(0x67, seedResp.u(0))
        val wrongKey = byteArrayOf(0, 0, 0, 0)
        val keyResp = session.ecu.request(byteArrayOf(0x27, 0x02, *wrongKey))
        assertEquals(0x7F, keyResp.u(0)) // negative response: invalidKey

        // Without a successful unlock, the ECU must refuse to enter the programming session.
        val sessionResp = session.ecu.request(byteArrayOf(0x10, 0x02))
        assertEquals(0x7F, sessionResp.u(0))
        assertFalse(fakeEcu.sawReset)
    }
}
