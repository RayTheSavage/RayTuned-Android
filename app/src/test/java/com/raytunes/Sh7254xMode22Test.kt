package com.raytunes

import com.raytunes.params.Fa24Dids
import com.raytunes.params.ParamSource
import com.raytunes.session.EcuSession
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Per Jengacat: the 2015-2021 SH7254x also answers UDS mode 22, on its usual engine address
 * (0x7E0/0x7E8) — it has no separate gateway, unlike the 2022+ RH850. Only the values the logger
 * file marks as the public Subaru DID list are offered there (see [Fa24Dids.paramsGeneric]).
 */
class Sh7254xMode22Test {

    /** A 2015-2018 WRX: normal OBD-II, SSM init, and mode-22 answers all on 0x7E0/0x7E8. */
    private class FakeSh7254x : EcuLink {
        override val displayName = "fake sh7254x"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null
        val ram = mapOf(0x10A1 to byteArrayOf(125.toByte()))        // Mass Airflow Sensor Voltage: 2.5 V
        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)
        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            if (txId != 0x7E0 || rxId != 0x7E8) throw com.raytunes.protocol.IsoTpException("No response from ECU (timeout)")
            return when (payload.u(0)) {
                0x01 -> if (payload.size == 2 && payload.u(1) == 0x00) byteArrayOf(0x41, 0x00, 0x80.toByte(), 0, 0, 0) else byteArrayOf(0x7F, 0x01, 0x12)
                0x09 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1VA1A60F9SIM001".toByteArray(Charsets.US_ASCII)   // 2015 WRX
                0xBF -> byteArrayOf(0xFF.toByte(), 0xA2.toByte(), 0x10, 0x11, 0x53, 0x49, 0x4D, 0x30, 0x31) + ByteArray(8) { 0xFF.toByte() }
                0x22 -> {
                    val out = mutableListOf<Byte>(0x62)
                    for (i in 1 until payload.size step 2) {
                        val did = (payload.u(i) shl 8) or payload.u(i + 1)
                        val data = ram[did] ?: return byteArrayOf(0x7F, 0x22, 0x31)
                        out += payload[i]; out += payload[i + 1]; out += data.toList()
                    }
                    out.toByteArray()
                }
                else -> byteArrayOf(0x7F, payload.u(0).toByte(), 0x11)
            }
        }
    }

    private val defs = Fa24Dids.parse(
        File("src/main/assets/FA24DIT_LHBKC40M_Torque.csv").readText(),
        File("src/main/assets/FA24DIT_LHBKC40M_DIDs.csv").readText(),
    )

    @Test
    fun a2015WrxIsOfferedOnlyTheGenericSubsetAndReadsItOnTheUsualAddress() = runBlocking {
        val session = EcuSession(FakeSh7254x())
        session.fa24Dids = defs
        session.connect()

        val mode22 = session.availableParams().filter { it.source is ParamSource.Did }
        assertEquals(15, mode22.size)
        assertTrue(mode22.all { it.group == "Subaru mode 22" })

        val maf = mode22.first { it.name == "Mass Airflow Sensor Voltage" }
        val values = session.sample(listOf(maf))
        assertEquals(2.5, values.getValue(maf.id), 1e-9)
        assertEquals("0x7E0", session.mode22Route)
    }
}
