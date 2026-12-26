package com.raytunes

import com.raytunes.params.ParamSource
import com.raytunes.params.SubUdsDefinitions
import com.raytunes.session.EcuSession
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A whole 2022+ connection, simulated: OBD-II on 0x7E0, no SSM at all, UDS only on 0x7A2 -> 0x7AA (as
 * the overview describes the RH850). The app must identify the ECU with 22 F182 there, offer its SUBUDS
 * values, and read them from RH850 RAM through that address, low byte first.
 */
class Rh850SubUdsTest {

    private class Fake2022Wrx(val ecuId: String, val calId: String = "LHBKC40M") : EcuLink {
        override val displayName = "fake 2022 wrx"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null
        val ram = HashMap<Long, Byte>()
        private var extended = false
        private val defs = LinkedHashMap<Int, List<Pair<Long, Int>>>()
        var udsOn7E0 = 0
        var ssmOn7E0 = 0
        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)
        private fun neg(sid: Int, nrc: Int) = byteArrayOf(0x7F, sid.toByte(), nrc.toByte())
        private fun inRam(a: Long) = a in 0xFEBF0000L..0xFEBFFFFEL || a in 0xFEDF0000L..0xFEDFFFFEL || a in 0xFEEE0000L..0xFEF1FFFEL

        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            if (txId == 0x7E0 || txId == 0x7DF) {
                return when (payload.u(0)) {
                    0x01 -> if (payload.size == 2 && payload.u(1) == 0x00) byteArrayOf(0x41, 0x00, 0x18, 0, 0, 0) else neg(0x01, 0x12)
                    0x09 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1VBAF67N9800001".toByteArray(Charsets.US_ASCII)
                    0xBF, 0xA0, 0xA8 -> { ssmOn7E0++; throw com.raytunes.protocol.IsoTpException("No response from ECU (timeout)") } // no SSM
                    else -> { udsOn7E0++; neg(payload.u(0), 0x11) }                                             // OBD only here
                }
            }
            if (txId != 0x7A2 || rxId != 0x7AA) throw com.raytunes.protocol.IsoTpException("No response from ECU (timeout)")
            return when (payload.u(0)) {
                0x10 -> { extended = payload.u(1) == 0x03; if (!extended) defs.clear(); byteArrayOf(0x50, payload[1]) }
                0x2C -> when {
                    !extended -> neg(0x2C, 0x7F)
                    payload.u(1) == 0x03 -> { defs.clear(); byteArrayOf(0x6C, 0x03) }
                    else -> {
                        val did = (payload.u(2) shl 8) or payload.u(3)
                        val ranges = (5 until payload.size step 5).map { i ->
                            ((payload.u(i).toLong() shl 24) or (payload.u(i + 1).toLong() shl 16) or (payload.u(i + 2).toLong() shl 8) or payload.u(i + 3).toLong()) to payload.u(i + 4)
                        }
                        if (ranges.any { (a, n) -> !inRam(a) || !inRam(a + n - 1) }) neg(0x2C, 0x31)
                        else { defs[did] = ranges; byteArrayOf(0x6C, 0x02, payload[2], payload[3]) }
                    }
                }
                0x22 -> {
                    if (payload.size == 3 && payload.u(1) == 0xF1 && payload.u(2) == 0x82) {
                        byteArrayOf(0x62, 0xF1.toByte(), 0x82.toByte()) + ecuId.chunked(2).map { it.toInt(16).toByte() }
                    } else if (payload.size == 3 && payload.u(1) == 0xF1 && payload.u(2) == 0x94) {
                        byteArrayOf(0x62, 0xF1.toByte(), 0x94.toByte()) + calId.toByteArray(Charsets.US_ASCII).toList()
                    } else {
                        val out = mutableListOf<Byte>(0x62)
                        for (i in 1 until payload.size step 2) {
                            val did = (payload.u(i) shl 8) or payload.u(i + 1)
                            val r = defs[did] ?: return neg(0x22, 0x31)
                            out += payload[i]; out += payload[i + 1]
                            r.forEach { (a, n) -> for (k in 0 until n) out += ram[a + k] ?: 0 }
                        }
                        out.toByteArray()
                    }
                }
                else -> neg(payload.u(0), 0x11)
            }
        }
    }

    private val defs = File("src/main/assets/DIT_Logger_SUBUDS.xml").inputStream().use(SubUdsDefinitions::parse)

    @Test
    fun a2022WrxIsIdentifiedOverUdsAndItsRamValuesAreRead() = runBlocking {
        val car = Fake2022Wrx("E52CA07007")
        val session = EcuSession(car)
        session.subUdsDefinitions = defs
        val info = session.connect()
        assertNull("no SSM on a 2022+", info.romId)
        assertEquals("E52CA07007", info.udsEcuId)
        assertEquals("LHBKC40M", info.calId)

        val ram = session.availableParams().filter { it.source is ParamSource.SubUds }
        assertTrue("SUBUDS values offered: ${ram.size}", ram.size > 50)

        // Put known values in RAM: the MAF voltage byte (x 0.02) and a 2-byte little-endian rpm (x 0.25).
        val maf = ram.first { it.name == "Mass Airflow Sensor Voltage" }
        car.ram[(maf.source as ParamSource.SubUds).address] = 125.toByte()                 // 2.5 V
        val le = defs.first { d -> d.littleEndian && d.expr == "x*0.25" && "E52CA07007" in d.addresses }
        val rpm = ram.first { it.id == "subuds_${le.id}" }
        val a = (rpm.source as ParamSource.SubUds).address
        car.ram[a] = 0xE0.toByte(); car.ram[a + 1] = 0x2E                                  // 0x2EE0 -> 3000

        val values = session.sample(listOf(maf, rpm))
        assertEquals(2.5, values.getValue(maf.id), 1e-9)
        assertEquals(3000.0, values.getValue(rpm.id), 1e-9)
        assertEquals("nothing UDS went to the OBD-only address", 0, car.udsOn7E0)
        assertEquals("no SSM sent to 2022+ VB", 0, car.ssmOn7E0)
    }
}
