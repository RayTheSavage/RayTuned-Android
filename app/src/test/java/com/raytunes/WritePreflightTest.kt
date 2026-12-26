package com.raytunes

import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.Obd2
import com.raytunes.session.RomBackup
import com.raytunes.session.WritePreflight
import com.raytunes.sim.SimulatedEcu
import com.raytunes.sim.SimulatedTransport
import com.raytunes.transport.CanLink
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.runBlocking
import com.raytunes.rom.RomLayouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** The checks that must pass before a write is allowed to erase the ECU. */
class WritePreflightTest {

    /** Answers PID 0x42 with [millivolts], or refuses every request when it's null. */
    private class VoltageLink(val millivolts: Int?) : EcuLink {
        override val displayName = "fake"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null
        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)
        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            val mv = millivolts
            return if (mv != null && payload.u(0) == 0x01 && payload.u(1) == 0x42) {
                byteArrayOf(0x41, 0x42, (mv shr 8).toByte(), mv.toByte())
            } else byteArrayOf(0x7F, payload[0], 0x12)
        }
    }

    private fun volts(mv: Int?) = runBlocking { WritePreflight.batteryVolts(EcuClient(VoltageLink(mv))) }

    @Test
    fun readsTheEcuSupplyVoltage() {
        assertEquals(12.6, volts(12600)!!, 0.001)
        assertEquals(11.4, volts(11400)!!, 0.001)
    }

    @Test
    fun readsVoltageFromTheSimulatedEcu() = runBlocking {
        val session = com.raytunes.session.EcuSession(CanLink(SimulatedTransport(SimulatedEcu())))
        session.connect()
        val v = Obd2.readVoltage(session.ecu)
        assertNotNull(v)
        assertTrue("simulator voltage $v", v!! in 13.0..15.0)
        session.disconnect()
    }

    @Test
    fun anEcuThatDoesntReportVoltageGivesNull() {
        assertNull(volts(null))
    }

    @Test
    fun lowVoltageIsRefused() {
        assertNotNull(WritePreflight.voltageProblem(11.4))
        assertNotNull(WritePreflight.voltageProblem(11.99))
        assertTrue(WritePreflight.voltageProblem(11.4)!!.contains("11.4"))
        assertNotNull(WritePreflight.voltageProblem(Double.NaN))
        assertNotNull(WritePreflight.voltageProblem(Double.POSITIVE_INFINITY))
        assertNotNull(WritePreflight.voltageProblem(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun goodVoltageIsAllowed() {
        assertNull(WritePreflight.voltageProblem(12.0))
        assertNull(WritePreflight.voltageProblem(13.8))
    }

    @Test
    fun unknownVoltageIsNotRefused_theCallerWarnsInstead() {
        assertNull(WritePreflight.voltageProblem(null))
    }

    @Test
    fun engineOffProblemRefusesRunningEngineAndAllowsOffOrUnsupported() = runBlocking {
        fun rpmLink(rpm: Int?): EcuLink = object : EcuLink {
            override val displayName = "fake"
            override val wired = true
            override val canWriteTunes = true
            override var trafficListener: ((String) -> Unit)? = null
            override suspend fun open() {}
            override suspend fun close() {}
            override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
                return if (rpm != null && payload.u(0) == 0x01 && payload.u(1) == 0x0C) {
                    val raw = rpm * 4
                    byteArrayOf(0x41, 0x0C, (raw shr 8).toByte(), raw.toByte())
                } else byteArrayOf(0x7F, payload[0], 0x12)
            }
        }
        assertNull(WritePreflight.engineOffProblem(EcuClient(rpmLink(0))))
        assertNull(WritePreflight.engineOffProblem(EcuClient(rpmLink(null))))
        val running = WritePreflight.engineOffProblem(EcuClient(rpmLink(800)))
        assertNotNull(running)
        assertTrue(running!!.contains("800 rpm"))
    }

    @Test
    fun aFullBackupOfTheRightSizeIsAccepted() {
        assertNull(WritePreflight.backupProblem(RomBackup(ByteArray(0x200000), null), 0x200000))
    }

    @Test
    fun aPartialBackupIsRefused() {
        val problem = WritePreflight.backupProblem(RomBackup(ByteArray(0x180000), 0x180000), 0x200000)
        assertNotNull(problem)
        assertTrue(problem!!.contains("0x180000"))
    }

    @Test
    fun aBackupOfTheWrongSizeIsRefused() {
        assertNotNull(WritePreflight.backupProblem(RomBackup(ByteArray(0x280000), null), 0x200000))
    }

    // ---- reusing an already-saved ROM instead of making a new backup ----

    private val layout = RomLayouts.FA20DIT_HITACHI_2MB

    /** A 2 MB WRX-shaped ROM with a valid checksum and calibration ID [calId]. */
    private fun wrxRom(calId: String = "LF75300S", seed: Int = 1): ByteArray {
        val rom = Random(seed).nextBytes(0x200000)
        fun word(at: Int, v: Int) { rom[at] = (v shr 8).toByte(); rom[at + 1] = v.toByte() }
        word(0x6000, 0x5555); word(0x1FFFF2, 0xAAAA); word(0x1FFFE0, 0x5AA5); word(0x1FFFE2, 0x5AA5)
        word(0x6C, 0x5555); word(0x6010, 0x5555)
        calId.toByteArray(Charsets.US_ASCII).copyInto(rom, 0x20000)
        for (i in 0x20008 until 0x20010) rom[i] = 0
        layout.checksum.fix(rom)
        assertTrue(layout.checksum.isValid(rom))
        return rom
    }

    private val dir = Files.createTempDirectory("preflight").toFile().also { it.deleteOnExit() }
    private fun save(name: String, bytes: ByteArray) = File(dir, name).also { it.writeBytes(bytes); it.deleteOnExit() }

    @Test
    fun aSavedRomWithTheSameCalIdIsFoundAsTheBackup() {
        val target = save("tune.bin", wrxRom(seed = 2))
        val good = save("ROM_LF75300S.bin", wrxRom(seed = 1))
        val found = WritePreflight.findSavedBackup(listOf(target, good), target, 0x200000, "LF75300S", layout)
        assertEquals(good, found)
    }

    @Test
    fun theRomBeingWrittenIsNeverItsOwnBackup() {
        val target = save("tune2.bin", wrxRom(seed = 3))
        assertNull(WritePreflight.findSavedBackup(listOf(target), target, 0x200000, "LF75300S", layout))
    }

    @Test
    fun nullExcludeAllowsFlashingASavedStockBackupBackToTheCar() {
        val stock = save("ROM_LF75300S_stock.bin", wrxRom(seed = 12))
        val found = WritePreflight.findSavedBackup(listOf(stock), exclude = null, 0x200000, "LF75300S", layout)
        assertEquals(stock, found)
    }

    @Test
    fun savedRomsForAnotherCalIdWrongSizeOrBadChecksumAreSkipped() {
        val target = save("tune3.bin", wrxRom(seed = 4))
        val otherCar = save("other.bin", wrxRom(calId = "LV9N101C", seed = 5))
        val tooSmall = save("small.bin", ByteArray(0x100000))
        val corrupt = save("corrupt.bin", wrxRom(seed = 6).also { it[0x50000] = (it[0x50000] + 1).toByte() })
        assertNull(WritePreflight.findSavedBackup(listOf(otherCar, tooSmall, corrupt), target, 0x200000, "LF75300S", layout))
    }

    @Test
    fun withoutAKnownCalIdNothingIsReused() {
        val target = save("tune4.bin", wrxRom(seed = 7))
        val good = save("ROM_x.bin", wrxRom(seed = 8))
        assertNull(WritePreflight.findSavedBackup(listOf(good), target, 0x200000, null, layout))
    }

    /** An ECU that serves SSM block reads from [rom] (null = refuses every read). */
    private class RomLink(val rom: ByteArray?) : EcuLink {
        override val displayName = "fake"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null
        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)
        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            val addr = (payload.u(2) shl 16) or (payload.u(3) shl 8) or payload.u(4)
            val len = payload.u(5) + 1
            if (rom == null || addr + len > rom.size) return byteArrayOf(0x7F, 0xA0.toByte(), 0x31)
            return byteArrayOf(0xE0.toByte()) + rom.copyOfRange(addr, addr + len)
        }
    }

    @Test
    fun anEcuIdenticalToTheSavedRomMatches() = runBlocking {
        val rom = wrxRom(seed = 9)
        assertTrue(WritePreflight.ecuMatches(EcuClient(RomLink(rom.copyOf())), rom))
    }

    @Test
    fun anEcuThatDiffersFromTheSavedRomDoesNotMatch() = runBlocking {
        val rom = wrxRom(seed = 10)
        val changed = rom.copyOf().also { it[0x123456] = (it[0x123456] + 1).toByte() }
        assertFalse(WritePreflight.ecuMatches(EcuClient(RomLink(changed)), rom))
    }

    @Test
    fun anEcuThatCantBeReadDoesNotMatch() = runBlocking {
        assertFalse(WritePreflight.ecuMatches(EcuClient(RomLink(null)), wrxRom(seed = 11)))
    }
}
