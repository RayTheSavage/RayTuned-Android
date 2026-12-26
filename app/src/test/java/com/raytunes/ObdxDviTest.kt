package com.raytunes

import com.raytunes.transport.ElmIo
import com.raytunes.transport.ObdxDviTransport
import com.raytunes.transport.toHex
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The OBDX Pro DVI framing, pinned against the known-good byte sequences from the working gocan OBDX
 * adapter (github.com/roffe/gocan, pkg/dvi). If the VX ever disagrees on the wire, it's the VX that
 * differs from the VT/Wi-Fi reference, not these numbers.
 */
class ObdxDviTest {

    private fun frameHex(command: Int, data: ByteArray): String =
        ObdxDviTransport.encode(command, data).toHex("")

    @Test fun checksum_is_ones_complement_of_sum() {
        // 0x31 0x02 0x01 0x02 -> sum 0x36 -> ~ = 0xC9
        assertEquals(0xC9, ObdxDviTransport.checksum(0x31, byteArrayOf(0x01, 0x02)))
        // 0x25 (reset, no data) -> sum 0x25 -> ~ = 0xDA
        assertEquals(0xDA, ObdxDviTransport.checksum(0x25, ByteArray(0)))
    }

    @Test fun init_frames_match_reference() {
        assertEquals("31020102C9", frameHex(0x31, byteArrayOf(0x01, 0x02))) // HS-CAN
        assertEquals("34021506AE", frameHex(0x34, byteArrayOf(0x15, 0x06))) // 500 kbit
        assertEquals("34020F00BA", frameHex(0x34, byteArrayOf(0x0F, 0x00))) // no TX auto-format
        assertEquals("34020B00BE", frameHex(0x34, byteArrayOf(0x0B, 0x00))) // no RX auto-process
        assertEquals("34020E00BB", frameHex(0x34, byteArrayOf(0x0E, 0x00))) // no padding
        assertEquals("24020100D8", frameHex(0x24, byteArrayOf(0x01, 0x00))) // no write-response
        assertEquals("31020201C9", frameHex(0x31, byteArrayOf(0x02, 0x01))) // enable networking
        assertEquals("31020200CA", frameHex(0x31, byteArrayOf(0x02, 0x00))) // disable networking
        assertEquals("2500DA", frameHex(0x25, ByteArray(0)))                 // reset
    }

    @Test fun send_can_frame_is_big_endian_id_then_payload() {
        // OBD 01 00 to 0x7E0, ISO-TP single frame padded to 8 bytes -> 12 data bytes (4 id + 8 payload).
        val id = 0x7E0
        val payload = byteArrayOf(0x02, 0x01, 0x00, 0, 0, 0, 0, 0)
        val data = byteArrayOf(
            (id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte(),
        ) + payload
        val wire = frameHex(0x10, data)
        assertEquals("100C000007E00201000000000000F9", wire)
    }

    @Test fun filter_frame_for_7e8_matches_reference() {
        // gocan's filter literal for id 0x7E8 in slot 0, checksum 0xC4.
        assertEquals(
            "34110000000001000007E8000007FF00000000C4",
            ObdxDviTransport.filterFrame(0, 0x7E8).toHex(""),
        )
    }

    // ---- end-to-end receive path over a fake byte pipe --------------------------------

    /** A fake adapter: records writes, answers the 0x22 firmware/model probe so open() succeeds, and lets
     *  the test feed raw DVI bytes as if the adapter pushed them. */
    private class FakeVx : ElmIo {
        private val incoming = ConcurrentLinkedQueue<Byte>()
        fun feed(bytes: ByteArray) = bytes.forEach { incoming.add(it) }
        override fun write(bytes: ByteArray) {
            // Any 0x22 info request gets a valid DVI frame back, so the liveness probe passes.
            if (bytes.isNotEmpty() && (bytes[0].toInt() and 0xFF) == 0x22) {
                feed(ObdxDviTransport.encode(0x22, byteArrayOf(0x01)))
            }
        }
        override fun read(buf: ByteArray, timeoutMs: Int): Int {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (incoming.isNotEmpty()) {
                    var i = 0
                    while (i < buf.size) buf[i] = (incoming.poll() ?: break).also { i++ }
                    return i
                }
                Thread.sleep(1)
            }
            return 0
        }
        override fun close() {}
    }

