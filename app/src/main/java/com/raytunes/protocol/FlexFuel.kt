package com.raytunes.protocol

import com.raytunes.params.ParamSource
import com.raytunes.params.Parameter
import com.raytunes.transport.u

/**
 * Read-only detection and decoding for RayTuned Flex Fuel on 2015–2021 manual WRX ECUs.
 *
 * Uses SSM-over-CAN `0xA8` on `00 03 30`–`00 03 35` to probe support once on connect (and after
 * any ROM write). Once confirmed, live values can be read directly from contiguous RAM
 * `0xFFF95048`–`0xFFF9504D` via SUBUDS (`FlexFuelParams`).
 *
 * Strictly read-only: NEVER writes to `00 03 30`–`00 03 35` or `0xFFF95048`–`0xFFF9504D`.
 */
object FlexFuel {
    const val BASE_A8_LOW = 0x30
    const val RAM_BASE_ADDR = 0xFFF95048L
    const val STATUS_WAITING = 0
    const val STATUS_GOOD = 1
    const val STATUS_LOST = 2
    const val STATUS_OVER_LIMIT = 3

    private const val SID_READ: Byte = 0xA8.toByte()
    private const val RESP_READ = 0xE8
    private const val ADDR_MID: Byte = 0x03
    private const val REQUEST_TIMEOUT_MS = 1000L

    data class Reading(
        val ethanolPct: Int,
        val status: Int,
        val mixPct: Int,
        val voltsByte: Int,
        val fuelByte: Int,
        val canSlot: Int,
    ) {
        /** True when all six bytes are `0xFF` (ROM without flex fuel). */
        val allFf: Boolean
            get() = ethanolPct == 0xFF && status == 0xFF && mixPct == 0xFF &&
                voltsByte == 0xFF && fuelByte == 0xFF && canSlot == 0xFF

        /** Sanity check while engine is running: status 0..3 and percentages 0..100. */
        val validWhenRunning: Boolean
            get() = status in 0..3 && ethanolPct in 0..100 && mixPct in 0..100

        /** True ONLY when the ethanol percentage is an active live sensor reading (status 1 or 3). */
        val isLiveContent: Boolean
            get() = status == STATUS_GOOD || status == STATUS_OVER_LIMIT

        /** Analog sensor voltage (`byte * 5 / 256`). Always 0.0 V with a CAN flex-fuel box. */
        val volts: Double get() = voltsByte * 5.0 / 256.0

        /** Fuel multiplier delta relative to E10 pump gas (`100 -> 0%`, `108 -> +8%`, `96 -> -4%`). */
        val fuelCorrectionPct: Int get() = fuelByte - 100

        /** Human-readable map blending description (99% is rounding at the full ethanol point). */
        fun mapLabel(): String = when {
            mixPct <= 0 -> "Your map"
            mixPct >= 99 -> "Ethanol map"
            else -> "Mixing in the ethanol map, $mixPct%"
        }

        /** Human-readable status label per Section 2. */
        fun statusLabel(): String = when (status) {
            STATUS_WAITING -> "Waiting for the sensor"
            STATUS_GOOD -> "Good"
            STATUS_LOST -> "Sensor lost"
            STATUS_OVER_LIMIT -> "Over tune limit"
            else -> "Status $status"
        }

        /** Warning text for status 2 (lost) or status 3 (over limit), or null when healthy/waiting. */
        fun warningMessage(): String? = when (status) {
            STATUS_LOST -> "Ethanol sensor lost. Check the sensor and its wiring."
            STATUS_OVER_LIMIT -> "More ethanol than this tune allows. Go easy, the fuel system may not keep up."
            else -> null
        }

        fun rawHex(): String = listOf(ethanolPct, status, mixPct, voltsByte, fuelByte, canSlot)
            .joinToString(" ") { "%02X".format(it and 0xFF) }

        companion object {
            /** Builds a [Reading] from live SUBUDS `flex_*` decoded values, if present. */
            fun fromLiveValues(live: Map<String, Double>): Reading? {
                val eth = live["flex_ethanol"] ?: return null
                val st = live["flex_status"] ?: return null
                val mix = live["flex_mix"] ?: 0.0
                val volts = live["flex_volts"] ?: 0.0
                val fuelCorr = live["flex_fuel"] ?: 0.0
                val slot = live["flex_slot"] ?: 0.0
                if (!eth.isFinite() || !st.isFinite()) return null
                return Reading(
                    ethanolPct = eth.toInt().coerceIn(0, 255),
                    status = st.toInt().coerceIn(0, 255),
                    mixPct = mix.toInt().coerceIn(0, 255),
                    voltsByte = (volts * 256.0 / 5.0).toInt().coerceIn(0, 255),
                    fuelByte = (fuelCorr + 100.0).toInt().coerceIn(0, 255),
                    canSlot = slot.toInt().coerceIn(0, 255),
                )
            }
        }
    }

