package com.raytunes.transport

import com.raytunes.SubUdsTest
import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.IsoTpException
import com.raytunes.protocol.SubUds
import com.raytunes.protocol.SubUdsReader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * SUBUDS over a Bluetooth ELM327: long defines sent frame by frame (plain ELM) or with STPX (STN chip),
 * reads kept to one frame. The adapter is simulated, printing frames the way an ELM327 does with
 * headers on; behind it is the same fake UDS ECU the protocol tests use.
 */
class ElmSubUdsTest {

    /**
     * A simulated ELM327 / STN adapter. With auto-formatting on it only accepts single-frame requests
     * (like a real ELM: anything longer answers "?"). With it off it passes raw frames to the ECU and
     * plays the ECU's side of ISO-TP: flow control after a first frame (and after every [blockSize]
     * consecutive frames), then the answer.
     */
    private class FakeElm(val ecu: SubUdsTest.FakeUdsEcu, val stn: Boolean, val blockSize: Int = 0) : ElmIo {
        private val out = StringBuilder()
        private var caf = true
        private var responses = true
        var stpxSent = 0
        var rawFramesSent = 0
        var multiFrameAutoRequests = 0
        private var rxBuf: java.io.ByteArrayOutputStream? = null
        private var rxLen = 0
        private var cfsSinceFc = 0
        var protocolError: String? = null

        override fun write(bytes: ByteArray) {
            val line = String(bytes, Charsets.US_ASCII).trim()
            val reply = handle(line)
            out.append(reply).append("\r\r>")
        }

        override fun read(buf: ByteArray, timeoutMs: Int): Int {
            if (out.isEmpty()) return 0
            val n = minOf(buf.size, out.length)
            for (i in 0 until n) buf[i] = out[i].code.toByte()
            out.delete(0, n)
            return n
        }

        override fun close() {}

        private fun frameLine(data: ByteArray) = "7E8" + data.copyOf(8).toHex("")

        /** How the ELM prints a whole ECU answer with auto-formatting on (it sends flow control itself). */
        private fun printMessage(msg: ByteArray): String =
            com.raytunes.protocol.IsoTp.segment(0x7E8, msg).joinToString("\r") { frameLine(it.data) }

        private fun ecuAnswer(req: ByteArray): ByteArray = runBlocking { ecu.request(0x7E0, 0x7E8, req, 1000) }

        private fun handle(line: String): String {
            val up = line.uppercase()
            when {
                up == "ATZ" || up == "ATI" -> return "ELM327 v1.5"
                up == "ATCAF0" -> { caf = false; return "OK" }
                up == "ATCAF1" -> { caf = true; return "OK" }
                up == "ATR0" -> { responses = false; return "OK" }
                up == "ATR1" -> { responses = true; return "OK" }
                up.startsWith("AT") -> return "OK"
                up == "STI" -> return if (stn) "STN2120 v5.6.19" else "?"
                up.startsWith("STPX") -> {
                    if (!stn) return "?"
                    stpxSent++
                    val hex = Regex("D:([0-9A-F]+)").find(up)!!.groupValues[1]
                    return printMessage(ecuAnswer(hexBytes(hex)))
                }
            }
            val data = hexBytes(up)
            if (caf) {
                if (data.size > 7) return "?"
                return printMessage(ecuAnswer(data))
            }
            // Auto-formatting off: one raw CAN frame, ISO-TP byte included.
            rawFramesSent++
            when (data[0].toInt() and 0xF0) {
                0x10 -> {
                    rxLen = ((data[0].toInt() and 0x0F) shl 8) or (data[1].toInt() and 0xFF)
                    rxBuf = java.io.ByteArrayOutputStream().apply { write(data, 2, 6) }
                    cfsSinceFc = 0
                    multiFrameAutoRequests++
                    return if (responses) frameLine(byteArrayOf(0x30, blockSize.toByte(), 0)) else ""
                }
                0x20 -> {
                    val b = rxBuf ?: run { protocolError = "consecutive frame without first frame"; return "" }
                    if (blockSize != 0 && cfsSinceFc == blockSize) protocolError = "frame sent before flow control"
                    b.write(data, 1, 7)
                    cfsSinceFc++
                    if (b.size() >= rxLen) {
                        rxBuf = null
                        val answer = ecuAnswer(b.toByteArray().copyOf(rxLen))
                        // Without auto-formatting only the first frame of the answer gets printed.
                        return if (responses) frameLine(com.raytunes.protocol.IsoTp.segment(0x7E8, answer)[0].data) else ""
                    }
                    if (blockSize != 0 && cfsSinceFc == blockSize) {
                        cfsSinceFc = 0
                        return if (responses) frameLine(byteArrayOf(0x30, blockSize.toByte(), 0)) else ""
                    }
                    return ""
                }
                else -> { protocolError = "unexpected raw frame ${data.toHex()}"; return "" }
            }
        }

