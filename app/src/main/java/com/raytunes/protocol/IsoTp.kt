package com.raytunes.protocol

import com.raytunes.transport.CanFrame
import com.raytunes.transport.CanTransport
import com.raytunes.transport.u
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import kotlin.math.min

open class IsoTpException(message: String) : Exception(message)

/** Timing breakdown of one ISO-TP request/response exchange, for diagnosing logging latency. */
data class IsoTpTiming(
    val totalMs: Double,
    val txToFirstMs: Double,
    val ffToFcMs: Double,
    val fcToDoneMs: Double,
    val rxFrames: Int,
)

/**
 * ISO-TP (ISO 15765-2): how messages longer than 8 bytes are split across CAN frames.
 * Needed for VIN reads and multi-value requests now, and for ROM read/flash later.
 *
 * [rxStMin] is the STmin byte we put in our Flow Control frame (`30 00 <rxStMin>`): 0 on wired USB
 * (as fast as the ECU can send), or a small value (e.g. 2 ms) on wireless Bluetooth so back-to-back
 * consecutive frames don't overrun the adapter's radio TX buffer.
 */
class IsoTp(private val transport: CanTransport, private val rxStMin: Int = 0) {

    companion object {
        private const val MAX_FC_WAITS = 10

        /** Split [payload] into CAN frames (padded to 8 bytes, like Subaru does). */
        fun segment(id: Int, payload: ByteArray): List<CanFrame> {
            if (payload.size <= 7) {
                return listOf(CanFrame(id, pad(byteArrayOf(payload.size.toByte()) + payload)))
            }
            require(payload.size <= 4095) { "ISO-TP message too long: ${payload.size}" }
            val frames = mutableListOf<CanFrame>()
            val first = byteArrayOf(
                (0x10 or (payload.size shr 8)).toByte(),
                (payload.size and 0xFF).toByte(),
            ) + payload.copyOfRange(0, 6)
            frames += CanFrame(id, first)
            var offset = 6
            var seq = 1
            while (offset < payload.size) {
                val end = min(offset + 7, payload.size)
                frames += CanFrame(id, pad(byteArrayOf((0x20 or seq).toByte()) + payload.copyOfRange(offset, end)))
                offset = end
                seq = (seq + 1) and 0x0F
            }
            return frames
        }

        private fun pad(b: ByteArray): ByteArray = if (b.size >= 8) b else b + ByteArray(8 - b.size)
    }

    @Volatile var lastTiming: IsoTpTiming? = null
        private set

    /** Send a request and wait for the full answer. */
    suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long = 1000): ByteArray {
        val t0 = System.nanoTime()
        transport.clearReceive()
        send(txId, rxId, payload, timeoutMs)
        return receiveInternal(txId, rxId, timeoutMs, t0)
    }

    suspend fun send(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long = 1000) {
        val frames = segment(txId, payload)
        transport.send(frames[0])
        var index = 1
        var waits = 0
        while (index < frames.size) {
            val fc = awaitFrame(rxId, timeoutMs) ?: throw IsoTpException("ECU did not send flow control")
            if (fc.data.size < 3) throw IsoTpException("Bad flow control frame: $fc")
            when (fc.data.u(0)) {
                0x30 -> waits = 0     // clear to send
                0x31 -> {             // ECU says wait; read the next flow control
                    if (++waits > MAX_FC_WAITS) throw IsoTpException("ECU sent too many flow control WAIT frames")
                    continue
                }
                else -> throw IsoTpException("ECU refused the message: $fc")
            }
            val blockSize = fc.data.u(1)
            val stMinMs = separationMs(fc.data.u(2))
            var sentInBlock = 0
            while (index < frames.size && (blockSize == 0 || sentInBlock < blockSize)) {
                if (stMinMs > 0) delay(stMinMs)
                transport.send(frames[index])
                index++
                sentInBlock++
            }
        }
    }

    suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long = 1000): ByteArray =
        receiveInternal(txId, rxId, timeoutMs, System.nanoTime())

    private suspend fun receiveInternal(txId: Int, rxId: Int, timeoutMs: Long, t0: Long): ByteArray {
        val first = awaitFrame(rxId, timeoutMs) ?: throw IsoTpException("No response from ECU (timeout)")
        val tFirst = System.nanoTime()
        return when (first.data.u(0) and 0xF0) {
            0x00 -> {
                val len = first.data.u(0) and 0x0F
                if (len == 0 || 1 + len > first.data.size) throw IsoTpException("Bad single frame from ECU: $first")
                val totalMs = (tFirst - t0) / 1e6
                lastTiming = IsoTpTiming(totalMs = totalMs, txToFirstMs = totalMs, ffToFcMs = 0.0, fcToDoneMs = 0.0, rxFrames = 1)
                first.data.copyOfRange(1, 1 + len)
            }
            0x10 -> {
                if (first.data.size < 2) throw IsoTpException("Bad first frame from ECU: $first")
                val len = ((first.data.u(0) and 0x0F) shl 8) or first.data.u(1)
                if (len < 8) throw IsoTpException("Bad first frame length ($len) from ECU: $first")
                val out = ByteArrayOutputStream()
                out.write(first.data, 2, min(6, first.data.size - 2))
                // Flow control: "send everything" with configured STmin (0 on USB, small spacing on BT).
                transport.send(CanFrame(txId, byteArrayOf(0x30, 0, rxStMin.toByte(), 0, 0, 0, 0, 0)))
                val tFc = System.nanoTime()
                var expectedSeq = 1
                var rxFrames = 1
                while (out.size() < len) {
                    val cf = awaitFrame(rxId, timeoutMs) ?: throw IsoTpException("ECU stopped mid-message")
                    val b0 = cf.data.u(0)
                    if ((b0 and 0xF0) != 0x20) continue
                    if (cf.data.size < 2) throw IsoTpException("Bad consecutive frame from ECU: $cf")
                    if ((b0 and 0x0F) != expectedSeq) throw IsoTpException("Frames arrived out of order")
                    expectedSeq = (expectedSeq + 1) and 0x0F
                    rxFrames++
                    out.write(cf.data, 1, cf.data.size - 1)
                }
                val tDone = System.nanoTime()
                lastTiming = IsoTpTiming(
                    totalMs = (tDone - t0) / 1e6,
                    txToFirstMs = (tFirst - t0) / 1e6,
                    ffToFcMs = (tFc - tFirst) / 1e6,
                    fcToDoneMs = (tDone - tFc) / 1e6,
                    rxFrames = rxFrames,
                )
                out.toByteArray().copyOf(len)
            }
            else -> throw IsoTpException("Unexpected frame from ECU: $first")
        }
    }

    private suspend fun awaitFrame(id: Int, timeoutMs: Long): CanFrame? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            val frame = transport.receive(remaining) ?: return null
            if (frame.id == id && frame.data.isNotEmpty()) return frame
        }
    }

    private fun separationMs(raw: Int): Long = when (raw) {
        0 -> 0L
        in 1..0x7F -> raw.toLong()
        in 0xF1..0xF9 -> 1L
        else -> 127L
    }
}
