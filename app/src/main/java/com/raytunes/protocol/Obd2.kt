package com.raytunes.protocol

import com.raytunes.transport.toHex
import com.raytunes.transport.u
import kotlinx.coroutines.delay

/** Standard OBD-II (works on every car sold in the US since 1996, CAN since 2008). */
object Obd2 {

    /** Number of data bytes each mode-01 PID returns. Needed to read several PIDs at once. */
    val PID_LENGTHS: Map<Int, Int> = mapOf(
        0x00 to 4, 0x20 to 4, 0x40 to 4, 0x60 to 4, 0x80 to 4, 0xA0 to 4,
        0x01 to 4, 0x04 to 1, 0x05 to 1, 0x06 to 1, 0x07 to 1, 0x0B to 1, 0x0C to 2,
        0x0D to 1, 0x0E to 1, 0x0F to 1, 0x10 to 2, 0x11 to 1, 0x1F to 2,
        0x23 to 2, 0x2F to 1, 0x33 to 1, 0x34 to 4, 0x42 to 2, 0x44 to 2,
        0x46 to 1, 0x49 to 1, 0x5C to 1,
        0x15 to 2, 0x31 to 2, 0x3C to 2, 0x43 to 2, 0x45 to 1, 0x4C to 1,
    )

    /** Ask the ECU which PIDs it supports. Retries each bitmap block so a Bluetooth hiccup doesn't drop half the PIDs. */
    suspend fun supportedPids(ecu: EcuClient): Set<Int> {
        val result = mutableSetOf<Int>()
        var base = 0x00
        while (base <= 0xA0) {
            var resp: ByteArray? = null
            for (attempt in 0 until 3) {
                val r = runCatching { ecu.request(byteArrayOf(0x01, base.toByte())) }.getOrNull()
                if (r != null && r.size >= 6 && r.u(0) == 0x41 && r.u(1) == base) {
                    resp = r
                    break
                }
                if (attempt < 2) delay(60)
            }
            if (resp == null) break
            for (i in 0 until 32) {
                val byte = resp.u(2 + i / 8)
                if ((byte and (0x80 shr (i % 8))) != 0) result += base + i + 1
            }
            if (!result.contains(base + 0x20)) break
            base += 0x20
        }
        return result
    }

    /** Read up to 6 PIDs in one request. Returns raw data bytes per PID. */
    suspend fun readPids(ecu: EcuClient, pids: List<Int>): Map<Int, ByteArray> {
        require(pids.size in 1..6)
        val req = byteArrayOf(0x01) + ByteArray(pids.size) { pids[it].toByte() }
        val resp = ecu.request(req, 500)
        if (resp.isEmpty() || resp.u(0) != 0x41) return emptyMap()
        val out = mutableMapOf<Int, ByteArray>()
        var i = 1
        while (i < resp.size) {
            val pid = resp.u(i)
            val len = PID_LENGTHS[pid] ?: break
            if (i + 1 + len > resp.size) break
            out[pid] = resp.copyOfRange(i + 1, i + 1 + len)
            i += 1 + len
        }
        return out
    }

    /**
     * Control module voltage (PID 0x42), in volts: what the ECU itself sees at its supply pin, so it
     * reflects the battery (or bench supply) under real load. Null if the ECU doesn't answer it.
     */
    suspend fun readVoltage(ecu: EcuClient): Double? {
        val data = readPids(ecu, listOf(0x42))[0x42] ?: return null
        if (data.size < 2) return null
        return (data.u(0) * 256 + data.u(1)) / 1000.0
    }

    suspend fun readVin(ecu: EcuClient): String? {
        for (attempt in 0 until 3) {
            val resp = runCatching { ecu.request(byteArrayOf(0x09, 0x02), 1000) }.getOrNull()
            if (resp != null && resp.size >= 4 && resp.u(0) == 0x49) {
                val text = String(resp, 3, resp.size - 3, Charsets.US_ASCII).filter { it.isLetterOrDigit() }
                val vin = text.takeLast(17)
                if (vin.length == 17) return vin
                if (vin.isNotEmpty() && attempt == 2) return vin
            }
            if (attempt < 2) delay(80)
        }
        return null
    }

    /**
     * Calibration ID (Mode 09 PID 04), e.g. "LF9G002T". Some ECUs answer this even when SSM's own
     * CalID read doesn't. Skips the same 3-byte header (SID, PID, message count) [readVin] does —
     * unlike raw CAN frames, this adapter's reassembled reply carries no separate 4-byte ECU address
     * on top of that, confirmed against a real reply that came back short when this assumed one.
     */
    suspend fun readCalId(ecu: EcuClient): String? {
        for (attempt in 0 until 2) {
            val resp = runCatching { ecu.request(byteArrayOf(0x09, 0x04), 1000) }.getOrNull()
            if (resp != null && resp.size >= 4 && resp.u(0) == 0x49 && resp.u(1) == 0x04) {
                val cal = String(resp, 3, resp.size - 3, Charsets.US_ASCII).trim('\u0000', ' ')
                if (cal.isNotEmpty()) return cal
            }
            if (attempt == 0) delay(60)
        }
        return null
    }

    /** Calibration Verification Number (Mode 09 PID 06), as hex, e.g. "FE6CEAA7". Diagnostic info only. */
    suspend fun readCvn(ecu: EcuClient): String? {
        val resp = ecu.request(byteArrayOf(0x09, 0x06), 1000)
        if (resp.size < 4 || resp.u(0) != 0x49 || resp.u(1) != 0x06) return null
        return resp.copyOfRange(3, resp.size).toHex("")
    }
}
