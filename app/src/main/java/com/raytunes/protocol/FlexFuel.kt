package com.raytunes.protocol

import com.raytunes.params.ParamSource
import com.raytunes.params.Parameter
import com.raytunes.transport.u
import com.raytunes.vehicle.Platform

/**
 * Read-only detection and decoding for RayTuned Flex Fuel on:
 * - **Turbo cars (2015–2021 WRX MT/CVT, 2014–2018 Forester XT CVT):** SSM-over-CAN `0xA8` on
 *   `00 03 30`–`00 03 35` to probe support once on connect (and after any ROM write). Live values
 *   sit in contiguous RAM `0xFFF95048`–`0xFFF9504D` via SUBUDS (`FlexFuelParams.all`).
 * - **BRZ / FR-S / 86 (2013–2020, Gen 1):** UDS `0x23` ReadMemoryByAddress (`ALFID 0x14`) at
 *   `0x000EE000` (4 bytes, magic `3C A5 C3 5A`) to probe, and `0xFFF8FFB6`–`0xFFF8FFBB` (6 bytes)
 *   to read. Live values sit at `0xFFF8FFB6`–`0xFFF8FFBB` via SUBUDS (`FlexFuelParams.brzAll`).
 *
 * **Protocol boundary:** NEVER send `0xA8` to a BRZ/FR-S/86, and NEVER send `0x23` to a turbo car.
 * Strictly read-only: NEVER writes to any address.
 */
object FlexFuel {
    const val BASE_A8_LOW = 0x30
    const val RAM_BASE_ADDR = 0xFFF95048L
    const val BRZ_MAGIC_ADDR = 0x000EE000L
    const val BRZ_RAM_BASE_ADDR = 0xFFF8FFB6L
    val BRZ_MAGIC = byteArrayOf(0x3C, 0xA5.toByte(), 0xC3.toByte(), 0x5A)

    const val STATUS_WAITING = 0
    const val STATUS_GOOD = 1
    const val STATUS_LOST = 2
    const val STATUS_OVER_LIMIT = 3

    private const val SID_READ: Byte = 0xA8.toByte()
    private const val RESP_READ = 0xE8
    private const val ADDR_MID: Byte = 0x03
    private const val SID_UDS_READ_MEM: Byte = 0x23
    private const val RESP_UDS_READ_MEM = 0x63
    private const val UDS_ALFID: Byte = 0x14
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

    /** Builds a UDS `0x23 0x14 <addr4> <len1>` request (BRZ / FR-S / 86 only). */
    fun buildBrzReadRequest(address: Long, length: Int): ByteArray = byteArrayOf(
        SID_UDS_READ_MEM,
        UDS_ALFID,
        ((address ushr 24) and 0xFF).toByte(),
        ((address ushr 16) and 0xFF).toByte(),
        ((address ushr 8) and 0xFF).toByte(),
        (address and 0xFF).toByte(),
        (length and 0xFF).toByte(),
    )

    /**
     * Reads all six BRZ / FR-S / 86 flex-fuel bytes (`0xFFF8FFB6`–`0xFFF8FFBB`) in one `0x23` request.
     * Returns null if the ECU refuses (`7F`) or doesn't answer.
     */
    suspend fun readBrz(ecu: EcuClient): Reading? =
        readBrz { req -> ecu.request(req, REQUEST_TIMEOUT_MS) }

    suspend fun readBrz(request: suspend (ByteArray) -> ByteArray): Reading? {
        val r = runCatching { request(buildBrzReadRequest(BRZ_RAM_BASE_ADDR, 6)) }.getOrNull() ?: return null
        if (r.size != 7 || r.u(0) != RESP_UDS_READ_MEM) return null
        return Reading(r.u(1), r.u(2), r.u(3), r.u(4), r.u(5), r.u(6))
    }

    /**
     * Probes whether a BRZ / FR-S / 86 ROM has flex fuel enabled (`23 14 00 0E E0 00 04` -> `63 3C A5 C3 5A`).
     * Retries once on no answer (timeout/transport error); never retries on an explicit negative
     * response (`7F 23 33` / `7F 23 31`) or mismatched 4-byte payload (e.g. unlocked stock ROM).
     */
    suspend fun detectBrz(ecu: EcuClient, engineRunning: Boolean): Reading? =
        detectBrz(engineRunning) { req -> ecu.request(req, REQUEST_TIMEOUT_MS) }

