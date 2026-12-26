package com.raytunes

import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.Rh850Gateway
import com.raytunes.protocol.SecurityAccessException
import com.raytunes.rom.EngineProfile
import com.raytunes.rom.RomLayouts
import com.raytunes.rom.Ssm4Cipher
import com.raytunes.session.EcuSession
import com.raytunes.session.EngineFlasher
import com.raytunes.session.Rh850Flasher
import com.raytunes.session.RomReadException
import com.raytunes.session.WritePreflight
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/**
 * 2022+ WRX (FA24DIT, RH850): the real-ECU-UDS read/write path (central gateway, AES SecurityAccess,
 * ReadMemoryByAddress, RequestDownload/TransferData), from FastECU's RH850 module. NEVER RUN ON REAL
 * HARDWARE — this only proves the app's side of the protocol against a simulated ECU.
 */
class Rh850FlasherTest {

    @After
    fun resetGate() {
        EngineFlasher.WRITE_ENABLED = false
    }

    /**
     * A central gateway + engine ECU pair, simulated: the gateway (0x763/0x76B) must be disarmed with
     * [gatewayKeyIndex] (or any candidate, if null) before the engine (0x7A2/0x7AA) allows
     * ReadMemoryByAddress or flashing; the engine itself needs its own SecurityAccess level (5 read,
     * 1 write) on top of that.
     */
    private class FakeRh850(initialRom: ByteArray, val calId: String = "LHBKC40M", val gatewayKeyIndex: Int? = 0) : EcuLink {
        override val displayName = "fake rh850"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null

        val rom = initialRom.copyOf()
        var transferCount = 0
        var erased = false
        var resetCalled = false
        private var gatewayExtended = false
        private var gatewayUnlocked = false
        private var gatewaySeed = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        private var engineExtended = false
        private var engineUnlockedLevel: Int? = null
        private var engineSeed = byteArrayOf(16, 15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1)
        private var pendingDownload: Pair<Int, Int>? = null // address, length
        private var expectedCounter = 1

        private fun neg(sid: Int, nrc: Int) = byteArrayOf(0x7F, sid.toByte(), nrc.toByte())
        private fun aes128(key: ByteArray, seed: ByteArray): ByteArray {
            val cipher = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"))
            return cipher.doFinal(seed)
        }

        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)

        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray =
            when {
                txId == Rh850Gateway.TESTER_ID && rxId == Rh850Gateway.ECU_ID -> gateway(payload)
                txId == 0x7A2 && rxId == 0x7AA -> engine(payload)
                txId == 0x7E0 && rxId == 0x7E8 -> obd(payload) // plain OBD-II: what EcuSession.identify() uses
                else -> throw com.raytunes.protocol.IsoTpException("No response from ECU (timeout)")
            }

        /** Just enough OBD-II for EcuSession.identify() to recognise this as a 2022+ WRX (no SSM, no UDS here). */
        private fun obd(p: ByteArray): ByteArray = when (p.u(0)) {
            0x01 -> if (p.size == 2 && p.u(1) == 0x00) byteArrayOf(0x41, 0x00, 0x18, 0, 0, 0) else neg(0x01, 0x12)
            0x09 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1VBAF67N9800001".toByteArray(Charsets.US_ASCII)
            else -> neg(p.u(0), 0x11) // no SSM (0xBF/0xA0/0xA8) on this bus segment
        }

