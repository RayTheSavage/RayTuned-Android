package com.raytunes.sim

import com.raytunes.protocol.IsoTp
import com.raytunes.transport.CanFrame
import com.raytunes.transport.CanTransport
import com.raytunes.transport.u
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * A pretend cable with a pretend WRX ECU on the other end.
 * Lets you use and test the whole app without a car or a cable.
 */
class SimulatedTransport(private val ecu: SimulatedEcu = SimulatedEcu()) : CanTransport {
    override val displayName = "Simulator"
    override var trafficListener: ((String) -> Unit)? = null

    private val rx = Channel<CanFrame>(Channel.UNLIMITED)
    private var queuedConsecutive: List<CanFrame> = emptyList()
    private var isOpen = false

    override suspend fun open(bitrate: Int) {
        isOpen = true
        trafficListener?.invoke("SIM opened at $bitrate bps")
    }

    override suspend fun close() {
        isOpen = false
        clearReceive()
    }

    override fun clearReceive() {
        while (rx.tryReceive().isSuccess) { /* drain */ }
    }

    override suspend fun receive(timeoutMs: Long): CanFrame? {
        val frame = withTimeoutOrNull(timeoutMs) { rx.receive() }
        if (frame != null) trafficListener?.invoke("RX  $frame")
        return frame
    }

    private companion object {
        /** About how long a real ECU takes to answer a request; gives a realistic ~20 samples/sec. */
        const val ECU_ANSWER_MS = 8L
    }

    /** The last request was a ROM block read (0xA0). */
    private var romReading = false
    private var incoming: ByteArray? = null
    private var incomingLength = 0

    private suspend fun answer(request: ByteArray) {
        val frames = IsoTp.segment(SimulatedEcu.RESPONSE_ID, ecu.handle(request))
        rx.send(frames.first())
        queuedConsecutive = frames.drop(1)
    }

    override suspend fun send(frame: CanFrame) {
        if (!isOpen) throw IOException("Simulator is not open")
        trafficListener?.invoke("TX  $frame")
        if (frame.id != SimulatedEcu.REQUEST_ID || frame.data.isEmpty()) return
        // A real bus round trip takes a moment. Skipped only while reading the ROM (the A0 request
        // and the flow control for its answer), so a practice ROM backup doesn't take minutes.
        // Live data keeps the delay, so the simulator samples at a realistic rate.
        val pci = frame.data.u(0) and 0xF0
        if (pci == 0x00) romReading = frame.data.size > 1 && frame.data.u(1) == 0xA0
        if (!romReading) delay(if (pci == 0x00) ECU_ANSWER_MS else 1)
        when (frame.data.u(0) and 0xF0) {
            0x00 -> { // single-frame request
                val len = frame.data.u(0) and 0x0F
                answer(frame.data.copyOfRange(1, 1 + len))
            }
            0x10 -> { // first frame of a long request: say "go ahead" and collect the rest
                incomingLength = ((frame.data.u(0) and 0x0F) shl 8) or frame.data.u(1)
                incoming = frame.data.copyOfRange(2, frame.data.size)
                rx.send(CanFrame(SimulatedEcu.RESPONSE_ID, byteArrayOf(0x30, 0x00, 0x00, 0, 0, 0, 0, 0)))
            }
            0x20 -> { // consecutive frame
                val part = incoming ?: return
                val all = part + frame.data.copyOfRange(1, frame.data.size)
                if (all.size >= incomingLength) {
                    incoming = null
                    answer(all.copyOf(incomingLength))
                } else {
                    incoming = all
                }
            }
            0x30 -> { // flow control from the app: send the rest of a long answer
                queuedConsecutive.forEach { rx.send(it) }
                queuedConsecutive = emptyList()
            }
        }
    }
}
