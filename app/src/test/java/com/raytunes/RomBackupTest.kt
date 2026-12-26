package com.raytunes

import com.raytunes.protocol.EcuClient
import com.raytunes.rom.RomLayouts
import com.raytunes.session.EcuSession
import com.raytunes.session.RomReadException
import com.raytunes.session.RomReader
import com.raytunes.sim.SimulatedEcu
import com.raytunes.sim.SimulatedTransport
import com.raytunes.transport.CanLink
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/** ROM backup in the app: read twice, compare, wired cables only. */
class RomBackupTest {

    private fun fakeRom(size: Int) = Random(7).nextBytes(size)

    @Test
    fun backupReadsTheWholeRomTwiceOverACable() = runBlocking {
        val rom = fakeRom(0x200000)
        val session = EcuSession(SimulatedTransport(SimulatedEcu(rom = { rom })))
        session.connect()
        assertTrue(session.canReadRom)
        val steps = mutableSetOf<String>()
        val backup = session.backupRom { label, _ -> steps += label }
        assertArrayEquals(rom, backup.rom)
        assertNull(backup.stoppedAt)
        assertEquals(setOf("Reading ROM", "Reading again to check"), steps)
        session.disconnect()
    }

    @Test
    fun neverOverBluetooth() = runBlocking {
        val rom = fakeRom(0x100000)
        val session = EcuSession(CanLink(SimulatedTransport(SimulatedEcu(rom = { rom })), wired = false))
        session.connect()
        assertFalse(session.canReadRom)
        try {
            session.backupRom()
            fail("A ROM read over Bluetooth must be refused")
        } catch (e: RomReadException) {
            assertTrue(e.message!!.contains("wired"))
        }
        session.disconnect()
    }

    /** An ECU that answers SSM block reads from [rom], except in [hole]; [flaky] makes the second pass differ. */
    private class FakeEcu(
        val rom: ByteArray,
        val hole: IntRange? = null,
        val flaky: Boolean = false,
        /** Like a phone that drops part of a big burst: 256-byte answers fail from this address on. */
        val bigFailFrom: Int? = null,
    ) : EcuLink {
        override val displayName = "fake"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null
        var reads = 0
        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)
        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            val addr = (payload.u(2) shl 16) or (payload.u(3) shl 8) or payload.u(4)
            val len = payload.u(5) + 1
            if (addr + len > rom.size || (hole != null && addr + len - 1 >= hole.first && addr <= hole.last)) {
                return byteArrayOf(0x7F, 0xA0.toByte(), 0x31)
            }
            if (bigFailFrom != null && len == 256 && addr >= bigFailFrom) throw com.raytunes.protocol.IsoTpException("ECU stopped mid-message")
            val data = rom.copyOfRange(addr, addr + len)
            if (flaky && len == 256 && ++reads == 6000) data[0] = (data[0] + 1).toByte()
            return byteArrayOf(0xE0.toByte()) + data
        }
    }

    @Test
    fun a2019EcuWithAProtectedAreaGivesAPartialBackup() = runBlocking {
        // 2.5 MB ECU that won't answer from 0x180000 to 0x1FFFFF: keeps the first 1.5 MB, read twice.
        val rom = fakeRom(0x280000)
        val backup = RomReader.backup(EcuClient(FakeEcu(rom, hole = 0x180000 until 0x200000)))
        assertEquals(0x180000, backup.stoppedAt)
        assertArrayEquals(rom.copyOf(0x180000), backup.rom)
    }

    @Test
    fun full2019RomIsTwoAndAHalfMegabytes() = runBlocking {
        val rom = fakeRom(0x280000)
        val backup = RomReader.backup(EcuClient(FakeEcu(rom)))
        assertEquals(0x280000, backup.rom.size)
        assertNull(backup.stoppedAt)
    }

    @Test
    fun dropsToSmallerBlocksWhenBigBurstsGetLost() = runBlocking {
        val rom = fakeRom(0x100000)
        val notes = mutableListOf<String>()
        val backup = RomReader.backup(EcuClient(FakeEcu(rom, bigFailFrom = 0x40000)), onNote = { notes += it })
        assertArrayEquals(rom, backup.rom)
        assertNull(backup.stoppedAt)
        assertTrue(notes.isNotEmpty())
    }

    @Test
    fun readsThatDifferAreNotSaved() = runBlocking {
        try {
            RomReader.backup(EcuClient(FakeEcu(fakeRom(0x100000), flaky = true)))
            fail("Two reads that don't match must not give a backup")
        } catch (e: RomReadException) {
            assertTrue(e.message!!.contains("don't match"))
        }
    }

    @Test
    fun anEcuThatRefusesMemoryReadsStopsStraightAway() = runBlocking {
        try {
            RomReader.backup(EcuClient(FakeEcu(fakeRom(0x100000), hole = 0 until 0x100000)))
            fail("Should stop")
        } catch (e: RomReadException) {
            assertTrue(e.sidRefused)
        }
    }

    private fun validWrx2MbRom(): ByteArray {
        val rom = fakeRom(RomLayouts.FA20DIT_HITACHI_2MB.size)
        fun word(at: Int, v: Int) { rom[at] = (v shr 8).toByte(); rom[at + 1] = v.toByte() }
        word(0x6000, 0x5555); word(0x1FFFF2, 0xAAAA); word(0x1FFFE0, 0x5AA5); word(0x1FFFE2, 0x5AA5)
        word(0x6C, 0x5555); word(0x6010, 0x5555)
        RomLayouts.FA20DIT_HITACHI_2MB.checksum.fix(rom)
        assertTrue(RomLayouts.FA20DIT_HITACHI_2MB.checksum.isValid(rom))
        return rom
    }

    @Test
    fun validChecksumRomCompletesInSinglePass() = runBlocking {
        val rom = validWrx2MbRom()
        val steps = mutableSetOf<String>()
        val notes = mutableListOf<String>()
        val backup = RomReader.backup(
            EcuClient(FakeEcu(rom)),
            onNote = { notes += it },
            onProgress = { label, _ -> steps += label },
        )
        assertArrayEquals(rom, backup.rom)
        assertNull(backup.stoppedAt)
        assertEquals(setOf("Reading ROM"), steps)
        assertTrue(notes.any { it.contains("single-pass", ignoreCase = true) })
    }

    @Test
    fun invalidChecksumRomFallsBackToTwoPasses() = runBlocking {
        val rom = validWrx2MbRom().also { it[0x50000] = (it[0x50000] + 1).toByte() }
        assertFalse(RomLayouts.FA20DIT_HITACHI_2MB.checksum.isValid(rom))
        val steps = mutableSetOf<String>()
        val backup = RomReader.backup(
            EcuClient(FakeEcu(rom)),
            onProgress = { label, _ -> steps += label },
        )
        assertArrayEquals(rom, backup.rom)
        assertNull(backup.stoppedAt)
        assertEquals(setOf("Reading ROM", "Reading again to check"), steps)
    }
}
