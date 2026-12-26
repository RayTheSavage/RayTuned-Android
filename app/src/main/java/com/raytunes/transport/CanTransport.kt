package com.raytunes.transport

/** One raw CAN bus frame: an 11-bit id (e.g. 0x7E0) and up to 8 data bytes. */
class CanFrame(val id: Int, val data: ByteArray) {
    override fun toString(): String = "%03X  %s".format(id, data.toHex())
}

fun ByteArray.toHex(separator: String = " "): String =
    joinToString(separator) { "%02X".format(it.toInt() and 0xFF) }

/** Read byte [i] as an unsigned value 0..255 (Kotlin bytes are signed). */
fun ByteArray.u(i: Int): Int = this[i].toInt() and 0xFF

/**
 * Anything that can put CAN frames on the car's bus and read them back.
 *
 * Every cable type (USB CAN adapter, the RayTuned ESP32 adapter, the test simulator) implements this,
 * so the rest of the app never cares which cable is plugged in. That is what keeps the
 * app "not locked to one device".
 */
interface CanTransport {
    val displayName: String

    /** When set, every frame/command is reported here for the debug console. */
    var trafficListener: ((String) -> Unit)?

    suspend fun open(bitrate: Int = 500_000)
    suspend fun close()
    suspend fun send(frame: CanFrame)

    /** Next received frame, or null if nothing arrives within [timeoutMs]. */
    suspend fun receive(timeoutMs: Long): CanFrame?

    /** Throw away anything waiting in the receive buffer. */
    fun clearReceive()

    /**
     * Temporarily open/close a pass-all CAN receive path for diagnostic sniffing (e.g. locating the
     * CAN ID of UDS 0x2A periodic frames). Normal [receive] stays filtered so ISO-TP isn't disturbed.
     */
    suspend fun setSniffAll(enabled: Boolean) {}

    /** Next frame received while [setSniffAll] is enabled, or null on timeout. */
    suspend fun receiveSniffed(timeoutMs: Long): CanFrame? = null

    /** True when this transport routes UDS 0x2A periodic frames (CAN ID 0x771) on a dedicated channel. */
    val supportsPeriodicStream: Boolean get() = false

    /** Next UDS 0x2A periodic CAN frame (0x771), or null if nothing arrives within [timeoutMs]. */
    suspend fun receivePeriodic(timeoutMs: Long): CanFrame? = null

    /** Drain any buffered periodic CAN frames before starting a fresh 0x2A stream. */
    fun clearPeriodic() {}
}
