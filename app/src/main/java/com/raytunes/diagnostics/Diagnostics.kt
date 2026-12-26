package com.raytunes.diagnostics

import com.raytunes.params.ParamSource
import com.raytunes.params.Parameter
import com.raytunes.params.StandardParams
import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.Obd2
import com.raytunes.session.EcuInfo
import com.raytunes.transport.u
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class Dtc(val code: String) {
    val description: String get() = DtcDescriptions.describe(code)
}

data class MonitorStatus(val name: String, val complete: Boolean)

data class FreezeFrame(val causedBy: String?, val values: List<Pair<Parameter, Double>>)

data class DiagnosticReport(
    val readAt: Instant,
    val milOn: Boolean,
    val storedCount: Int,
    val stored: List<Dtc>,
    val pending: List<Dtc>,
    val permanent: List<Dtc>,
    val freezeFrame: FreezeFrame?,
    val monitors: List<MonitorStatus>,
) {
    val hasAnything: Boolean get() = milOn || stored.isNotEmpty() || pending.isNotEmpty()
}

sealed interface ClearResult {
    data object Cleared : ClearResult
    data class Refused(val reason: String) : ClearResult
}

/**
 * Check engine light and trouble codes, using standard OBD-II:
 *   mode 01 PID 01  light status, code count, readiness monitors
 *   mode 03 / 07 / 0A  stored / pending / permanent codes
 *   mode 02  freeze frame
 *   mode 04  clear codes (turns the light off, resets readiness monitors)
 */
object Diagnostics {

    /** Values read from the freeze frame (only those the car supports). */
    private val FREEZE_FRAME_IDS = listOf(
        "rpm", "load", "coolant", "speed", "stft", "ltft", "map", "iat", "timing", "throttle", "maf",
    )

    suspend fun read(ecu: EcuClient, supportedPids: Set<Int>): DiagnosticReport {
        val status = ecu.request(byteArrayOf(0x01, 0x01), 1000)
        if (status.size < 6 || status.u(0) != 0x41 || status.u(1) != 0x01) {
            throw IllegalStateException("The ECU didn't report its check engine light status.")
        }
        val a = status.u(2); val b = status.u(3); val c = status.u(4); val d = status.u(5)

        val stored = readCodes(ecu, 0x03)
        val pending = readCodes(ecu, 0x07)
        val permanent = runCatching { readCodes(ecu, 0x0A) }.getOrDefault(emptyList())
        val freeze = if (stored.isNotEmpty()) runCatching { readFreezeFrame(ecu, supportedPids) }.getOrNull() else null

        return DiagnosticReport(
            readAt = Instant.now(),
            milOn = (a and 0x80) != 0,
            storedCount = a and 0x7F,
            stored = stored,
            pending = pending,
            permanent = permanent,
            freezeFrame = freeze,
            monitors = parseMonitors(b, c, d),
        )
    }

    suspend fun clear(ecu: EcuClient): ClearResult {
        val resp = ecu.request(byteArrayOf(0x04), 3000)
        return when {
            resp.isNotEmpty() && resp.u(0) == 0x44 -> ClearResult.Cleared
            resp.size >= 3 && resp.u(0) == 0x7F && resp.u(2) == 0x22 ->
                ClearResult.Refused("The ECU refused. Turn the engine OFF (ignition ON) and try again.")
            else -> ClearResult.Refused("The ECU refused to clear codes.")
        }
    }

    private suspend fun readCodes(ecu: EcuClient, mode: Int): List<Dtc> {
        val resp = ecu.request(byteArrayOf(mode.toByte()), 1500)
        if (resp.isEmpty() || resp.u(0) != mode + 0x40) return emptyList()
        // On CAN the 2nd byte is the number of codes (with optional trailing zero padding);
        // allow for ECUs that leave the count byte out.
        val hasCountByte = resp.size >= 2 && run {
            val count = resp.u(1)
            val end = 2 + count * 2
            end <= resp.size && (end until resp.size).all { resp.u(it) == 0 }
        }
        val start = if (hasCountByte) 2 else 1
        val limit = if (hasCountByte) 2 + resp.u(1) * 2 else resp.size
        val codes = mutableListOf<Dtc>()
        var i = start
        while (i + 1 < limit) {
            val hi = resp.u(i); val lo = resp.u(i + 1)
            if (hi != 0 || lo != 0) codes += Dtc(decode(hi, lo))
            i += 2
        }
        return codes.distinct()
    }