        private fun hexBytes(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun link(io: ElmIo) = Elm327Link("fake elm", canWriteTunes = false, canReadRom = true, wired = false) { io }

    /** Enough values that a raw-CAN cable would use many identifiers; spread over the RAM. */
    private val needs = listOf(SubUds.Need("rpm", 0xFFF8CD54, 2), SubUds.Need("ect", 0xFFF8CD65, 1)) +
        (0 until 60).map { SubUds.Need("v$it", 0xFFF88000L + it * 37, if (it % 3 == 0) 2 else 1) }

    private fun readThrough(elm: FakeElm): Map<String, ByteArray> = runBlocking {
        val l = link(elm)
        l.open()
        assertTrue(l.singleFrameReadsOnly)
        val reader = SubUdsReader(EcuClient(l), maxDids = 3)
        reader.read(needs)
        reader.read(needs) // second sample: no redefine, one single-frame read
    }

    @Test
    fun aPlainElmSendsTheDefinesFrameByFrameAndReadsInOneFrame() {
        val ecu = SubUdsTest.FakeUdsEcu()
        val elm = FakeElm(ecu, stn = false)
        val got = readThrough(elm)
        assertEquals(null, elm.protocolError)
        needs.forEach { n -> assertArrayEquals(n.key, ecu.expected(n.address, n.length), got[n.key]) }
        assertTrue("defines went out as raw frames", elm.multiFrameAutoRequests in 1..3)
        assertEquals(0, elm.stpxSent)
        assertTrue("the read stayed one frame", ecu.maxRequestSeen > 7) // only the defines were long
    }

    @Test
    fun anStnChipUsesStpx() {
        val ecu = SubUdsTest.FakeUdsEcu()
        val elm = FakeElm(ecu, stn = true)
        val got = readThrough(elm)
        needs.forEach { n -> assertArrayEquals(n.key, ecu.expected(n.address, n.length), got[n.key]) }
        assertTrue(elm.stpxSent in 1..3)
        assertEquals(0, elm.rawFramesSent)
    }

    @Test
    fun flowControlBlockSizesAreFollowed() {
        val ecu = SubUdsTest.FakeUdsEcu()
        val elm = FakeElm(ecu, stn = false, blockSize = 2)
        val got = readThrough(elm)
        assertEquals(null, elm.protocolError)
        needs.forEach { n -> assertArrayEquals(n.key, ecu.expected(n.address, n.length), got[n.key]) }
    }

    @Test
    fun theReadsFitThreeIdentifiers() {
        val plan = SubUds.plan(needs, maxDids = 3)
        assertTrue(plan.dids.size <= 3)
        assertTrue(SubUds.readRequest(plan.dids).size <= 7)
    }

    @Test
    fun elmLinkNeverAllowsTuneWrites() {
        val io = object : ElmIo {
            override fun write(bytes: ByteArray) {}
            override fun read(buf: ByteArray, timeoutMs: Int) = 0
            override fun close() {}
        }
        assertFalse(Elm327Link.over(io, "OBDX Pro VX", canWriteTunes = true, canReadRom = true, wired = true).canWriteTunes)
    }

    @Test
    fun reassembleRejectsOutOfOrderConsecutiveFrames() = runBlocking {
        val out = StringBuilder()
        val io = object : ElmIo {
            override fun write(bytes: ByteArray) {
                val cmd = String(bytes, Charsets.US_ASCII).trim().uppercase()
                val reply = when {
                    cmd == "ATZ" || cmd == "ATI" -> "ELM327 v1.5"
                    cmd == "STI" -> "?"
                    cmd.startsWith("AT") -> "OK"
                    else -> "7E810144902014A4631\r7E82256413141363047\r7E8213953494D303031"
                }
                out.append(reply).append("\r\r>")
            }
            override fun read(buf: ByteArray, timeoutMs: Int): Int {
                if (out.isEmpty()) return 0
                val n = minOf(buf.size, out.length)
                for (i in 0 until n) buf[i] = out[i].code.toByte()
                out.delete(0, n)
                return n
            }
            override fun close() {}
        }
        val elm = link(io)
        elm.open()
        try {
            elm.request(0x7E0, 0x7E8, byteArrayOf(0x09, 0x02), 500)
            fail("expected IsoTpException on out-of-order CF")
        } catch (e: IsoTpException) {
            assertTrue(e.message!!.contains("out of order", ignoreCase = true))
        }
    }
}
