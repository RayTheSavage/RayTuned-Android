package com.raytunes

import com.raytunes.protocol.IsoTpException
import com.raytunes.protocol.SecurityAccessException
import com.raytunes.rom.FeistelCipher
import com.raytunes.session.EcuSession
import com.raytunes.session.HitachiBootloaderReader
import com.raytunes.session.RomReadException
import com.raytunes.session.RomReader
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/**
 * 2015-2021 WRX (FA20DIT, Hitachi SH72543R/SH72544R) ECUs that refuse the plain live SSM read
 * (0xBF/0xA0): the UDS bootloader fallback (session control, SecurityAccess level 1, ReadMemoryByAddress),
 * from FastECU's own Hitachi CAN bootloader source. NEVER RUN ON REAL HARDWARE from this test — it only
 * proves the app's side of the protocol against a simulated ECU.
 */
class HitachiBootloaderReaderTest {

    /**
     * An ECU that refuses SSM entirely (0xBF, 0xA0, 0xA8 all "NO DATA", matching what was actually
     * observed on a real 2019-2021 WRX), answers plain OBD2 (PIDs, VIN, CalID) and the UDS bootloader
     * sequence instead.
     */
    private class FakeHitachi(
        val rom: ByteArray,
        val calId: String = "LF9G100T",
        val maxReadBlock: Int = Int.MAX_VALUE,
        val vin: String = "JF1VA1C63L9825173",
        /** UDS ECU ID (22 F182) as 10 hex digits, or null to refuse it. */
        val ecuId: String? = null,
    ) : EcuLink {
        override val displayName = "fake hitachi"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null
        var readRequests = 0

        private var extended = false
        private var unlockedLevel: Int? = null
        private val seed = byteArrayOf(0x11, 0x22, 0x33, 0x44)

        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)

