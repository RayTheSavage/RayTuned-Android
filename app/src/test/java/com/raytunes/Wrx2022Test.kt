package com.raytunes

import com.raytunes.definitions.RomTable
import com.raytunes.definitions.Scaling
import com.raytunes.definitions.TableDef
import com.raytunes.params.Fa24Dids
import com.raytunes.params.ParamSource
import com.raytunes.protocol.Mode22
import com.raytunes.protocol.Mode22Reader
import com.raytunes.rom.RomFiles
import com.raytunes.rom.RomLayouts
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import com.raytunes.vehicle.Platform
import com.raytunes.vehicle.VehicleDetector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/** 2022+ WRX (FA24DIT, RH850): mode-22 logging, little-endian tables, the 4032 KB image and its checksum. */
class Wrx2022Test {

    // ---- the bundled logging list ----

    private val defs = Fa24Dids.parse(
        File("src/main/assets/FA24DIT_LHBKC40M_Torque.csv").readText(),
        File("src/main/assets/FA24DIT_LHBKC40M_DIDs.csv").readText(),
    )

    @Test
    fun all88NamedValuesLoadWithWorkingFormulas() {
        assertEquals(88, defs.size)
        val params = Fa24Dids.params(defs)
        assertTrue(params.all { it.source is ParamSource.Did })
        val maf = params.first { it.name == "Mass Airflow Sensor Voltage" }
        assertEquals(5.0, maf.decode(byteArrayOf(250.toByte())), 1e-9)                  // A*0.02
        val two = defs.first { it.bytes == 2 }
        assertTrue("2-byte formula ${two.expr}", two.expr.contains("x"))
    }

    @Test
    fun theGenericSubaruSubsetIsTheOneOfferedOn2015To2021Cars() {
        val generic = defs.filter { it.genericSubaru }
        assertEquals("15 values are marked from the public Subaru DID list", 15, generic.size)
        assertTrue(generic.any { it.name == "Mass Airflow Sensor Voltage" })
        assertFalse("2022+-only RAM values must not leak into the generic subset", generic.any { it.name == "Feedback Knock Correction" })
        val params = Fa24Dids.paramsGeneric(defs)
        assertEquals(generic.size, params.size)
        assertTrue(params.all { it.group == "Subaru mode 22" })
        assertTrue(Fa24Dids.params(defs).all { it.group == "Subaru 2022+ (mode 22)" })
    }

    @Test
    fun torqueEquationsBecomeFormulasInX() {
        assertEquals("x*0.02", Fa24Dids.toExpr("A*0.02", 1))
        assertEquals("((x))*0.25", Fa24Dids.toExpr("(A*256+B)*0.25", 2))
        assertEquals("x", Fa24Dids.toExpr("A", 1))
        assertNull(Fa24Dids.toExpr("A*B", 2))                                            // not a plain 16-bit value
        assertNull(Fa24Dids.toExpr("Signed(A)", 1))
    }

    @Test
    fun a2022WrxVinIsTheVbPlatform() {
        assertEquals(Platform.WRX_VB, VehicleDetector.detect("JF1VBAF67N9800001").platform)
    }

    // ---- mode 22 on the wire ----

    @Test
    fun requestAndReplyFormat() {
        assertArrayEquals(byteArrayOf(0x22, 0x10, 0xA1.toByte(), 0x10, 0xA6.toByte()), Mode22.request(listOf(0x10A1, 0x10A6)))
        val got = Mode22.parse(byteArrayOf(0x62, 0x10, 0xA1.toByte(), 0x7D, 0x10, 0xA6.toByte(), 0x12, 0x34), listOf(0x10A1 to 1, 0x10A6 to 2))!!
        assertArrayEquals(byteArrayOf(0x7D), got[0x10A1])
        assertArrayEquals(byteArrayOf(0x12, 0x34), got[0x10A6])
        assertNull(Mode22.parse(byteArrayOf(0x7F, 0x22, 0x31), listOf(0x10A1 to 1)))
    }