    suspend fun detectBrz(engineRunning: Boolean, request: suspend (ByteArray) -> ByteArray): Reading? {
        val magicReq = buildBrzReadRequest(BRZ_MAGIC_ADDR, 4)
        var resp: ByteArray? = null
        for (attempt in 0..1) {
            resp = runCatching { request(magicReq) }.getOrNull()
            if (resp != null) break
        }
        val r = resp ?: return null
        if (r.size != 5 || r.u(0) != RESP_UDS_READ_MEM) return null
        if (r[1] != BRZ_MAGIC[0] || r[2] != BRZ_MAGIC[1] || r[3] != BRZ_MAGIC[2] || r[4] != BRZ_MAGIC[3]) {
            return null
        }
        val reading = readBrz(request) ?: return null
        if (engineRunning && !reading.validWhenRunning) return null
        return reading
    }

    /**
     * Platform-routed probe: strictly sends `0x23` on BRZ / FR-S / 86 and `0xA8` on turbo cars.
     * Uses [LaunchControlKind.isBrzPlatform] so both features share the exact same platform gate.
     */
    suspend fun detectForPlatform(
        ecu: EcuClient,
        platform: Platform?,
        calId: String?,
        engineRunning: Boolean,
    ): Reading? = detectForPlatform(platform, calId, engineRunning) { req -> ecu.request(req, REQUEST_TIMEOUT_MS) }

    suspend fun detectForPlatform(
        platform: Platform?,
        calId: String?,
        engineRunning: Boolean,
        request: suspend (ByteArray) -> ByteArray,
    ): Reading? = if (LaunchControlKind.isBrzPlatform(platform, calId)) {
        detectBrz(engineRunning, request)
    } else {
        detect(engineRunning, request)
    }

    /** Platform-routed read: strictly sends `0x23` on BRZ / FR-S / 86 and `0xA8` on turbo cars. */
    suspend fun readForPlatform(
        ecu: EcuClient,
        platform: Platform?,
        calId: String?,
    ): Reading? = readForPlatform(platform, calId) { req -> ecu.request(req, REQUEST_TIMEOUT_MS) }

    suspend fun readForPlatform(
        platform: Platform?,
        calId: String?,
        request: suspend (ByteArray) -> ByteArray,
    ): Reading? = if (LaunchControlKind.isBrzPlatform(platform, calId)) {
        readBrz(request)
    } else {
        read(request)
    }
}

/**
 * SUBUDS RAM parameters for RayTuned Flex Fuel (`0xFFF95048`–`0xFFF9504D` on turbo cars,
 * `0xFFF8FFB6`–`0xFFF8FFBB` on BRZ / FR-S / 86).
 * Only added to `EcuSession.availableParams()` when flex fuel passed detection AND normal SUBUDS
 * parameters are present (so `filterLoggingParams` never hides standard channels).
 */
object FlexFuelParams {
    private fun flex(
        baseAddr: Long,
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
        source = ParamSource.SubUds(baseAddr + offset, 1),
        decimals = decimals,
        group = "Flex fuel",
        defaultOn = on,
        decode = { b -> f(b[0].toInt() and 0xFF) },
    )

    fun forBaseAddress(baseAddr: Long): List<Parameter> = listOf(
        flex(baseAddr, "ethanol", "Ethanol Content", "%", 0, on = true) { it.toDouble() },
        flex(baseAddr, "status", "Ethanol Sensor Status", "0-3", 1, on = true) { it.toDouble() },
        flex(baseAddr, "mix", "Ethanol Map Mix", "%", 2, on = true) { it.toDouble() },
        flex(baseAddr, "volts", "Ethanol Sensor Voltage", "V", 3, on = false, decimals = 2) { it * 5.0 / 256.0 },
        flex(baseAddr, "fuel", "Ethanol Fuel Added", "%", 4, on = true) { it - 100.0 },
        flex(baseAddr, "slot", "Ethanol CAN Slot", "0-3", 5, on = false) { it.toDouble() },
    )

    /** Turbo WRX / Forester XT flex fuel channels (`0xFFF95048`–`0xFFF9504D`). */
    val all: List<Parameter> = forBaseAddress(FlexFuel.RAM_BASE_ADDR)

    /** BRZ / FR-S / 86 flex fuel channels (`0xFFF8FFB6`–`0xFFF8FFBB`). */
    val brzAll: List<Parameter> = forBaseAddress(FlexFuel.BRZ_RAM_BASE_ADDR)

    fun forPlatform(isBrz: Boolean): List<Parameter> = if (isBrz) brzAll else all
}
