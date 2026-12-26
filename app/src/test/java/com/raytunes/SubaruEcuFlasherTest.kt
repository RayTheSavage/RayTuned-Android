package com.raytunes

import com.raytunes.protocol.FlashException
import com.raytunes.rom.EngineProfile
import com.raytunes.rom.FeistelCipher
import com.raytunes.rom.FlashRegion
import com.raytunes.rom.RomFiles
import com.raytunes.rom.SUBARU_SH72543_ID_BYTES
import com.raytunes.rom.SUBARU_SH72543_ID_PLAINTEXT
import com.raytunes.rom.Ssm4Cipher
import com.raytunes.session.EcuSession
import com.raytunes.session.EngineFlasher
import com.raytunes.session.SubaruEcuFlasher
import com.raytunes.transport.EcuLink
import com.raytunes.transport.toHex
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
 * The REAL Subaru write protocol (read_write.txt / write_areas.txt): 4-byte absolute addressing,
 * SubaruTransferRequest (0xB6) instead of standard TransferData, per-block RequestDownload/Exit,
 * with blocks encrypted via the real SSM4 cipher (see Ssm4CipherTest.kt for that cipher's own
 * verification) before they go out.
 */
class SubaruEcuFlasherTest {

    @After
    fun resetGate() {
        EngineFlasher.WRITE_ENABLED = false
        SubaruEcuFlasher.delayScale = 1L
    }

    /**
     * [bootLooped] models an ECU left stuck in its onboard kernel by an interrupted write: the
     * kernel is already the privileged context, so it accepts RequestDownload/erase/transfer with
     * NO session or SecurityAccess. Used to test fd801dc's boot-loop recovery.
     */
    private class FakeSubaruEcu(
        romFileView: ByteArray,
        private val bootLooped: Boolean = false,
        private val inCarOnly: Boolean = false,
        private val ignoreBroadcastExtended: Boolean = false,
        private val failChecksumNrc22: Boolean = false,
        private val refuseSsmRead: Boolean = false,
    ) : EcuLink {
        override val displayName = "fake subaru ecu"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null

        var romFileView: ByteArray = romFileView
        val eeprom = ByteArray(FlashRegion.EEPROM.size)
        /** Raw (still-encrypted) bytes as actually sent over the wire for ROM_CODE_2MB. */
        val romCodeOnWire = ByteArray(FlashRegion.ROM_CODE_2MB.size)
        /** How many 0x10 session-control / 0x27 SecurityAccess requests the ECU saw (recovery must skip both). */
        var sessionControlCount = 0; private set
        var securityAccessCount = 0; private set
        var checksumVerifyCalls = 0; private set
        var udsReadMemoryCalls = 0; private set
        var lastSessionRequested: Int? = null; private set
        val broadcasts = mutableListOf<Pair<Int, String>>()
        private var unlockedLevel: Int? = if (bootLooped) 1 else null
        private var inExtendedSession = false // standard 0x10 0x03
        private var inWriteSession = false // ROM/CODE bench path: vendor 0x10 0x43
        private var inKernelSession = bootLooped // ROM/CODE path: 0x10 0x42 (bench) or 0x10 0x02 (in-car)
        var erased = false; private set
        private var transferExited = false
        private var seed = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        var transferRequests = 0; private set
        /** The full 32-bit address from the most recent RequestDownload (EEPROM path) — authoritative,
         *  unlike SubaruTransferRequest's 3-byte field, which wraps and alone can't disambiguate which
         *  side of the 32-bit boundary a block is on (see FlashRegion's doc comment on wraparound). */
        private var pendingAddress: Int? = null
        /** The window opened by the ROM/CODE path's single RequestDownload (3-byte, file-relative). */
        private var pendingWindow: Pair<Int, Int>? = null

        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)