    /**
     * Reads all six flex-fuel bytes (`00 03 30`..`00 03 35`) one at a time via SSM `0xA8`
     * so single-frame ELM327 adapters work identically to OBDX / OpenPort.
     * Returns null if the ECU refuses (`7F`) or doesn't answer.
     */
    suspend fun read(ecu: EcuClient): Reading? =
        read { req -> ecu.request(req, REQUEST_TIMEOUT_MS) }

    suspend fun read(request: suspend (ByteArray) -> ByteArray): Reading? {
        val b = IntArray(6)
        for (i in 0..5) {
            val low = (BASE_A8_LOW + i).toByte()
            val r = runCatching { request(byteArrayOf(SID_READ, 0x00, 0x00, ADDR_MID, low)) }.getOrNull()
                ?: return null
            if (r.size != 2 || r.u(0) != RESP_READ) return null
            b[i] = r.u(1)
        }
        return Reading(b[0], b[1], b[2], b[3], b[4], b[5])
    }

    /**
     * Probes whether this ROM has flex fuel enabled.
     * Returns the initial [Reading] if supported, or `null` if all six bytes are `0xFF`,
     * the ECU doesn't answer `0xA8`, or (while engine is running) values fail the sanity check.
     */
    suspend fun detect(ecu: EcuClient, engineRunning: Boolean): Reading? =
        detect(engineRunning) { req -> ecu.request(req, REQUEST_TIMEOUT_MS) }

    suspend fun detect(engineRunning: Boolean, request: suspend (ByteArray) -> ByteArray): Reading? {
        val reading = read(request) ?: return null
        if (reading.allFf) return null
        if (engineRunning && !reading.validWhenRunning) return null
        return reading
    }
}

/**
 * SUBUDS RAM parameters for RayTuned Flex Fuel (`0xFFF95048`–`0xFFF9504D`).
 * Only added to `EcuSession.availableParams()` when [FlexFuel.detect] passed AND normal SUBUDS
 * parameters are present (so `filterLoggingParams` never hides standard channels).
 */
object FlexFuelParams {
    private fun flex(
        id: String,
        name: String,
        unit: String,
        offset: Int,
        on: Boolean,
        decimals: Int = 0,
        f: (Int) -> Double,
    ) = Parameter(
        id = "flex_$id",
        name = name,
        unit = unit,
        source = ParamSource.SubUds(FlexFuel.RAM_BASE_ADDR + offset, 1),
        decimals = decimals,
        group = "Flex fuel",
        defaultOn = on,
        decode = { b -> f(b[0].toInt() and 0xFF) },
    )

    val all: List<Parameter> = listOf(
        flex("ethanol", "Ethanol Content", "%", 0, on = true) { it.toDouble() },
        flex("status", "Ethanol Sensor Status", "0-3", 1, on = true) { it.toDouble() },
        flex("mix", "Ethanol Map Mix", "%", 2, on = true) { it.toDouble() },
        flex("volts", "Ethanol Sensor Voltage", "V", 3, on = false, decimals = 2) { it * 5.0 / 256.0 },
        flex("fuel", "Ethanol Fuel Added", "%", 4, on = true) { it - 100.0 },
        flex("slot", "Ethanol CAN Slot", "0-3", 5, on = false) { it.toDouble() },
    )
}