        private fun neg(sid: Int, nrc: Int) = byteArrayOf(0x7F, sid.toByte(), nrc.toByte())

        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            if (txId != 0x7E0 || rxId != 0x7E8) throw IsoTpException("No response from ECU (timeout)")
            return when (payload.u(0)) {
                0x01 -> if (payload.size == 2 && payload.u(1) == 0x00) byteArrayOf(0x41, 0x00, 0x18, 0, 0, 0) else neg(0x01, 0x12)
                0x09 -> when (payload.u(1)) {
                    0x02 -> byteArrayOf(0x49, 0x02, 0x01) + vin.toByteArray(Charsets.US_ASCII).toList()
                    0x04 -> byteArrayOf(0x49, 0x04, 0x01) + calId.toByteArray(Charsets.US_ASCII).toList()
                    else -> neg(0x09, 0x12)
                }
                0x22 -> if (ecuId != null && payload.size == 3 && payload.u(1) == 0xF1 && payload.u(2) == 0x82) {
                    byteArrayOf(0x62, 0xF1.toByte(), 0x82.toByte()) + ecuId.chunked(2).map { it.toInt(16).toByte() }
                } else {
                    neg(0x22, 0x31)
                }
                0xBF, 0xA0, 0xA8 -> throw IsoTpException("No response from ECU (timeout)") // the real-car symptom
                0x10 -> { extended = payload.u(1) == 0x03; if (!extended) unlockedLevel = null; byteArrayOf(0x50, payload[1]) }
                0x27 -> {
                    if (!extended) return neg(0x27, 0x22)
                    when (payload.u(1)) {
                        0x01 -> byteArrayOf(0x67, 0x01, *seed)
                        0x02 -> {
                            val key = FeistelCipher(KEY, level = 1).computeKey(seed)
                            val sent = payload.copyOfRange(2, payload.size)
                            if (sent.contentEquals(key)) { unlockedLevel = 1; byteArrayOf(0x67, 0x02) } else neg(0x27, 0x35)
                        }
                        else -> neg(0x27, 0x12)
                    }
                }
                0x23 -> {
                    if (unlockedLevel != 1) return neg(0x23, 0x33)
                    readRequests++
                    val addr = (payload.u(2) shl 24) or (payload.u(3) shl 16) or (payload.u(4) shl 8) or payload.u(5)
                    val len = (payload.u(6) shl 8) or payload.u(7)
                    if (len > maxReadBlock || addr + len > rom.size) return neg(0x23, 0x31)
                    byteArrayOf(0x63) + rom.copyOfRange(addr, addr + len).toList()
                }
                else -> neg(payload.u(0), 0x11)
            }
        }

        private companion object {
            val KEY = com.raytunes.rom.EngineProfile.WRX_FA20_2015_2021.keysByLevel.getValue(1)
        }
    }

    private fun fakeRom(size: Int) = Random(11).nextBytes(size)

    @Test
    fun fallsBackToTheBootloaderWhenPlainSsmRefusesEverything() = runBlocking {
        val rom = fakeRom(com.raytunes.rom.RomLayouts.FA20DIT_HITACHI_2_5MB.size)
        val session = EcuSession(FakeHitachi(rom))
        session.connect()
        assertTrue(session.canReadRom) // the UDS CalID read (09 04) still identifies it as a readable Subaru
        val progress = mutableListOf<Double>()
        val readBack = HitachiBootloaderReader.read(session) { progress += it }
        assertArrayEquals(rom, readBack)
        assertEquals(1.0, progress.last(), 0.0)
    }

    @Test
    fun backupRomDispatchesToTheBootloaderAutomatically() = runBlocking {
        val rom = fakeRom(com.raytunes.rom.RomLayouts.FA20DIT_HITACHI_2_5MB.size)
        val session = EcuSession(FakeHitachi(rom))
        session.connect()
        val backup = session.backupRom()
        assertArrayEquals(rom, backup.rom)
        assertNull(backup.stoppedAt)
    }

    @Test
    fun refusesCleanlyWhenNoProfileIsCatalogued() = runBlocking {
        // No calibration profile is registered for this made-up CalID, so unlockEngineSecurity itself refuses.
        val rom = fakeRom(com.raytunes.rom.RomLayouts.FA20DIT_HITACHI_2_5MB.size)
        val session = EcuSession(FakeHitachi(rom, calId = "ZZZZ0000"))
        session.connect()
        try {
            HitachiBootloaderReader.read(session)
            fail("should refuse")
        } catch (e: RomReadException) {
            assertTrue(e.message!!.contains("unlock"))
        }
    }

    @Test
    fun plainSsmEcuNeverTouchesTheBootloaderPath() = runBlocking {
        // Sanity check: an ECU that answers plain SSM fine still goes through RomReader, unaffected by this fallback.
        val rom = fakeRom(0x100000)
        val session = EcuSession(com.raytunes.transport.CanLink(com.raytunes.sim.SimulatedTransport(com.raytunes.sim.SimulatedEcu(rom = { rom }))))
        session.connect()
        val backup = session.backupRom()
        assertArrayEquals(rom, backup.rom)
    }

    private fun validWrx25MbRom(): ByteArray {
        val layout = com.raytunes.rom.RomLayouts.FA20DIT_HITACHI_2_5MB
        val rom = fakeRom(layout.size)
        fun word(at: Int, v: Int) { rom[at] = (v shr 8).toByte(); rom[at + 1] = v.toByte() }
        word(0x6000, 0x5555); word(0x27FFF2, 0xAAAA); word(0x27FFE0, 0x5AA5); word(0x27FFE2, 0x5AA5)
        layout.checksum.fix(rom)
        assertTrue(layout.checksum.isValid(rom))
        return rom
    }

    private fun validWrx2MbRom(): ByteArray {
        val layout = com.raytunes.rom.RomLayouts.FA20DIT_HITACHI_2MB
        val rom = fakeRom(layout.size)
        fun word(at: Int, v: Int) { rom[at] = (v shr 8).toByte(); rom[at + 1] = v.toByte() }
        word(0x6000, 0x5555); word(0x1FFFF2, 0xAAAA); word(0x1FFFE0, 0x5AA5); word(0x1FFFE2, 0x5AA5); word(0x6010, 0x1234); word(0x006C, 0x1234)
        layout.checksum.fix(rom)
        assertTrue(layout.checksum.isValid(rom))
        return rom
    }

    @Test
    fun blankVinTwoMbEcuReadsExactlyItsTwoMbInOnePass() = runBlocking {
        // A 2016 WRX (LF75301K, SH72543R) whose ECU reports a VIN of zeros: the fake refuses any read past 0x200000.
        val rom = validWrx2MbRom()
        val session = EcuSession(FakeHitachi(rom, calId = "LF75301K", vin = "00000000000000000", ecuId = "A669B07007"))
        session.connect()
        val steps = mutableSetOf<String>()
        val backup = HitachiBootloaderReader.backup(session, onProgress = { label, _ -> steps += label })
        assertEquals(0x200000, backup.rom.size)
        assertArrayEquals(rom, backup.rom)
        assertNull(backup.stoppedAt)
        assertEquals(setOf("Reading ROM"), steps)
    }

    @Test
    fun aRecognisedTwoAndAHalfMbCarRefusedAt2MbIsAnErrorNotA2MbRom() = runBlocking {
        // The default VIN is a 2020 WRX (SH72544R, 2.5 MB): a refusal at 0x200000 is a failed read, whatever the checksum says.
        val session = EcuSession(FakeHitachi(validWrx2MbRom(), calId = "LF75301K", ecuId = "A669B07007"))
        session.connect()
        try {
            HitachiBootloaderReader.read(session)
            fail("a recognised 2.5 MB car must not accept a 2 MB read")
        } catch (e: RomReadException) {
            assertTrue(e.address!! <= 0x200000)
        }
    }

    @Test
    fun blankVinTwoAndAHalfMbEcuStillReadsTwoAndAHalfMb() = runBlocking {
        val rom = validWrx25MbRom()
        val session = EcuSession(FakeHitachi(rom, vin = "00000000000000000", ecuId = "A669B07007"))
        session.connect()
        val backup = HitachiBootloaderReader.backup(session)
        assertEquals(0x280000, backup.rom.size)
        assertArrayEquals(rom, backup.rom)
    }

    @Test
    fun blankVinTwoMbReadWithABadChecksumIsNotTakenAsComplete() = runBlocking {
        // Unrecognised CalID + blank VIN exercises the unknown-size 2 MB boundary probe: a bad checksum must still fail.
        val rom = validWrx2MbRom().also { it[0x50000] = (it[0x50000] + 1).toByte() }
        val session = EcuSession(FakeHitachi(rom, calId = "LV99999X", vin = "00000000000000000", ecuId = "A669B07007"))
        session.connect()
        try {
            HitachiBootloaderReader.read(session)
            fail("a 2 MB read that fails its checksum must not pass as a whole ROM")
        } catch (e: RomReadException) {
            assertEquals(0x200000, e.address)
        }
    }

    @Test
    fun blankVinFallsBackToCalIdForPlatformAndName() {
        val admWrx = com.raytunes.vehicle.VehicleDetector.detect("00000000000000000", "LF75301K")
        assertEquals(com.raytunes.vehicle.Platform.WRX_VA, admWrx.platform)
        assertTrue(admWrx.tuningSupported)

        val fffWrx20 = com.raytunes.vehicle.VehicleDetector.detect("FFFFFFFFFFFFFFFFF", "LF9G002T")
        assertEquals(com.raytunes.vehicle.Platform.WRX_VA_LATE, fffWrx20.platform)

        val blankBrz = com.raytunes.vehicle.VehicleDetector.detect(null, "ZA1JV00C")
        assertEquals(com.raytunes.vehicle.Platform.BRZ_GEN1, blankBrz.platform)

        val admVinWrx = com.raytunes.vehicle.VehicleDetector.detect("JF1VAGK83GG012345", null)
        assertEquals(com.raytunes.vehicle.Platform.WRX_VA, admVinWrx.platform)
    }

    @Test
    fun bootloaderBackupCompletesInSinglePassWhenChecksumIsValid() = runBlocking {
        val rom = validWrx25MbRom()
        val session = EcuSession(FakeHitachi(rom))
        session.connect()
        val steps = mutableSetOf<String>()
        val notes = mutableListOf<String>()
        val backup = HitachiBootloaderReader.backup(
            session,
            onNote = { notes += it },
            onProgress = { label, _ -> steps += label },
        )
        assertArrayEquals(rom, backup.rom)
        assertNull(backup.stoppedAt)
        assertEquals(setOf("Reading ROM"), steps)
        assertTrue(notes.any { it.contains("single-pass", ignoreCase = true) })
    }

    @Test
    fun bootloaderBackupFallsBackToTwoPassesWhenChecksumIsInvalid() = runBlocking {
        val rom = validWrx25MbRom().also { it[0x50000] = (it[0x50000] + 1).toByte() }
        val session = EcuSession(FakeHitachi(rom))
        session.connect()
        val steps = mutableSetOf<String>()
        val backup = HitachiBootloaderReader.backup(
            session,
            onProgress = { label, _ -> steps += label },
        )
        assertArrayEquals(rom, backup.rom)
        assertNull(backup.stoppedAt)
        assertEquals(setOf("Reading ROM", "Reading again to check"), steps)
    }

    @Test
    fun usesFast398KbChunkWhenWiredEcuAcceptsIt() = runBlocking {
        val rom = fakeRom(0x10000) // 64 KB
        val fake = FakeHitachi(rom)
        val session = EcuSession(fake)
        session.connect()
        val notes = mutableListOf<String>()
        val got = HitachiBootloaderReader.read(session, maxLength = rom.size, onNote = { notes += it })
        assertArrayEquals(rom, got)
        // 65536 / 4080 = 17 requests (vs 64 requests at 1024 bytes)
        assertEquals(17, fake.readRequests)
        assertTrue(notes.any { it.contains("3.98 KB") })
    }

    @Test
    fun fallsBackTo1KbWhenEcuRefusesFast398KbChunk() = runBlocking {
        val rom = fakeRom(0x10000) // 64 KB
        val fake = FakeHitachi(rom, maxReadBlock = 1024)
        val session = EcuSession(fake)
        session.connect()
        val got = HitachiBootloaderReader.read(session, maxLength = rom.size)
        assertArrayEquals(rom, got)
        // 1 refused 4080-byte probe + 64 x 1024-byte reads = 65 requests
        assertEquals(65, fake.readRequests)
    }
}