        private fun gateway(p: ByteArray): ByteArray { return when (p.u(0)) {
            0x10 -> { gatewayExtended = p.u(1) == 0x03; byteArrayOf(0x50, p[1]) }
            0x27 -> {
                if (!gatewayExtended) return neg(0x27, 0x22)
                when (p.u(1)) {
                    0x07 -> byteArrayOf(0x67, 0x07, *gatewaySeed)
                    0x08 -> {
                        val sent = p.copyOfRange(2, p.size)
                        val matchesAny = Rh850Gateway.CANDIDATE_KEYS.indices.any { i ->
                            (gatewayKeyIndex == null || gatewayKeyIndex == i) && aes128(Rh850Gateway.CANDIDATE_KEYS[i], gatewaySeed).contentEquals(sent)
                        }
                        if (matchesAny) { gatewayUnlocked = true; byteArrayOf(0x67, 0x08) } else neg(0x27, 0x35)
                    }
                    else -> neg(0x27, 0x12)
                }
            }
            0x31 -> {
                if (!gatewayUnlocked) return neg(0x31, 0x33)
                val routineId = (p.u(2) shl 8) or p.u(3)
                if (p.u(1) == 0x01 && routineId == 0x0200) byteArrayOf(0x71, 0x01, p[2], p[3]) else neg(0x31, 0x31)
            }
            else -> neg(p.u(0), 0x11)
        } }

        private fun engine(p: ByteArray): ByteArray { return when (p.u(0)) {
            0x10 -> { engineExtended = p.u(1) == 0x03; if (!engineExtended) { engineUnlockedLevel = null }; byteArrayOf(0x50, p[1]) }
            0x22 -> if (p.size == 3 && p.u(1) == 0xF1 && p.u(2) == 0x94) {
                byteArrayOf(0x62, 0xF1.toByte(), 0x94.toByte()) + calId.toByteArray(Charsets.US_ASCII).toList()
            } else neg(0x22, 0x31)
            0x27 -> {
                if (!gatewayUnlocked) return neg(0x27, 0x33) // the gateway must be open first
                val sub = p.u(1)
                if (sub % 2 == 1) { byteArrayOf(0x67, sub.toByte(), *engineSeed) } else {
                    val level = sub - 1
                    val key = EngineProfile.WRX_FA24_2022_PLUS.keysByLevel[level] ?: return neg(0x27, 0x12)
                    val sent = p.copyOfRange(2, p.size)
                    if (aes128(key, engineSeed).contentEquals(sent)) { engineUnlockedLevel = level; byteArrayOf(0x67, sub.toByte()) } else neg(0x27, 0x35)
                }
            }
            0x23 -> {
                if (engineUnlockedLevel != 5) return neg(0x23, 0x33)
                val addr = (p.u(2) shl 24) or (p.u(3) shl 16) or (p.u(4) shl 8) or p.u(5)
                val len = p.u(6)
                val fileOffset = addr - Rh850Flasher.FLASH_BASE
                if (fileOffset !in rom.indices || fileOffset + len > rom.size) return neg(0x23, 0x31)
                byteArrayOf(0x63) + rom.copyOfRange(fileOffset, fileOffset + len).toList()
            }
            0x31 -> {
                val routineId = (p.u(2) shl 8) or p.u(3)
                when (routineId) {
                    0xFF00 -> {
                        if (engineUnlockedLevel != 1) return neg(0x31, 0x33)
                        rom.fill(0xFF.toByte())
                        erased = true
                        byteArrayOf(0x71, p[1], p[2], p[3])
                    }
                    0xFF01 -> {
                        if (RomLayouts.FA24DIT_RH850.checksum.isValid(rom)) byteArrayOf(0x71, p[1], p[2], p[3]) else neg(0x31, 0x22)
                    }
                    else -> neg(0x31, 0x31)
                }
            }
            0x34 -> {
                if (!erased || engineUnlockedLevel != 1) return neg(0x34, 0x22)
                val addr = (p.u(3) shl 24) or (p.u(4) shl 16) or (p.u(5) shl 8) or p.u(6)
                val len = (p.u(7) shl 24) or (p.u(8) shl 16) or (p.u(9) shl 8) or p.u(10)
                pendingDownload = addr to len
                expectedCounter = 1
                byteArrayOf(0x74, 0x20, 0x10, 0x00) // lengthFormatId 0x20 = 2-byte maxBlock; maxBlock = 0x1000
            }
            0x36 -> {
                val (addr, _) = pendingDownload ?: return neg(0x36, 0x24)
                if (p.u(1) != expectedCounter) return neg(0x36, 0x24)
                val encrypted = p.copyOfRange(2, p.size)
                val plain = Ssm4TestInverse.invert(encrypted)
                val fileOffset = addr - Rh850Flasher.FLASH_BASE + transferredSoFar()
                plain.copyInto(rom, fileOffset)
                bytesWritten += plain.size
                transferCount++
                expectedCounter = (expectedCounter + 1) and 0xFF
                byteArrayOf(0x76, p[1])
            }
            0x37 -> { pendingDownload = null; byteArrayOf(0x77) }
            0x11 -> { resetCalled = true; engineUnlockedLevel = null; byteArrayOf(0x51, 0x01) }
            else -> neg(p.u(0), 0x11)
        } }