    /** A received 0x08 frame is decoded to the right id + payload, and an id outside the accept list is
     *  dropped at the source (proves the software filter that guards against a non-working hardware filter). */
    @Test fun receive_decodes_accepted_frame_and_drops_the_rest() = runBlocking {
        val fake = FakeVx()
        val t = ObdxDviTransport.forTest(listOf(0x7E8)) { fake }
        t.open(500_000) // runs the real handshake; fake answers the probe

        val payload = byteArrayOf(0x06, 0x41, 0x00, 0x11, 0x22, 0x33, 0x44)
        // id 0x799 is not in the accept list -> must be dropped; 0x7E8 is -> must come through.
        fake.feed(ObdxDviTransport.encode(0x08, byteArrayOf(0, 0, 0x07, 0x99.toByte()) + payload))
        fake.feed(ObdxDviTransport.encode(0x08, byteArrayOf(0, 0, 0x07, 0xE8.toByte()) + payload))

        val frame = t.receive(1000)
        assertEquals(0x7E8, frame?.id)
        assertArrayEquals(payload, frame?.data)
        // Nothing else is queued — the 0x799 frame was filtered out, not just reordered.
        assertNull(t.receive(200))
        t.close()
    }

    /** Periodic 0x770..0x77F frames route ONLY to receivePeriodic(), never polluting IsoTp's receive() channel. */
    @Test fun periodic_771_routes_only_to_periodic_channel() = runBlocking {
        val fake = FakeVx()
        val t = ObdxDviTransport.forTest(listOf(0x7E8)) { fake }
        t.open(500_000)

        val periodicPayload0 = byteArrayOf(0x00, 0x12, 0x34, 0, 0, 0, 0, 0)
        val periodicPayload1 = byteArrayOf(0x01, 0x56, 0x78, 0, 0, 0, 0, 0)
        val diagPayload = byteArrayOf(0x01, 0x6A, 0, 0, 0, 0, 0, 0)
        fake.feed(ObdxDviTransport.encode(0x08, byteArrayOf(0, 0, 0x07, 0x71) + periodicPayload0))
        fake.feed(ObdxDviTransport.encode(0x08, byteArrayOf(0, 0, 0x07, 0x72) + periodicPayload1))
        fake.feed(ObdxDviTransport.encode(0x08, byteArrayOf(0, 0, 0x07, 0xE8.toByte()) + diagPayload))

        val diag = t.receive(500)
        assertEquals(0x7E8, diag?.id)
        assertArrayEquals(diagPayload, diag?.data)

        val p0 = t.receivePeriodic(500)
        assertEquals(0x771, p0?.id)
        assertArrayEquals(periodicPayload0, p0?.data)

        val p1 = t.receivePeriodic(500)
        assertEquals(0x772, p1?.id)
        assertArrayEquals(periodicPayload1, p1?.data)
        t.close()
    }

    /** The ELM 'OK\r\n>' acks from the ATAR/DXDP1 switch sit ahead of the first binary reply. Their bytes
     *  (e.g. 'O'=0x4F, 'K'=0x4B, 'T'=0x54) must NOT be read as a frame length and stall the parser — this
     *  is the exact on-car capture that was blocking DVI detection. The real CAN frame behind them delivers. */
    @Test fun ascii_switch_acks_do_not_stall_the_parser() = runBlocking {
        val fake = FakeVx()
        val t = ObdxDviTransport.forTest(listOf(0x7E8)) { fake }
        t.open(500_000)

        // "E0\r\nOK\r\n>" then "OK\r\n>" twice — the ATE0/ATAR/DXDP1 text acks, verbatim from the trace.
        val asciiAcks = "E0\r\nOK\r\n>OK\r\n>OK\r\n>".toByteArray(Charsets.US_ASCII)
        val payload = byteArrayOf(0x06, 0x41, 0x00, 0x11, 0x22, 0x33, 0x44)
        fake.feed(asciiAcks)
        fake.feed(ObdxDviTransport.encode(0x08, byteArrayOf(0, 0, 0x07, 0xE8.toByte()) + payload))

        val frame = t.receive(1000)
        assertEquals(0x7E8, frame?.id)
        assertArrayEquals(payload, frame?.data)
        t.close()
    }

    /** A stray byte before a good frame doesn't lose it: the parser resyncs on the checksum. */
    @Test fun receive_resyncs_past_a_stray_byte() = runBlocking {
        val fake = FakeVx()
        val t = ObdxDviTransport.forTest(listOf(0x7E8)) { fake }
        t.open(500_000)

        val good = ObdxDviTransport.encode(0x08, byteArrayOf(0, 0, 0x07, 0xE8.toByte(), 0x01, 0x02))
        // One junk byte, then two copies so there are always enough bytes to resync and land on a frame.
        fake.feed(byteArrayOf(0xFF.toByte()) + good + good)

        val frame = t.receive(1000)
        assertEquals(0x7E8, frame?.id)
        assertArrayEquals(byteArrayOf(0x01, 0x02), frame?.data)
        t.close()
    }
}
