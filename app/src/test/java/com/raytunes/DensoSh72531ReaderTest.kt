package com.raytunes

import com.raytunes.params.LoggingLayout
import com.raytunes.params.ParamSource
import com.raytunes.params.Parameter
import com.raytunes.protocol.FlashException
import com.raytunes.protocol.IsoTpException
import com.raytunes.rom.DensoSh72531PayloadCipher
import com.raytunes.rom.DensoSh72531SeedKey
import com.raytunes.rom.RomLayouts
import com.raytunes.session.DensoSh72531Flasher
import com.raytunes.session.DensoSh72531Reader
import com.raytunes.session.EcuSession
import com.raytunes.session.RomReadException
import com.raytunes.session.SubaruEcuFlasher
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import com.raytunes.vehicle.Platform
import com.raytunes.vehicle.VehicleDetector
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import kotlin.random.Random

/**
 * Unit tests for 2013–2020 Subaru BRZ / Scion FR-S / Toyota 86 (Denso SH72531, 1.25 MB) ROM read
 * support, VIN detection, seed/key crypto, payload decryption, and in-car/bench bootloader flows.
 */
class DensoSh72531ReaderTest {

    @Before
    fun setUp() {
        DensoSh72531Reader.delayScale = 0L
        DensoSh72531Flasher.delayScale = 0L
        SubaruEcuFlasher.delayScale = 0L
    }

    @After
    fun tearDown() {
        DensoSh72531Reader.delayScale = 1L
        DensoSh72531Flasher.delayScale = 1L
        SubaruEcuFlasher.delayScale = 1L
    }

    @Test
    fun detectsGen1AndGen2BrzAnd86Vins() {
        val brz2015 = VehicleDetector.detect("JF1ZCAC10F9600123")
        assertEquals(Platform.BRZ_GEN1, brz2015.platform)
        assertEquals(2015, brz2015.year)
        assertTrue(brz2015.platform.isSubaru)
        assertTrue(brz2015.tuningSupported)

        val frs2013 = VehicleDetector.detect("JF1ZNAA12D1700456")
        assertEquals(Platform.BRZ_GEN1, frs2013.platform)
        assertEquals(2013, frs2013.year)

        val brz2023 = VehicleDetector.detect("JF1ZDBE14P9700789")
        assertEquals(Platform.BRZ_GEN2, brz2023.platform)
        assertEquals(2023, brz2023.year)
        assertTrue(brz2023.platform.isSubaru)

        val gr86_2022 = VehicleDetector.detect("JF1ZNBE18N9700321")
        assertEquals(Platform.BRZ_GEN2, gr86_2022.platform)
        assertEquals(2022, gr86_2022.year)

        val fxt2016 = VehicleDetector.detect("JF2SJGWC0GH500123")
        assertEquals(Platform.FORESTER_XT_SJ, fxt2016.platform)
        assertEquals(2016, fxt2016.year)
        assertTrue(fxt2016.tuningSupported)

        val levorg2017 = VehicleDetector.detect("JF1VM4K85HG000456")
        assertEquals(Platform.LEVORG_VM, levorg2017.platform)
        assertEquals(2017, levorg2017.year)
        assertTrue(levorg2017.tuningSupported)

        assertEquals(
            com.raytunes.rom.EngineProfile.WRX_FA20_2015_2021,
            com.raytunes.rom.EngineProfile.forCalId("LV9N101C"),
        )
    }