        private var bytesWritten = 0
        private fun transferredSoFar() = bytesWritten
    }

    private fun realisticRom(seed: Int, calId: String = "LHBKC40M"): ByteArray {
        val rom = Random(seed).nextBytes(RomLayouts.FA24DIT_RH850.size)
        rom[0] = 0x55; rom[1] = 0x55; rom[2] = 0xFF.toByte(); rom[3] = 0xFF.toByte()
        (calId + "y0G").toByteArray(Charsets.US_ASCII).copyInto(rom, 0x18F66)
        rom[0x18F65] = 0
        RomLayouts.FA24DIT_RH850.checksum.fix(rom)
        return rom
    }

    // ---- central gateway ----

    @Test
    fun gatewayDisarmTriesEachCandidateUntilOneWorks() = runBlocking {
        val ecu = FakeRh850(realisticRom(1), gatewayKeyIndex = 2) // only the 3rd candidate is right
        val notes = mutableListOf<String>()
        Rh850Gateway.disarm(ecu, onNote = { notes += it })
        assertTrue(notes.any { it.contains("#3") })
    }

    @Test
    fun gatewayDisarmFailsClearlyIfNoCandidateMatches() = runBlocking {
        // gatewayKeyIndex out of range: no candidate the app sends will match.
        val none = FakeRh850(realisticRom(2), gatewayKeyIndex = 99)
        try {
            Rh850Gateway.disarm(none)
            fail("should refuse")
        } catch (e: SecurityAccessException) {
            assertTrue(e.message!!.contains("3"))
        }
    }

    // ---- identity ----

    @Test
    fun readsTheLiveCalibrationId() = runBlocking {
        assertEquals("LHBKC40M", Rh850Flasher.readCalId(FakeRh850(realisticRom(3))))
    }

    @Test
    fun theEngineProfileMatchesAnyLhbCalibration() {
        assertEquals(EngineProfile.WRX_FA24_2022_PLUS, EngineProfile.forCalId("LHBKC40M"))
        assertEquals(EngineProfile.WRX_FA24_2022_PLUS, EngineProfile.forCalId("LHBP100e"))
        assertEquals(EngineProfile.WRX_FA20_2015_2021, EngineProfile.forCalId("LF75300S")) // not confused with the older platform
        assertNull(EngineProfile.forCalId("unknown"))
    }

    // ---- read / backup ----

    @Test
    fun readsTheWholeRomThroughTheGatewayAndSecurityAccess() = runBlocking {
        val rom = realisticRom(4)
        val ecu = FakeRh850(rom)
        val session = EcuSession(ecu)
        session.connect()
        val progress = mutableListOf<Double>()
        val readBack = Rh850Flasher.read(session) { progress += it }
        assertArrayEquals(rom, readBack)
        assertEquals(1.0, progress.last(), 0.0)
    }

    @Test
    fun backupReadsTwiceAndCompares() = runBlocking {
        val rom = realisticRom(5)
        val session = EcuSession(FakeRh850(rom))
        session.connect()
        val backup = Rh850Flasher.backup(session)
        assertArrayEquals(rom, backup.rom)
        assertNull(backup.stoppedAt)
    }

    @Test
    fun backupFailsCleanlyWithoutTheRightGatewayKey() = runBlocking {
        val session = EcuSession(FakeRh850(realisticRom(6), gatewayKeyIndex = 99))
        session.connect()
        try {
            Rh850Flasher.read(session)
            fail("should refuse")
        } catch (e: RomReadException) {
            assertTrue(e.message!!.contains("unlock"))
        }
    }

    // ---- write ----

    @Test
    fun writesTheWholeRomAndReadsItBackIdentical() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        val stock = realisticRom(7)
        val tuned = realisticRom(7).also { it[0x100000] = (it[0x100000] + 1).toByte() }
        RomLayouts.FA24DIT_RH850.checksum.fix(tuned)
        val ecu = FakeRh850(stock)
        val session = EcuSession(ecu)
        session.connect()

        val notes = mutableListOf<String>()
        val progress = mutableListOf<Double>()
        val result = Rh850Flasher.write(session, tuned, onNote = { notes += it }) { progress += it }

        assertEquals(tuned.size, result.bytesWritten)
        assertArrayEquals(tuned, ecu.rom)
        assertEquals(1.0, progress.last(), 0.0)
        assertTrue(ecu.erased)
        assertTrue(ecu.resetCalled)
        assertTrue("block sequence counter wrapped correctly", ecu.transferCount > 255) // 0x3F0000 / 0x1000-ish > 255 blocks
        assertTrue(notes.any { it.contains("checksum-verify routine passed") })

        val readBack = Rh850Flasher.read(session)
        assertArrayEquals(tuned, readBack)
    }

    @Test
    fun writeRefusesWhenWriteEnabledIsOff() = runBlocking {
        EngineFlasher.WRITE_ENABLED = false
        val session = EcuSession(FakeRh850(realisticRom(8)))
        session.connect()
        try {
            Rh850Flasher.write(session, realisticRom(8))
            fail("should refuse")
        } catch (e: com.raytunes.protocol.FlashException) {
            assertTrue(e.message!!.contains("turned off"))
        }
    }

    @Test
    fun writeRefusesTheWrongSize() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        val session = EcuSession(FakeRh850(realisticRom(9)))
        session.connect()
        try {
            Rh850Flasher.write(session, ByteArray(100))
            fail("should refuse")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("3F0000") || e.message!!.contains("4128768"))
        }
    }

    @Test
    fun writeRefusesBadChecksum() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        val bad = realisticRom(11).also { it[0x100000] = (it[0x100000] + 1).toByte() }
        val ecu = FakeRh850(realisticRom(11))
        val session = EcuSession(ecu)
        session.connect()
        try {
            Rh850Flasher.write(session, bad)
            fail("should refuse")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("checksums"))
        }
        assertFalse(ecu.erased)
    }

    // ---- WritePreflight's generalized ecuMatches ----

    @Test
    fun ecuMatchesWorksWithAPluggableReader() = runBlocking {
        val saved = ByteArray(10) { it.toByte() }
        assertTrue(WritePreflight.ecuMatches(saved) { len, _ -> saved.copyOf(len) })
        assertFalse(WritePreflight.ecuMatches(saved) { len, _ -> ByteArray(len) })
        assertFalse(WritePreflight.ecuMatches(saved) { _, _ -> error("read failed") })
    }

    @Test
    fun ecuMatchesRh850ThroughAFullRead() = runBlocking {
        val rom = realisticRom(10)
        val session = EcuSession(FakeRh850(rom))
        session.connect()
        assertTrue(WritePreflight.ecuMatches(rom) { len, prog -> Rh850Flasher.read(session, maxLength = len, onProgress = prog) })
        val different = rom.copyOf().also { it[5] = (it[5] + 1).toByte() }
        assertFalse(WritePreflight.ecuMatches(different) { len, prog -> Rh850Flasher.read(session, maxLength = len, onProgress = prog) })
    }
}