    private suspend fun readFreezeFrame(ecu: EcuClient, supportedPids: Set<Int>): FreezeFrame? {
        val cause = ecu.request(byteArrayOf(0x02, 0x02, 0x00), 1000)
        val causedBy = if (cause.size >= 5 && cause.u(0) == 0x42) {
            decode(cause.u(3), cause.u(4)).takeIf { it != "P0000" }
        } else null

        val values = mutableListOf<Pair<Parameter, Double>>()
        for (id in FREEZE_FRAME_IDS) {
            val p = StandardParams.get(id) ?: continue
            val pid = (p.source as? ParamSource.Obd)?.pid ?: continue
            if (pid !in supportedPids) continue
            val resp = runCatching { ecu.request(byteArrayOf(0x02, pid.toByte(), 0x00), 1000) }.getOrNull() ?: continue
            val minBytes = Obd2.PID_LENGTHS[pid] ?: 1
            if (resp.size < 3 + minBytes || resp.u(0) != 0x42 || resp.u(1) != pid) continue
            values += p to p.decode(resp.copyOfRange(3, resp.size))
        }
        if (causedBy == null && values.isEmpty()) return null
        return FreezeFrame(causedBy, values)
    }

    private fun parseMonitors(b: Int, c: Int, d: Int): List<MonitorStatus> {
        val list = mutableListOf<MonitorStatus>()
        fun add(name: String, supported: Boolean, incomplete: Boolean) {
            if (supported) list += MonitorStatus(name, complete = !incomplete)
        }
        add("Misfire", (b and 0x01) != 0, (b and 0x10) != 0)
        add("Fuel system", (b and 0x02) != 0, (b and 0x20) != 0)
        add("Components", (b and 0x04) != 0, (b and 0x40) != 0)
        if ((b and 0x08) == 0) { // gasoline engine
            val names = listOf(
                "Catalyst", "Heated catalyst", "EVAP system", "Secondary air",
                "A/C refrigerant", "Oxygen sensor", "Oxygen sensor heater", "EGR / VVT",
            )
            for (bit in 0..7) add(names[bit], (c and (1 shl bit)) != 0, (d and (1 shl bit)) != 0)
        }
        return list
    }

    /** Two raw bytes to a code like "P0301". */
    fun decode(hi: Int, lo: Int): String {
        val letter = "PCBU"[(hi shr 6) and 0x03]
        return String.format(Locale.US, "%c%d%X%02X", letter, (hi shr 4) and 0x03, hi and 0x0F, lo)
    }

    private fun maskVin(vin: String?): String = when {
        vin.isNullOrBlank() -> "unknown"
        vin.length > 6 -> vin.dropLast(6) + "******"
        else -> "******"
    }

    /** Plain-text report, saved before clearing and used for sharing. */
    fun formatReport(r: DiagnosticReport, info: EcuInfo?): String = buildString {
        val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US).withZone(ZoneId.systemDefault())
        appendLine("RayTuned diagnostic report")
        appendLine("Read at: ${time.format(r.readAt)}")
        appendLine("Car: ${info?.vehicle?.name ?: "unknown"}")
        appendLine("VIN: ${maskVin(info?.vin)}")
        appendLine("Calibration ID: ${info?.calId ?: info?.romId ?: "unknown"}")
        appendLine("Check engine light: ${if (r.milOn) "ON" else "OFF"} (${r.storedCount} code(s) reported)")
        appendLine()
        section("Stored codes", r.stored)
        section("Pending codes", r.pending)
        section("Permanent codes", r.permanent)
        r.freezeFrame?.let { ff ->
            appendLine("Freeze frame${ff.causedBy?.let { " (caused by $it)" } ?: ""}:")
            ff.values.forEach { (p, v) -> appendLine("  ${p.name}: ${p.format(v)} ${p.unit}") }
            appendLine()
        }
        appendLine("Readiness monitors:")
        r.monitors.forEach { appendLine("  ${it.name}: ${if (it.complete) "complete" else "NOT ready"}") }
    }

    private fun StringBuilder.section(title: String, codes: List<Dtc>) {
        appendLine("$title:")
        if (codes.isEmpty()) appendLine("  none")
        codes.forEach { appendLine("  ${it.code}  ${it.description}") }
        appendLine()
    }
}