    /** An RH850 that answers on [physical] (0x7A2) and/or functionally (0x7DF -> 0x7E8). */
    private class FakeRh850(val physical: Boolean, val functional: Boolean, val multi: Boolean) : EcuLink {
        override val displayName = "fake rh850"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null
        val lengths = mapOf(0x10A1 to 1, 0x10A6 to 1, 0x10AC to 2)
        var requests = 0
        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)
        fun value(did: Int, i: Int) = (did + i * 3).toByte()
        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            requests++
            val ok = (txId == 0x7A2 && rxId == 0x7AA && physical) || (txId == 0x7DF && rxId == 0x7E8 && functional)
            if (!ok) throw com.raytunes.protocol.IsoTpException("No response from ECU (timeout)")
            val dids = (1 until payload.size step 2).map { (payload.u(it) shl 8) or payload.u(it + 1) }
            if (dids.size > 1 && !multi) return byteArrayOf(0x7F, 0x22, 0x13)
            val out = mutableListOf<Byte>(0x62)
            dids.forEach { d -> out += (d shr 8).toByte(); out += d.toByte(); repeat(lengths.getValue(d)) { out += value(d, it) } }
            return out.toByteArray()
        }
    }

    private val wanted = listOf(0x10A1 to 1, 0x10A6 to 1, 0x10AC to 2)

    private fun check(ecu: FakeRh850, got: Map<Int, ByteArray>) =
        wanted.forEach { (d, n) -> assertArrayEquals(ByteArray(n) { ecu.value(d, it) }, got[d]) }

    @Test
    fun usesThePhysicalAddressWhenItAnswers() = runBlocking {
        val ecu = FakeRh850(physical = true, functional = true, multi = true)
        val reader = Mode22Reader(ecu)
        check(ecu, reader.read(wanted))
        assertEquals("0x7A2", reader.routeName)
        val before = ecu.requests
        reader.read(wanted)
        assertEquals("one request for all three", 1, ecu.requests - before)
    }

    @Test
    fun fallsBackToTheFunctionalAddressOneAtATime() = runBlocking {
        val ecu = FakeRh850(physical = false, functional = true, multi = true)
        val reader = Mode22Reader(ecu)
        check(ecu, reader.read(wanted))
        assertEquals("0x7DF", reader.routeName)
    }

    @Test
    fun anEcuThatRefusesSeveralAtOnceIsAskedOneByOne() = runBlocking {
        val ecu = FakeRh850(physical = true, functional = false, multi = false)
        val reader = Mode22Reader(ecu)
        check(ecu, reader.read(wanted))
        val before = ecu.requests
        check(ecu, reader.read(wanted))
        assertEquals(3, ecu.requests - before)
    }

    @Test
    fun noAnswerAnywhereIsReportedClearly() = runBlocking {
        try {
            Mode22Reader(FakeRh850(physical = false, functional = false, multi = false)).read(wanted)
            org.junit.Assert.fail("should fail")
        } catch (e: Exception) {
            assertTrue(e.message!!.contains("0x7A2"))
        }
    }

    // ---- ROM files ----

    private val layout = RomLayouts.FA24DIT_RH850

    private fun image(seed: Int, calId: String = "LHBKC40M"): ByteArray {
        val rom = Random(seed).nextBytes(0x3F0000)
        rom[0] = 0x55; rom[1] = 0x55; rom[2] = 0xFF.toByte(); rom[3] = 0xFF.toByte()
        // As in real images, the ID runs straight into more text ("LHBKC50My0G...").
        (calId + "y0G").toByteArray(Charsets.US_ASCII).copyInto(rom, 0x18F66)
        rom[0x18F65] = 0
        layout.checksum.fix(rom)
        return rom
    }

    @Test
    fun theLittleEndianChecksumFixesAndValidates() {
        val rom = image(1)
        assertTrue(layout.checksum.isValid(rom))
        var sum = 0
        for (a in 0 until 0x3F0000 step 2) sum += (rom[a].toInt() and 0xFF) or ((rom[a + 1].toInt() and 0xFF) shl 8)
        assertEquals(0x5AA5, sum and 0xFFFF)
        rom[0x200000] = (rom[0x200000] + 1).toByte()
        assertFalse(layout.checksum.isValid(rom))
    }

    @Test
    fun calibrationIdsAreFoundIncludingLowerCaseEndings() {
        assertEquals("LHBKC40M", layout.calId(image(2)))
        assertEquals("LHBP100e", layout.calId(image(3, "LHBP100e")))
    }

    @Test
    fun aFull4MbImageIsViewedWithoutItsBootBlock() {
        val img = image(4)
        val full = ByteArray(0x10000) + img
        assertArrayEquals(img, RomFiles.forViewing(full))
        val other = Random(5).nextBytes(0x400000)                                         // some other 4 MB file
        assertTrue(RomFiles.forViewing(other) === other)
    }

    @Test
    fun anEncryptedImageFromAnotherToolIsRefused() {
        val img = image(7)
        val encrypted = com.raytunes.rom.Ssm4Cipher(com.raytunes.rom.Ssm4Cipher.SuperhA.ENCRYPT_KEY).encrypt(img, 0)
        assertTrue(RomFiles.isOtherToolsEncryptedFile(encrypted))
        assertTrue(RomFiles.forViewing(encrypted) === encrypted)
        val full = ByteArray(0x10000) + encrypted
        assertTrue(RomFiles.isOtherToolsEncryptedFile(full))
        assertTrue(RomFiles.forViewing(full) === full)
        assertNull(layout.calId(encrypted))
    }

    @Test
    fun aFa24ImageIsNeverOfferedForWriting() {
        assertNull(RomFiles.forWrite(image(6)))
    }

    @Test
    fun littleEndianTablesReadAndWriteLowByteFirst() {
        val s = Scaling("u16 le", "rpm", "x/4", "x*4", "0", null, null, "uint16", "little")
        val t = RomTable(TableDef("Rev limit", type = "1D", address = 0x10, scaling = "u16 le"), s)
        val rom = ByteArray(0x20).also { it[0x10] = 0xE0.toByte(); it[0x11] = 0x2E }    // 0x2EE0 = 12000
        assertEquals(3000.0, t.read(rom)[0], 1e-9)
        val change = t.change(doubleArrayOf(3000.0))
        assertArrayEquals(byteArrayOf(0xE0.toByte(), 0x2E), change.bytes)
    }
}