        override suspend fun sendUnacknowledged(txId: Int, rxId: Int, payload: ByteArray) {
            broadcasts += txId to payload.toHex("")
            if (!ignoreBroadcastExtended && txId == 0x7DF && payload.size == 2 && payload.u(0) == 0x10 && payload.u(1) == 0x03) {
                inExtendedSession = true
            }
        }

        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            return when (payload.u(0)) {
                0x01 -> if (payload.size == 2 && payload.u(1) == 0x00) byteArrayOf(0x41, 0x00, 0x80.toByte(), 0, 0, 0) else byteArrayOf(0x7F, 0x01, 0x12)
                0x09 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1VA1A60G9SIM001".toByteArray(Charsets.US_ASCII)
                0xBF -> byteArrayOf(0xFF.toByte(), 0xA2.toByte(), 0x10, 0x11, 0x53, 0x49, 0x4D, 0x30, 0x31) + ByteArray(8) { 0xFF.toByte() }
                0xA0 -> ssmRead(payload)
                0x23 -> readMemoryByAddress(payload)
                0x27 -> securityAccess(payload)
                0x10 -> sessionControl(payload)
                0x31 -> routineControl(payload)
                0x34 -> requestDownload(payload)
                0xB6 -> subaruTransferRequest(payload)
                0x37 -> { transferExited = true; byteArrayOf(0x77) }
                0x3E -> byteArrayOf(0x7E, 0x00)
                0x11 -> { inExtendedSession = false; unlockedLevel = null; byteArrayOf(0x51, 0x01) }
                else -> byteArrayOf(0x7F, payload.u(0).toByte(), 0x11)
            }
        }

        private fun ssmRead(req: ByteArray): ByteArray {
            if (refuseSsmRead) return byteArrayOf(0x7F, 0xA0.toByte(), 0x11)
            if (req.size != 6) return byteArrayOf(0x7F, 0xA0.toByte(), 0x13)
            val addr = (req.u(2) shl 16) or (req.u(3) shl 8) or req.u(4)
            val len = req.u(5) + 1
            if (addr + len > romFileView.size) return byteArrayOf(0x7F, 0xA0.toByte(), 0x31)
            return byteArrayOf(0xE0.toByte()) + romFileView.copyOfRange(addr, addr + len)
        }

        private fun readMemoryByAddress(req: ByteArray): ByteArray {
            udsReadMemoryCalls++
            if (!inExtendedSession || unlockedLevel != 1) return byteArrayOf(0x7F, 0x23, 0x33)
            if (req.size != 8 || req.u(1) != 0x24) return byteArrayOf(0x7F, 0x23, 0x13)
            val addr = (req.u(2) shl 24) or (req.u(3) shl 16) or (req.u(4) shl 8) or req.u(5)
            val len = (req.u(6) shl 8) or req.u(7)
            if (addr < 0 || addr + len > romFileView.size) return byteArrayOf(0x7F, 0x23, 0x31)
            return byteArrayOf(0x63) + romFileView.copyOfRange(addr, addr + len)
        }

        private fun securityAccess(req: ByteArray): ByteArray {
            securityAccessCount++
            if (req.size < 2) return byteArrayOf(0x7F, 0x27, 0x13)
            if (inCarOnly && !inExtendedSession) {
                throw com.raytunes.protocol.IsoTpException("No response from ECU (timeout)")
            }
            val sub = req.u(1)
            if (sub % 2 == 1) return byteArrayOf(0x67, sub.toByte()) + seed
            val level = sub - 1
            val key = EngineProfile.WRX_FA20_2015_2021.keysByLevel[level] ?: return byteArrayOf(0x7F, 0x27, 0x31)
            val expected = FeistelCipher(key, level).computeKey(seed)
            val got = req.copyOfRange(2, req.size)
            return if (expected.contentEquals(got)) {
                unlockedLevel = level
                byteArrayOf(0x67, sub.toByte())
            } else {
                byteArrayOf(0x7F, 0x27, 0x35)
            }
        }

        private fun sessionControl(req: ByteArray): ByteArray {
            sessionControlCount++
            if (req.size < 2) return byteArrayOf(0x7F, 0x10, 0x13)
            val sub = req.u(1)
            lastSessionRequested = sub
            when (sub) {
                0x03 -> inExtendedSession = true
                0x43 -> {
                    if (inCarOnly) return byteArrayOf(0x7F, 0x10, 0x22)
                    inWriteSession = true
                }
                0x42 -> {
                    if (inCarOnly) return byteArrayOf(0x7F, 0x10, 0x22)
                    inKernelSession = true
                }
                0x02 -> {
                    if (!inExtendedSession || unlockedLevel == null) return byteArrayOf(0x7F, 0x10, 0x22)
                    inKernelSession = true
                }
                0x01 -> {
                    inExtendedSession = false; inWriteSession = false; inKernelSession = false
                    unlockedLevel = null; erased = false; transferExited = false; pendingAddress = null; pendingWindow = null
                }
            }
            return byteArrayOf(0x50, sub.toByte())
        }

        private fun routineControl(req: ByteArray): ByteArray {
            if (req.size < 4) return byteArrayOf(0x7F, 0x31, 0x13)
            if (unlockedLevel == null) return byteArrayOf(0x7F, 0x31, 0x33) // securityAccessDenied
            val sub = req.u(1)
            val routineId = (req.u(2) shl 8) or req.u(3)
            if (sub == 0x01 && routineId == 0xFF00) erased = true // EEPROM path
            if (sub == 0x01 && routineId == 0x0201) erased = true // ROM/CODE path
            if (sub == 0x01 && routineId == 0x0202) { // ROM/CODE checksum verify
                checksumVerifyCalls++
                if (failChecksumNrc22 || !transferExited) return byteArrayOf(0x7F, 0x31, 0x22)
                return byteArrayOf(0x71, sub.toByte(), req.u(2).toByte(), req.u(3).toByte(), 0x00)
            }
            return byteArrayOf(0x71, sub.toByte(), req.u(2).toByte(), req.u(3).toByte())
        }

        /** Handles both the EEPROM path's per-block 4-byte RequestDownload and the ROM/CODE path's single 3-byte one. */
        private fun requestDownload(req: ByteArray): ByteArray {
            if (unlockedLevel == null) return byteArrayOf(0x7F, 0x34, 0x22)
            if (req.size < 3) return byteArrayOf(0x7F, 0x34, 0x13)
            val addrLenFormat = req.u(2)
            val addrBytes = addrLenFormat and 0xF
            val lenBytes = (addrLenFormat shr 4) and 0xF
            if (req.size != 3 + addrBytes + lenBytes) return byteArrayOf(0x7F, 0x34, 0x13)
            var addr = 0
            for (i in 0 until addrBytes) addr = (addr shl 8) or req.u(3 + i)
            var len = 0
            for (i in 0 until lenBytes) len = (len shl 8) or req.u(3 + addrBytes + i)
            return if (addrBytes == 4) { // EEPROM: per-block, must already be erased
                if (!erased) return byteArrayOf(0x7F, 0x34, 0x22)
                pendingAddress = addr
                byteArrayOf(0x74, 0x20, 0x20, 0x00) // maxNumberOfBlockLength = 0x2000
            } else { // ROM/CODE: one window, before erase, needs the vendor kernel session
                if (!inKernelSession) return byteArrayOf(0x7F, 0x34, 0x22)
                // A real chip refuses a window bigger than its own flash (NRC 0x31, requestOutOfRange)
                // — that's how fd801dc's size probes tell a 2 MB chip from a 2.5 MB one.
                if (addr + len > romFileView.size) return byteArrayOf(0x7F, 0x34, 0x31)
                pendingWindow = addr to len
                byteArrayOf(0x74, 0x20, 0x01, 0x00) // maxNumberOfBlockLength = 0x100
            }
        }

        private fun subaruTransferRequest(req: ByteArray): ByteArray {
            if (req.size < 4) return byteArrayOf(0x7F, 0xB6.toByte(), 0x13)
            val address = pendingAddress
            val window = pendingWindow
            val data = req.copyOfRange(4, req.size)
            val sent24 = (req.u(1) shl 16) or (req.u(2) shl 8) or req.u(3)
            transferRequests++
            if (window != null && erased && sent24 in window.first until (window.first + window.second)) {
                // ROM/CODE path: file-relative addressing, starting at RomFiles.CODE_START (0x6000).
                val romCodeOffset = sent24 - RomFiles.CODE_START
                if (romCodeOffset in 0 until FlashRegion.ROM_CODE_2MB.size) data.copyInto(romCodeOnWire, romCodeOffset)
                return byteArrayOf(0xF6.toByte())
            }
            if (address != null) {
                // EEPROM path: CPU-mapped absolute addressing, authoritative from the per-block RequestDownload.
                if (sent24 != address and 0xFFFFFF) return byteArrayOf(0x7F, 0xB6.toByte(), 0x13)
                val eepromOffset = ((address.toLong() and 0xFFFFFFFFL) - (FlashRegion.EEPROM.absoluteStart and 0xFFFFFFFFL)) and 0xFFFFFFFFL
                if (eepromOffset in 0 until FlashRegion.EEPROM.size.toLong()) data.copyInto(eeprom, eepromOffset.toInt())
                return byteArrayOf(0xF6.toByte())
            }
            return byteArrayOf(0x7F, 0xB6.toByte(), 0x24)
        }
    }

    private fun romFileWithCalIdAndIdentity(): ByteArray {
        val rom = Random(5).nextBytes(0x200000)
        "LF75300H".toByteArray(Charsets.US_ASCII).copyInto(rom, 0x2F7DD)
        SUBARU_SH72543_ID_BYTES.copyInto(rom, 0x6000)
        return rom
    }

    /** A 2.5 MB (0x280000) ROM view — a chip that will accept the full 2.5 MB flash window. */
    private fun rom25FileWithIdentity(): ByteArray {
        val rom = Random(6).nextBytes(0x280000)
        SUBARU_SH72543_ID_BYTES.copyInto(rom, 0x6000)
        return rom
    }

    @Test
    fun confirmsRealEcuIdentityFromRomOffset6000() = runBlocking {
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity())
        val session = EcuSession(fakeEcu)
        session.connect()
        assertTrue(SubaruEcuFlasher.confirmEcuIdentity(session.ecu))

        val wrongIdRom = romFileWithCalIdAndIdentity().also { it[0x6000] = 0x00 }
        val fakeEcu2 = FakeSubaruEcu(wrongIdRom)
        val session2 = EcuSession(fakeEcu2)
        session2.connect()
        assertEquals(false, SubaruEcuFlasher.confirmEcuIdentity(session2.ecu))
    }

    @Test
    fun writesEepromPlaintextEndToEnd() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity())
        val session = EcuSession(fakeEcu)
        session.connect()

        val payload = Random(9).nextBytes(FlashRegion.EEPROM.size)
        val progress = mutableListOf<Double>()
        val result = SubaruEcuFlasher.write(session, FlashRegion.EEPROM, payload, cipher = null) { progress += it }

        assertEquals(FlashRegion.EEPROM.size, result.bytesWritten)
        assertArrayEquals(payload, fakeEcu.eeprom)
        assertTrue("should take more than one block", fakeEcu.transferRequests > 1)
        assertEquals(1.0, progress.last(), 0.0)
    }

    @Test
    fun refusesAnEncryptedRegionWithoutACipher() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity())
        val session = EcuSession(fakeEcu)
        session.connect()

        try {
            SubaruEcuFlasher.write(session, FlashRegion.ROM_CODE_2MB, ByteArray(FlashRegion.ROM_CODE_2MB.size), cipher = null)
            fail("Should refuse an encrypted region with no cipher")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("encrypted"))
        }
    }

    @Test
    fun writesAnEncryptedRomCodeRegionAndItDecryptsBackToTheOriginal() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity())
        val session = EcuSession(fakeEcu)
        session.connect()

        val plainRomCode = Random(11).nextBytes(FlashRegion.ROM_CODE_2MB.size)
        val cipher = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY)
        val result = SubaruEcuFlasher.write(session, FlashRegion.ROM_CODE_2MB, plainRomCode, cipher)

        assertEquals(FlashRegion.ROM_CODE_2MB.size, result.bytesWritten)
        // What actually went out over the wire must NOT be the plaintext (it's encrypted)...
        assertTrue(!fakeEcu.romCodeOnWire.contentEquals(plainRomCode))
        // ...but decrypting what was sent must recover exactly what was asked to be written.
        val decrypted = Ssm4TestInverse.invert(fakeEcu.romCodeOnWire)
        assertArrayEquals(plainRomCode, decrypted)
    }

    @Test
    fun recoversABootLoopedEcuBySkippingTheSessionAndKeyHandshake() = runBlocking {
        // fd801dc: an ECU stuck in its onboard kernel from an interrupted write accepts a bare
        // RequestDownload with no session. RayTuned must then re-flash WITHOUT the 0x10 43 / 0x27 /
        // 0x10 42 handshake the live kernel no longer takes — straight to re-open window, erase, write.
        EngineFlasher.WRITE_ENABLED = true
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity(), bootLooped = true)
        val session = EcuSession(fakeEcu)
        session.connect()
        val sessionsAfterConnect = fakeEcu.sessionControlCount
        val securityAfterConnect = fakeEcu.securityAccessCount

        val plainRomCode = Random(13).nextBytes(FlashRegion.ROM_CODE_2MB.size)
        val cipher = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY)
        val result = SubaruEcuFlasher.write(session, FlashRegion.ROM_CODE_2MB, plainRomCode, cipher)

        // The write still lands correctly...
        assertEquals(FlashRegion.ROM_CODE_2MB.size, result.bytesWritten)
        assertArrayEquals(plainRomCode, Ssm4TestInverse.invert(fakeEcu.romCodeOnWire))
        // ...and the recovery path sent NO session-control or SecurityAccess during the write itself.
        assertEquals("no session-control during recovery write", sessionsAfterConnect, fakeEcu.sessionControlCount)
        assertEquals("no SecurityAccess during recovery write", securityAfterConnect, fakeEcu.securityAccessCount)
    }

    @Test
    fun refusesToWriteA2MbImageToA25MbEcu() = runBlocking {
        // fd801dc wrong-model guard: a 2.5 MB chip accepts the full 2.5 MB window, so a 2 MB image
        // would under-flash it. Catch it before the erase so the ROM is never touched.
        EngineFlasher.WRITE_ENABLED = true
        val fakeEcu = FakeSubaruEcu(rom25FileWithIdentity())   // a 2.5 MB ECU
        val session = EcuSession(fakeEcu)
        session.connect()

        val cipher = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY)
        try {
            // profile passed directly (the fake 2.5 MB ROM carries no CalID to auto-detect from) so
            // the session/unlock handshake succeeds and the SIZE guard is what stops the write.
            SubaruEcuFlasher.write(
                session, FlashRegion.ROM_CODE_2MB, Random(14).nextBytes(FlashRegion.ROM_CODE_2MB.size), cipher,
                profile = EngineProfile.WRX_FA20_2015_2021,
            )
            fail("Should refuse a 2 MB image on a 2.5 MB ECU")
        } catch (e: FlashException) {
            assertTrue(e.message, e.message!!.contains("2.5 MB ECU") || e.message!!.contains("wrong ROM"))
        }
        assertEquals("nothing should have been written", 0, fakeEcu.transferRequests)
    }

    @Test
    fun theEepromPathRefusesRequestDownloadBeforeErasing() = runBlocking {
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity())
        val session = EcuSession(fakeEcu)
        session.connect()

        // EEPROM's own (separate, still-unconfirmed) sequence: extended session, then unlock, then
        // a 4-byte RequestDownload — but skip erase.
        session.ecu.request(byteArrayOf(0x10, 0x03))
        session.unlockEngineSecurity(level = 1)
        val resp = session.ecu.request(byteArrayOf(0x34, 0x00, 0x44, 0xFF.toByte(), 0xF8.toByte(), 0xA0.toByte(), 0x00, 0x00, 0x00, 0x20, 0x00))
        assertEquals(0x7F, resp.u(0))
    }

    @Test
    fun theRomCodePathRefusesRequestDownloadWithoutTheKernelSession() = runBlocking {
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity())
        val session = EcuSession(fakeEcu)
        session.connect()

        // Real ROM/CODE sequence: vendor write session, then unlock, then RequestDownload — but
        // skip the vendor kernel session (0x10 0x42) that must come between them.
        session.ecu.request(byteArrayOf(0x10, 0x43))
        session.unlockEngineSecurity(level = 1)
        val resp = session.ecu.request(byteArrayOf(0x34, 0x04, 0x33, 0x00, 0x60, 0x00, 0x1F, 0xA0.toByte(), 0x00))
        assertEquals(0x7F, resp.u(0))
    }

    @Test
    fun inCarFallbackQuietsModulesEnters1002AndWakesModulesAfterWrite() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        SubaruEcuFlasher.delayScale = 0L
        // In-car ECU refuses bench 10 43 AND ignores broadcast 7DF 10 03 so direct 7E0 10 03 is also exercised.
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity(), inCarOnly = true, ignoreBroadcastExtended = true)
        val session = EcuSession(fakeEcu)
        session.connect()

        val notes = mutableListOf<String>()
        val plainRomCode = Random(21).nextBytes(FlashRegion.ROM_CODE_2MB.size)
        val cipher = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY)
        val result = SubaruEcuFlasher.write(session, FlashRegion.ROM_CODE_2MB, plainRomCode, cipher, onNote = { notes += it })

        assertEquals(FlashRegion.ROM_CODE_2MB.size, result.bytesWritten)
        assertArrayEquals(plainRomCode, Ssm4TestInverse.invert(fakeEcu.romCodeOnWire))
        assertEquals(1, fakeEcu.checksumVerifyCalls)

        val expectedQuiet = listOf(
            0x7A2 to "10C0", 0x7DF to "1003", 0x7E1 to "04",
            0x7B0 to "1003", 0x7B0 to "8502", 0x7DF to "8502",
            0x7B0 to "8502", 0x7DF to "8502", 0x7DF to "280301",
        )
        val expectedAwake = listOf(0x7DF to "280001", 0x7DF to "8501", 0x7DF to "1001")
        assertEquals(expectedQuiet, fakeEcu.broadcasts.take(9))
        assertEquals(expectedAwake, fakeEcu.broadcasts.takeLast(3))
        assertTrue(notes.any { it.contains("in-car", ignoreCase = true) })
        assertTrue(notes.any { it.contains("Waking", ignoreCase = true) })
    }

    @Test
    fun checksumNrc22FailsImmediatelyWithoutRetrying20TimesAndStillWakesModules() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        SubaruEcuFlasher.delayScale = 0L
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity(), inCarOnly = true, failChecksumNrc22 = true)
        val session = EcuSession(fakeEcu)
        session.connect()

        val plainRomCode = Random(22).nextBytes(FlashRegion.ROM_CODE_2MB.size)
        val cipher = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY)
        try {
            SubaruEcuFlasher.write(session, FlashRegion.ROM_CODE_2MB, plainRomCode, cipher)
            fail("Expected FlashException on NRC 0x22")
        } catch (e: FlashException) {
            assertEquals(0x22, e.nrc)
            assertTrue(e.message!!.contains("does not add up"))
        }
        assertEquals("must stop immediately on NRC 0x22 without 20 retries", 1, fakeEcu.checksumVerifyCalls)
        val expectedAwake = listOf(0x7DF to "280001", 0x7DF to "8501", 0x7DF to "1001")
        assertEquals("must wake vehicle modules in finally even after failure", expectedAwake, fakeEcu.broadcasts.takeLast(3))
    }

    @Test
    fun confirmEcuIdentityFallsBackToUdsReadMemoryWhenSsmIsRefused() = runBlocking {
        val rom = romFileWithCalIdAndIdentity()
        SUBARU_SH72543_ID_PLAINTEXT.copyInto(rom, 0x6000)
        val fakeEcu = FakeSubaruEcu(rom, refuseSsmRead = true)
        val session = EcuSession(fakeEcu)
        session.connect()

        assertTrue(SubaruEcuFlasher.confirmEcuIdentity(session, profile = EngineProfile.WRX_FA20_2015_2021))
        assertEquals(1, fakeEcu.udsReadMemoryCalls)
        assertEquals("must return ECU to default session after UDS identity check", 0x01, fakeEcu.lastSessionRequested)

        val badRom = rom.copyOf().also { it[0x6000] = 0x00 }
        val fakeBad = FakeSubaruEcu(badRom, refuseSsmRead = true)
        val sessionBad = EcuSession(fakeBad)
        sessionBad.connect()
        assertFalse(SubaruEcuFlasher.confirmEcuIdentity(sessionBad, profile = EngineProfile.WRX_FA20_2015_2021))
        assertEquals(0x01, fakeBad.lastSessionRequested)
    }

    @Test
    fun recoveryOnlySucceedsWhenKernelIsAliveWithoutSessionOrKey() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        SubaruEcuFlasher.delayScale = 0L
        // Do NOT call session.connect() — simulates a boot-looped ECU that won't answer OBD-II 01 00.
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity(), bootLooped = true)
        val session = EcuSession(fakeEcu)

        val notes = mutableListOf<String>()
        val plainRomCode = Random(25).nextBytes(FlashRegion.ROM_CODE_2MB.size)
        val cipher = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY)
        val result = SubaruEcuFlasher.write(
            session, FlashRegion.ROM_CODE_2MB, plainRomCode, cipher,
            recoveryOnly = true,
            onNote = { notes += it },
        )

        assertEquals(FlashRegion.ROM_CODE_2MB.size, result.bytesWritten)
        assertArrayEquals(plainRomCode, Ssm4TestInverse.invert(fakeEcu.romCodeOnWire))
        assertEquals("must skip all 0x10 session control calls", 0, fakeEcu.sessionControlCount)
        assertEquals("must skip SecurityAccess", 0, fakeEcu.securityAccessCount)
        assertTrue("must not send in-car quiet/wake broadcasts", fakeEcu.broadcasts.isEmpty())
        assertTrue("must erase and rewrite flash", fakeEcu.erased)
        assertEquals(1, fakeEcu.checksumVerifyCalls)
        assertTrue(notes.any { it.contains("74 20") })
    }

    @Test
    fun recoveryOnlyFailsSafelyWithoutErasingWhenKernelIsNotAlive() = runBlocking {
        EngineFlasher.WRITE_ENABLED = true
        SubaruEcuFlasher.delayScale = 0L
        val fakeEcu = FakeSubaruEcu(romFileWithCalIdAndIdentity(), bootLooped = false)
        val session = EcuSession(fakeEcu)

        val plainRomCode = Random(26).nextBytes(FlashRegion.ROM_CODE_2MB.size)
        val cipher = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY)
        try {
            SubaruEcuFlasher.write(session, FlashRegion.ROM_CODE_2MB, plainRomCode, cipher, recoveryOnly = true)
            fail("Expected FlashException when ECU is not in boot-loop recovery mode")
        } catch (e: FlashException) {
            assertTrue(e.message!!.contains("boot-loop recovery"))
        }
        assertFalse("must NOT erase when kernel is not alive", fakeEcu.erased)
        assertEquals("must NOT send any session control", 0, fakeEcu.sessionControlCount)
        assertEquals("must NOT send SecurityAccess", 0, fakeEcu.securityAccessCount)
        assertEquals("must NOT send any transfer blocks", 0, fakeEcu.transferRequests)
        assertTrue("must NOT send any broadcasts", fakeEcu.broadcasts.isEmpty())
    }
}
