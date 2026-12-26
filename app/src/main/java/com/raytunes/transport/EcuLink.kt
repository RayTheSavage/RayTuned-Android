package com.raytunes.transport

import com.raytunes.protocol.IsoTp
import com.raytunes.protocol.IsoTpTiming

/**
 * A request/response connection to the ECU. Two kinds exist:
 *
 *  - [CanLink]: a cable that gives raw CAN access (USB CAN adapter, RayTuned ESP32 adapter,
 *    Tactrix OpenPort, simulator). RayTuned does all the protocol work itself, so these can be trusted
 *    for writing tunes later.
 *  - Elm327Link: a Bluetooth OBD adapter. The adapter does the protocol work and the
 *    radio link can drop at any moment, so it is for logging and codes ONLY.
 */
interface EcuLink {
    val displayName: String

    /** A cable, not Bluetooth. Writing a tune is only ever allowed on a wired link. */
    val wired: Boolean

    /**
     * May this link read the ROM? A read is non-destructive — a dropped read just fails and is retried —
     * so it's allowed on any reliable link: every wired cable, and a trusted Bluetooth adapter (the
     * OBDX Pro VX). Defaults to [wired]; a plain Bluetooth ELM327 clone leaves it false.
     */
    val canReadRom: Boolean get() = wired

    /** False = never allow writing a tune over this connection. Writing stays wired-only (never Bluetooth). */
    val canWriteTunes: Boolean

    /**
     * True when long requests are costly here (an ELM327 sends them a CAN frame per command): SUBUDS
     * then keeps every read to one frame (at most 3 identifiers). Raw-CAN cables send them in one go.
     */
    val singleFrameReadsOnly: Boolean get() = false

    /** Timing breakdown of the most recent ISO-TP exchange, when the link does ISO-TP itself. */
    val lastTiming: IsoTpTiming? get() = null

    /**
     * Pull the next raw CAN frame matching [rxId] within [timeoutMs], if this link gives raw CAN
     * access (used by the read-only UDS 0x2A periodic-streaming probe). Returns null otherwise.
     */
    suspend fun receiveRawFrame(rxId: Int, timeoutMs: Long): CanFrame? = null

    /** Temporarily enable/disable pass-all CAN sniffing (separate from ISO-TP's normal receive path). */
    suspend fun setSniffAll(enabled: Boolean) {}

    /** Next frame seen while [setSniffAll] is enabled, or null on timeout. */
    suspend fun receiveSniffedFrame(timeoutMs: Long): CanFrame? = null

    /** True when this link has a dedicated raw receive channel for UDS 0x2A periodic frames (0x771). */
    val supportsPeriodicStream: Boolean get() = false

    /** Next UDS 0x2A periodic CAN frame (0x771), or null on timeout. */
    suspend fun receivePeriodicFrame(timeoutMs: Long): CanFrame? = null

    /** Drain buffered periodic frames before starting a fresh 0x2A stream. */
    fun clearPeriodicFrames() {}

    var trafficListener: ((String) -> Unit)?

    suspend fun open()
    suspend fun close()

    /** Send [payload] to [txId] and return the full answer from [rxId]. */
    suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray

    /** Wait for a follow-up answer after "response pending" (no new request sent). */
    suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long): ByteArray

    /**
     * Send a short message and expect no answer, even while another request is still waiting for its
     * answer: used for the TesterPresent keep-alive (3E 80) during a long erase. Links that can't do
     * this do nothing.
     */
    suspend fun sendUnacknowledged(txId: Int, rxId: Int, payload: ByteArray) {}
}

/**
 * Any raw-CAN adapter, with ISO-TP done by RayTuned. [wired] is false for the RayTuned adapter
 * over Bluetooth: no ROM reads or writes there (its firmware also refuses them).
 */
class CanLink(val transport: CanTransport, override val wired: Boolean = true) : EcuLink {
    override val canWriteTunes: Boolean get() = wired
    // Zero inter-frame delay (STmin = 0) on both USB and Bluetooth DVI now that Bluetooth uses a
    // dedicated zero-sleep blocking reader thread; HitachiBootloaderReader steps down block sizes
    // automatically if a wireless burst ever drops.
    private val isoTp = IsoTp(transport, rxStMin = 0)

    override val displayName: String get() = transport.displayName
    override val lastTiming: IsoTpTiming? get() = isoTp.lastTiming
    override var trafficListener: ((String) -> Unit)?
        get() = transport.trafficListener
        set(value) { transport.trafficListener = value }

    override suspend fun open() = transport.open()
    override suspend fun close() = transport.close()

    override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray =
        isoTp.request(txId, rxId, payload, timeoutMs)

    override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long): ByteArray =
        isoTp.receive(txId, rxId, timeoutMs)

    override suspend fun receiveRawFrame(rxId: Int, timeoutMs: Long): CanFrame? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            val f = transport.receive(remaining) ?: return null
            if (f.id == rxId && f.data.isNotEmpty()) return f
        }
    }

    override suspend fun setSniffAll(enabled: Boolean) = transport.setSniffAll(enabled)

    override suspend fun receiveSniffedFrame(timeoutMs: Long): CanFrame? = transport.receiveSniffed(timeoutMs)

    override val supportsPeriodicStream: Boolean get() = transport.supportsPeriodicStream

    override suspend fun receivePeriodicFrame(timeoutMs: Long): CanFrame? = transport.receivePeriodic(timeoutMs)

    override fun clearPeriodicFrames() = transport.clearPeriodic()

    /** Single-frame messages only (a keep-alive is 3 bytes): one CAN frame, no flow control, no waiting. */
    override suspend fun sendUnacknowledged(txId: Int, rxId: Int, payload: ByteArray) {
        require(payload.size <= 7) { "Only single-frame messages can be sent without an answer" }
        isoTp.send(txId, rxId, payload)
    }
}