    @Test
    fun seedKeyMatchesFastEcuReferenceAlgorithm() {
        // Independent direct translation of FastECU's FlashEcuSubaruDensoSH72531Can::calculate_seed_key.
        fun fastEcuRef(seedBytes: ByteArray): ByteArray {
            val keys = intArrayOf(
                0x78B1, 0x4625, 0x201C, 0x9EA5,
                0xAD6B, 0x35F4, 0xFD21, 0x5E71,
                0xB046, 0x7F4A, 0x4B75, 0x93F9,
                0x1895, 0x8961, 0x3ECC, 0x862B,
            )
            val sbox = intArrayOf(
                0x5, 0x6, 0x7, 0x1, 0x9, 0xC, 0xD, 0x8,
                0xA, 0xD, 0x2, 0xB, 0xF, 0x4, 0x0, 0x3,
                0xB, 0x4, 0x6, 0x0, 0xF, 0x2, 0xD, 0x9,
                0x5, 0xC, 0x1, 0xA, 0x3, 0xD, 0xE, 0x8,
            )
            var seed = ((seedBytes[0].toInt() and 0xFF) shl 24) or
                ((seedBytes[1].toInt() and 0xFF) shl 16) or
                ((seedBytes[2].toInt() and 0xFF) shl 8) or
                (seedBytes[3].toInt() and 0xFF)
            for (ki in 15 downTo 0) {
                val wordIdx = seed and 0xFFFF
                val wordEnc = (seed ushr 16) and 0xFFFF
                var index = (wordIdx xor keys[ki]) and 0xFFFF
                index = index + (index shl 16)
                var encKey = 0
                for (n in 0 until 4) {
                    encKey += sbox[(index ushr (n * 4)) and 0x1F] shl (n * 4)
                }
                encKey = ((encKey ushr 3) + (encKey shl 13)) and 0xFFFF
                seed = ((encKey xor wordEnc) and 0xFFFF) + (wordIdx shl 16)
            }
            seed = (seed ushr 16) or (seed shl 16)
            return byteArrayOf(
                (seed ushr 24).toByte(),
                (seed ushr 16).toByte(),
                (seed ushr 8).toByte(),
                seed.toByte(),
            )
        }

        val seeds = listOf(
            byteArrayOf(0x11, 0x22, 0x33, 0x44),
            byteArrayOf(0x00, 0x00, 0x00, 0x01),
            byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()),
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
        )
        for (s in seeds) {
            assertArrayEquals(fastEcuRef(s), DensoSh72531SeedKey.computeKey(s))
        }
    }

    @Test
    fun payloadCipherRoundTrips() {
        val rng = Random(42)
        val plain = ByteArray(1024) { rng.nextInt(256).toByte() }
        val enc = DensoSh72531PayloadCipher.encrypt(plain)
        assertFalse(enc.contentEquals(plain))
        val dec = DensoSh72531PayloadCipher.decrypt(enc)
        assertArrayEquals(plain, dec)
    }

    /**
     * Simulated 2013–2020 BRZ Denso SH72531 ECU implementing FastECU's exact CAN bootloader handshake
     * (both in-car and bench modes) and encrypted `0xB7` page reads.
     */
    private class FakeBrzSh72531(
        val plainPayload: ByteArray,
        val inCarMode: Boolean = true,
        val failAtOffset: Int? = null,
    ) : EcuLink {
        override val displayName = "fake brz sh72531"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null

        private val encryptedPayload = DensoSh72531PayloadCipher.encrypt(plainPayload)
        private val seed = byteArrayOf(0x12, 0x34, 0x56, 0x78)

        private var unlocked = false
        private var inKernel = false
        private var seen34 = false
        private var seen35 = false
        private var readStart = 0
        private var readLen = 0
        private var kernelPrepStage = 0

        val broadcasts = mutableListOf<Pair<Int, ByteArray>>()
        var stopCount = 0
        var defaultSessionCount = 0

        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)

        override suspend fun sendUnacknowledged(txId: Int, rxId: Int, payload: ByteArray) {
            broadcasts += txId to payload.copyOf()
        }

        private fun neg(sid: Int, nrc: Int) = byteArrayOf(0x7F, sid.toByte(), nrc.toByte())

        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            if (txId != 0x7E0 || rxId != 0x7E8) throw IsoTpException("timeout")
            return when (payload.u(0)) {
                0x01 -> if (payload.size == 2 && payload.u(1) == 0x00) byteArrayOf(0x41, 0x00, 0x18, 0, 0, 0) else neg(0x01, 0x12)
                0x09 -> when (payload.u(1)) {
                    0x02 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1ZCAC10F9600123".toByteArray(Charsets.US_ASCII)
                    0x04 -> byteArrayOf(0x49, 0x04, 0x01) + "ZA1JA01C".toByteArray(Charsets.US_ASCII)
                    else -> neg(0x09, 0x12)
                }
                0xBF, 0xA0, 0xA8 -> throw IsoTpException("timeout")
                0x10 -> when (val sub = payload.u(1)) {
                    0x01 -> {
                        defaultSessionCount++
                        inKernel = false
                        unlocked = false
                        byteArrayOf(0x50, 0x01)
                    }
                    0x5F -> {
                        if (inCarMode && unlocked) {
                            kernelPrepStage = 1
                            byteArrayOf(0x50, 0x63)
                        } else {
                            byteArrayOf(0x50, 0x01)
                        }
                    }
                    0x62 -> {
                        if (!inCarMode || !unlocked || kernelPrepStage < 1) return neg(0x10, 0x22)
                        inKernel = true
                        byteArrayOf(0x50, 0x62)
                    }
                    0x43 -> {
                        if (inCarMode) return neg(0x10, 0x22)
                        byteArrayOf(0x50, 0x43)
                    }
                    0x42 -> {
                        if (inCarMode || !unlocked) return neg(0x10, 0x22)
                        inKernel = true
                        byteArrayOf(0x50, 0x42)
                    }
                    else -> neg(0x10, 0x12)
                }
                0x22 -> {
                    if (payload.size == 3 && payload.u(1) == 0x10 && payload.u(2) == 0x1D) {
                        val modeByte = if (inCarMode) 0x00 else 0xFF
                        byteArrayOf(0x62, 0x10, 0x1D, modeByte.toByte())
                    } else {
                        neg(0x22, 0x31)
                    }
                }
                0x27 -> when (payload.u(1)) {
                    0x61 -> byteArrayOf(0x67, 0x61, *seed)
                    0x62 -> {
                        val expected = DensoSh72531SeedKey.computeKey(seed)
                        val sent = payload.copyOfRange(2, payload.size)
                        if (sent.contentEquals(expected)) {
                            unlocked = true
                            byteArrayOf(0x67, 0x62)
                        } else {
                            neg(0x27, 0x35)
                        }
                    }
                    else -> neg(0x27, 0x12)
                }
                0x34 -> {
                    if (!inKernel || payload.size != 11 || payload.u(1) != 0x04 || payload.u(2) != 0x44) {
                        return neg(0x34, 0x22)
                    }
                    readStart = beInt(payload, 3)
                    readLen = beInt(payload, 7)
                    seen34 = true
                    byteArrayOf(0x74, 0x20, 0x01, 0x05)
                }
                0x35 -> {
                    if (!seen34 || payload.size != 11 || payload.u(1) != 0x04 || payload.u(2) != 0x44) {
                        return neg(0x35, 0x22)
                    }
                    seen35 = true
                    byteArrayOf(0x75, 0x20, 0x01, 0x01)
                }
                0xB7 -> {
                    if (!seen35 || payload.size != 5) return neg(0xB7, 0x22)
                    val addr = beInt(payload, 1)
                    val off = addr - readStart
                    if (failAtOffset != null && off >= failAtOffset) throw IsoTpException("timeout")
                    if (off < 0 || off + DensoSh72531Reader.PAGE_SIZE > encryptedPayload.size) return neg(0xB7, 0x31)
                    byteArrayOf(0xF7.toByte()) + encryptedPayload.copyOfRange(off, off + DensoSh72531Reader.PAGE_SIZE)
                }
                0x37 -> {
                    stopCount++
                    byteArrayOf(0x77)
                }
                else -> neg(payload.u(0), 0x11)
            }
        }

        private fun beInt(b: ByteArray, o: Int) =
            ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
    }

    @Test
    fun inCarReadDecryptsAndAssemblesFullRomAndWakesModules() = runBlocking {
        val rng = Random(7)
        val plain = ByteArray(DensoSh72531Reader.READ_LENGTH) { rng.nextInt(256).toByte() }
        val fake = FakeBrzSh72531(plain, inCarMode = true)
        val session = EcuSession(fake)
        val info = session.identify()

        assertEquals(Platform.BRZ_GEN1, info.vehicle.platform)
        assertTrue(session.canReadRom)
        assertNull(session.engineSecurityProfile) // keeps Write ROM disabled on BRZ

        val backup = session.backupRom()
        assertNull(backup.stoppedAt)
        assertEquals(DensoSh72531Reader.ROM_SIZE, backup.rom.size)

        // First 0x8000 bytes (bootloader area) padded with 0xFF.
        for (i in 0 until DensoSh72531Reader.READ_START) {
            assertEquals("pad byte at 0x%X".format(i), 0xFF.toByte(), backup.rom[i])
        }
        // Decrypted payload matches original plaintext byte-for-byte.
        val extracted = backup.rom.copyOfRange(
            DensoSh72531Reader.READ_START,
            DensoSh72531Reader.READ_START + DensoSh72531Reader.READ_LENGTH,
        )
        assertArrayEquals(plain, extracted)
        // Last 0x100 bytes padded with 0xFF.
        for (i in 0x13FF00 until DensoSh72531Reader.ROM_SIZE) {
            assertEquals("end pad byte at 0x%X".format(i), 0xFF.toByte(), backup.rom[i])
        }

        // Verify quiet + wake broadcasts, 0x37 stop, and 10 01 cleanup.
        assertTrue(fake.broadcasts.any { it.first == 0x7DF && it.second.contentEquals(byteArrayOf(0x28, 0x03, 0x01)) })
        assertTrue(fake.broadcasts.any { it.first == 0x7DF && it.second.contentEquals(byteArrayOf(0x28, 0x00, 0x01)) })
        assertEquals(1, fake.stopCount)
        assertEquals(1, fake.defaultSessionCount)
    }

    @Test
    fun benchReadEnters1043And1042WithoutModuleQuiet() = runBlocking {
        val plain = ByteArray(1024) { (it * 31 + 7).toByte() }
        val fake = FakeBrzSh72531(plain, inCarMode = false)
        val session = EcuSession(fake)

        val rom = DensoSh72531Reader.read(session, length = plain.size)
        assertEquals(DensoSh72531Reader.READ_START + plain.size, rom.size)
        assertArrayEquals(plain, rom.copyOfRange(DensoSh72531Reader.READ_START, rom.size))
        assertTrue("bench mode should not broadcast module quiet/wake frames", fake.broadcasts.isEmpty())
        assertEquals(1, fake.stopCount)
        assertEquals(1, fake.defaultSessionCount)
    }

    @Test
    fun midReadFailureStillStopsDumpAndWakesModules() = runBlocking {
        val plain = ByteArray(2048) { it.toByte() }
        val fake = FakeBrzSh72531(plain, inCarMode = true, failAtOffset = 512)
        val session = EcuSession(fake)

        try {
            DensoSh72531Reader.read(session, length = plain.size)
            fail("expected RomReadException")
        } catch (e: RomReadException) {
            assertEquals(DensoSh72531Reader.READ_START + 512, e.address)
        }

        assertTrue("must send 0x37 stop in finally", fake.stopCount >= 1)
        assertTrue(
            "must wake vehicle modules even after failure",
            fake.broadcasts.any { it.first == 0x7DF && it.second.contentEquals(byteArrayOf(0x28, 0x00, 0x01)) },
        )
        assertEquals(1, fake.defaultSessionCount)
    }

    @Test
    fun brzDefaultLayoutExcludesTurboOnlyChannels() {
        fun param(id: String, name: String) = Parameter(
            id = id,
            name = name,
            unit = "",
            decimals = 1,
            source = ParamSource.SubUds(0xFFF80000L, 2),
            defaultOn = true,
            decode = { 0.0 },
        )
        val params = listOf(
            param("P1", "Engine Speed"),
            param("P2", "Target Boost"),
            param("P3", "Wastegate Duty"),
            param("P4", "Ignition Advance Multiplier"),
        )
        val brzDefaults = LoggingLayout.defaultLayout(params, Platform.BRZ_GEN1)
        assertEquals(listOf("P1", "P4"), brzDefaults)

        val wrxDefaults = LoggingLayout.defaultLayout(params, Platform.WRX_VA)
        assertEquals(listOf("P1", "P2", "P3", "P4"), wrxDefaults)
    }

    @Test
    fun brzProbeReportIncludesHeaderMaskedVinAndProbeLines() = runBlocking {
        val fake = FakeBrzSh72531(ByteArray(256), inCarMode = true)
        val session = EcuSession(fake)
        session.identify()

        val report = session.probeFastLogging(emptyList()).joinToString("\n")
        assertTrue(report.contains("RayTuned Fast Logging Probe"))
        assertTrue(report.contains("BRZ_GEN1"))
        assertTrue(report.contains("JF1ZCAC10F9******"))
        assertFalse("full VIN serial should be masked in shareable report", report.contains("600123"))
        assertTrue(report.contains("CalID: ZA1JA01C"))
        assertTrue(report.contains("Probe 0x2A"))
    }

    /** Simulated Denso SH72531 ECU supporting write (0x34, 0x31 erase, 0xB6 pages, 0x37, 0x0202 verify) and OBK recovery. */
    private class FakeBrzWritableEcu(
        val inCarMode: Boolean = true,
        val obkAlreadyActive: Boolean = false,
        val failChecksumVerify: Boolean = false,
    ) : EcuLink {
        override val displayName = "fake brz writable"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null

        private val seed = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        private var unlocked = false
        private var kernelPrep = false
        private var inKernel = obkAlreadyActive
        private var writeStart = 0
        private var writeLen = 0
        var erased = false
        var verified = false
        val written = LinkedHashMap<Int, ByteArray>()
        val broadcasts = mutableListOf<Pair<Int, ByteArray>>()

        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)
        override suspend fun sendUnacknowledged(txId: Int, rxId: Int, payload: ByteArray) {
            broadcasts += txId to payload.copyOf()
        }

        private fun neg(sid: Int, nrc: Int) = byteArrayOf(0x7F, sid.toByte(), nrc.toByte())

        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            if (txId != 0x7E0 || rxId != 0x7E8) throw IsoTpException("timeout")
            return when (payload.u(0)) {
                0x10 -> when (payload.u(1)) {
                    0x5F -> when {
                        inKernel -> byteArrayOf(0x50, 0x5F)
                        inCarMode && unlocked -> { kernelPrep = true; byteArrayOf(0x50, 0x63) }
                        else -> byteArrayOf(0x50, 0x01)
                    }
                    0x62 -> if (inCarMode && unlocked && kernelPrep) { inKernel = true; byteArrayOf(0x50, 0x62) } else neg(0x10, 0x22)
                    0x43 -> if (!inCarMode) byteArrayOf(0x50, 0x43) else neg(0x10, 0x22)
                    0x42 -> if (!inCarMode && unlocked) { inKernel = true; byteArrayOf(0x50, 0x42) } else neg(0x10, 0x22)
                    else -> neg(0x10, 0x12)
                }
                0x22 -> if (payload.size == 3 && payload.u(1) == 0x10 && payload.u(2) == 0x1D) {
                    byteArrayOf(0x62, 0x10, 0x1D, if (inCarMode) 0x00 else 0xFF.toByte())
                } else neg(0x22, 0x31)
                0x27 -> when (payload.u(1)) {
                    0x61 -> byteArrayOf(0x67, 0x61, *seed)
                    0x62 -> if (payload.copyOfRange(2, payload.size).contentEquals(DensoSh72531SeedKey.computeKey(seed))) {
                        unlocked = true; byteArrayOf(0x67, 0x62)
                    } else neg(0x27, 0x35)
                    else -> neg(0x27, 0x12)
                }
                0x34 -> {
                    if (!inKernel || payload.size != 11 || payload.u(1) != 0x04 || payload.u(2) != 0x44) return neg(0x34, 0x22)
                    writeStart = ((payload[3].toInt() and 0xFF) shl 24) or ((payload[4].toInt() and 0xFF) shl 16) or
                        ((payload[5].toInt() and 0xFF) shl 8) or (payload[6].toInt() and 0xFF)
                    writeLen = ((payload[7].toInt() and 0xFF) shl 24) or ((payload[8].toInt() and 0xFF) shl 16) or
                        ((payload[9].toInt() and 0xFF) shl 8) or (payload[10].toInt() and 0xFF)
                    byteArrayOf(0x74, 0x20, 0x01, 0x05)
                }
                0x31 -> when {
                    payload.size == 8 && payload.u(1) == 0x01 && payload.u(2) == 0x02 && payload.u(3) == 0x01 &&
                        payload.u(4) == 0xFF && payload.u(5) == 0xFF && payload.u(6) == 0xFF && payload.u(7) == 0xFF -> {
                        erased = true
                        byteArrayOf(0x71, 0x01, 0x02)
                    }
                    payload.size == 5 && payload.u(1) == 0x01 && payload.u(2) == 0x02 && payload.u(3) == 0x02 && payload.u(4) == 0x01 -> {
                        if (failChecksumVerify) neg(0x31, 0x22)
                        else { verified = true; byteArrayOf(0x71, 0x01, 0x02) }
                    }
                    else -> neg(0x31, 0x31)
                }
                0xB6 -> {
                    if (!erased || payload.size != 5 + DensoSh72531Flasher.PAGE_SIZE) return neg(0xB6, 0x22)
                    val addr = ((payload[1].toInt() and 0xFF) shl 24) or ((payload[2].toInt() and 0xFF) shl 16) or
                        ((payload[3].toInt() and 0xFF) shl 8) or (payload[4].toInt() and 0xFF)
                    written[addr] = payload.copyOfRange(5, payload.size)
                    byteArrayOf(0xF6.toByte())
                }
                0x37 -> byteArrayOf(0x77)
                else -> neg(payload.u(0), 0x11)
            }
        }
    }

    @Test
    fun brzInCarWriteEncryptsFlashesVerifiesAndWakesModules() = runBlocking {
        val rom = ByteArray(DensoSh72531Flasher.ROM_SIZE) { (it * 13 + 5).toByte() }
        val ecu = FakeBrzWritableEcu(inCarMode = true, obkAlreadyActive = false)
        val res = DensoSh72531Flasher.write(EcuSession(ecu), rom, writeLength = 1024, recoveryOnly = false)

        assertEquals(1024, res.bytesWritten)
        assertTrue(ecu.erased)
        assertTrue(ecu.verified)
        assertEquals(4, ecu.written.size)
        // Decrypted written pages must match original plaintext bytes at 0x8000..0x83FF.
        val recovered = ByteArray(1024)
        for (p in 0 until 4) {
            val addr = DensoSh72531Flasher.WRITE_START + p * 256
            DensoSh72531PayloadCipher.decrypt(ecu.written[addr]!!).copyInto(recovered, p * 256)
        }
        assertArrayEquals(rom.copyOfRange(0x8000, 0x8400), recovered)
        // Must quiet and wake vehicle modules in-car.
        assertTrue(ecu.broadcasts.any { it.first == 0x7DF && it.second.contentEquals(byteArrayOf(0x28, 0x03, 0x01)) })
        assertTrue(ecu.broadcasts.any { it.first == 0x7DF && it.second.contentEquals(byteArrayOf(0x28, 0x00, 0x01)) })
    }

    @Test
    fun brzObkRecoverySkipsHandshakeWhenActiveAndRefusesWhenNotActive() = runBlocking {
        val rom = ByteArray(DensoSh72531Flasher.ROM_SIZE) { 0x42 }

        // OBK active (10 5F -> 50 5F): recovery succeeds with zero broadcast quiet frames.
        val stuckEcu = FakeBrzWritableEcu(inCarMode = true, obkAlreadyActive = true)
        val res = DensoSh72531Flasher.write(EcuSession(stuckEcu), rom, writeLength = 512, recoveryOnly = true)
        assertEquals(512, res.bytesWritten)
        assertTrue(stuckEcu.verified)
        assertTrue(stuckEcu.broadcasts.isEmpty())

        // Healthy ECU (OBK not active): recoveryOnly MUST refuse without erasing anything.
        val healthyEcu = FakeBrzWritableEcu(inCarMode = true, obkAlreadyActive = false)
        try {
            DensoSh72531Flasher.write(EcuSession(healthyEcu), rom, writeLength = 512, recoveryOnly = true)
            fail("expected FlashException when OBK not active")
        } catch (_: FlashException) {
            assertFalse("must not erase when OBK probe fails", healthyEcu.erased)
        }

        // Hardware checksum error (7F 31 22) fails fast with NRC 0x22.
        val badChecksumEcu = FakeBrzWritableEcu(inCarMode = true, obkAlreadyActive = true, failChecksumVerify = true)
        try {
            DensoSh72531Flasher.write(EcuSession(badChecksumEcu), rom, writeLength = 256, recoveryOnly = true)
            fail("expected FlashException on 7F 31 22")
        } catch (e: FlashException) {
            assertEquals(0x22, e.nrc)
        }
    }

    @Test
    fun brzLayoutFixesAndValidates32BitChecksumTableAt13F500() {
        val rom = ByteArray(RomLayouts.BRZ_DENSO_SH72531.size)
        // Put one checksum range [0x8000..0x80FF] in entry 0 at 0x13F500, and end marker (0, 0, 0x5AA5A55A) in entry 1.
        fun putInt(at: Int, v: Int) {
            rom[at] = (v ushr 24).toByte(); rom[at + 1] = (v ushr 16).toByte()
            rom[at + 2] = (v ushr 8).toByte(); rom[at + 3] = v.toByte()
        }
        putInt(0x8000, 0x12345678)
        putInt(0x13F500, 0x00008000)
        putInt(0x13F504, 0x000080FF)
        putInt(0x13F508, 0x00000000) // wrong checksum initially
        putInt(0x13F50C, 0x00000000)
        putInt(0x13F510, 0x00000000)
        putInt(0x13F514, 0x5AA5A55A)

        val cs = RomLayouts.BRZ_DENSO_SH72531.checksum
        assertFalse(cs.isValid(rom))
        cs.fix(rom)
        assertTrue(cs.isValid(rom))
    }
}
