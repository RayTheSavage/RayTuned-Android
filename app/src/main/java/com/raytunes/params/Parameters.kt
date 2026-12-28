package com.raytunes.params

import com.raytunes.transport.u
import java.util.Locale

/** Where a value comes from. */
sealed interface ParamSource {
    /** Standard OBD-II mode 01 PID. */
    data class Obd(val pid: Int) : ParamSource

    /**
     * A RAM value read over SUBUDS (UDS dynamic identifiers, no unlock): [length] bytes at the full
     * 32-bit [address]. Addresses come from the SUBUDS logger definition for this ECU's ID.
     */
    data class SubUds(val address: Long, val length: Int) : ParamSource

    /** A 2022+ WRX (RH850) value read with UDS mode 22: identifier [did], [length] bytes. */
    data class Did(val did: Int, val length: Int) : ParamSource

    /** Calculated from other parameters (e.g. boost = MAP - baro). */
    class Derived(val inputs: List<String>, val compute: (List<Double>) -> Double) : ParamSource
}

class Parameter(
    val id: String,
    val name: String,
    /** ASCII unit, used in log column headers: "Boost (psi)". */
    val unit: String,
    val source: ParamSource,
    val decimals: Int = 1,
    val group: String = "Engine",
    val defaultOn: Boolean = true,
    val decode: (ByteArray) -> Double = { 0.0 },
) {
    val columnHeader: String get() = "$name ($unit)"
    fun format(value: Double): String = String.format(Locale.US, "%.${decimals}f", value)

    /** Null when there is no other unit to show this in. Values are always decoded, logged and checked in [unit]. */
    val sourceUnit: SourceUnit? = SourceUnit.of(unit)

    /** [unit], or the one chosen in [units]. */
    fun shownUnit(units: Map<Quantity, DisplayUnit>): String {
        val source = sourceUnit ?: return unit
        val to = units[source.unit.quantity] ?: return unit
        return source.label(to)
    }

    /** [value] in the unit [shownUnit] names. */
    fun shown(value: Double, units: Map<Quantity, DisplayUnit>): String {
        val source = sourceUnit ?: return format(value)
        val to = units[source.unit.quantity] ?: return format(value)
        return String.format(Locale.US, "%.${source.decimals(decimals, to)}f", source.convert(value, to))
    }

    /** [units] after a tap on this gauge: the next one for its quantity. */
    fun nextUnits(units: Map<Quantity, DisplayUnit>): Map<Quantity, DisplayUnit> {
        val own = sourceUnit?.unit ?: return units
        return units + (own.quantity to (units[own.quantity] ?: own).next())
    }

    fun sourceLabel(): String = when (val s = source) {
        is ParamSource.Obd -> "OBD2 PID 0x%02X".format(s.pid)
        is ParamSource.SubUds -> "Subaru RAM 0x%08X (SUBUDS)".format(s.address)
        is ParamSource.Did -> "UDS mode 22, DID %04X".format(s.did)
        is ParamSource.Derived -> "calculated from " + s.inputs.joinToString(", ")
    }
}

object StandardParams {
    private const val KPA_TO_PSI = 0.145038

    private fun ab(b: ByteArray) = (b.u(0) * 256 + b.u(1)).toDouble()
    private fun cToF(c: Double) = c * 9.0 / 5.0 + 32.0

    private fun obd(
        id: String, name: String, unit: String, pid: Int,
        decimals: Int = 1, group: String = "Engine", defaultOn: Boolean = true,
        decode: (ByteArray) -> Double,
    ) = Parameter(id, name, unit, ParamSource.Obd(pid), decimals, group, defaultOn, decode)

    /** Target boost as the ECU stores it: ((raw + 3404) / 256 - 101.325) kPa gauge, in psi. */
    fun targetBoostPsi(raw: Int): Double = ((raw + 3404) / 256.0 - 101.325) * KPA_TO_PSI

    private fun derived(
        id: String, name: String, unit: String, inputs: List<String>,
        decimals: Int = 1, group: String = "Engine", defaultOn: Boolean = true,
        compute: (List<Double>) -> Double,
    ) = Parameter(id, name, unit, ParamSource.Derived(inputs, compute), decimals, group, defaultOn)

    val all: List<Parameter> = listOf(
        obd("rpm", "Engine Speed", "rpm", 0x0C, decimals = 0) { ab(it) / 4.0 },
        obd("load", "Calculated Load", "%", 0x04, defaultOn = false) { it.u(0) * 100.0 / 255.0 },
        obd("throttle", "Throttle Position", "%", 0x11) { it.u(0) * 100.0 / 255.0 },
        obd("pedal", "Accelerator Pedal", "%", 0x49, defaultOn = false) { it.u(0) * 100.0 / 255.0 },
        obd("absLoad", "Absolute Load", "%", 0x43, defaultOn = false) { ab(it) * 100.0 / 255.0 },
        derived("loadGrev", "Engine Load", "g/rev", listOf("maf", "rpm"), decimals = 2, defaultOn = false) { (maf, rpm) ->
            if (rpm < 200) 0.0 else maf * 60.0 / rpm
        },
        obd("relThrottle", "Relative Throttle", "%", 0x45, defaultOn = false) { it.u(0) * 100.0 / 255.0 },
        obd("cmdThrottle", "Commanded Throttle", "%", 0x4C, defaultOn = false) { it.u(0) * 100.0 / 255.0 },

        derived("boost", "Boost (MAP − baro)", "psi", listOf("map", "baro"), decimals = 1, group = "Boost", defaultOn = false) { (map, baro) ->
            (map - baro) * KPA_TO_PSI
        },
        obd("map", "Manifold Absolute Pressure", "kPa", 0x0B, decimals = 0, group = "Boost", defaultOn = false) { it.u(0).toDouble() },
        obd("baro", "Barometric Pressure", "kPa", 0x33, decimals = 0, group = "Boost", defaultOn = false) { it.u(0).toDouble() },

        obd("timing", "Ignition Timing", "deg", 0x0E, defaultOn = false) { it.u(0) / 2.0 - 64.0 },
        obd("maf", "Mass Airflow", "g/s", 0x10, decimals = 2, defaultOn = false) { ab(it) / 100.0 },

        derived("afr", "Air/Fuel Ratio", "AFR", listOf("lambda"), decimals = 2, group = "Fueling", defaultOn = false) { (l) -> l * 14.7 },
        derived("cmdAfr", "Commanded AFR", "AFR", listOf("cmdLambda"), decimals = 2, group = "Fueling", defaultOn = false) { (l) -> l * 14.7 },
        obd("lambda", "Lambda (Wideband)", "lambda", 0x34, decimals = 3, group = "Fueling", defaultOn = false) { ab(it) * 2.0 / 65536.0 },
        obd("cmdLambda", "Commanded Lambda", "lambda", 0x44, decimals = 3, group = "Fueling", defaultOn = false) { ab(it) * 2.0 / 65536.0 },
        obd("stft", "Short Term Fuel Trim", "%", 0x06, group = "Fueling") { (it.u(0) - 128) * 100.0 / 128.0 },
        obd("ltft", "Long Term Fuel Trim", "%", 0x07, group = "Fueling") { (it.u(0) - 128) * 100.0 / 128.0 },
        derived("trimTotal", "Total Fuel Trim", "%", listOf("stft", "ltft"), group = "Fueling", defaultOn = false) { (s, l) -> s + l },
        derived("afrError", "AFR vs Target", "AFR", listOf("lambda", "cmdLambda"), decimals = 2, group = "Fueling", defaultOn = false) { (l, c) ->
            (l - c) * 14.7
        },
        obd("o2rear", "Rear O2 Sensor", "V", 0x15, decimals = 3, group = "Fueling", defaultOn = false) { it.u(0) / 200.0 },
        obd("fuelLevel", "Fuel Level", "%", 0x2F, decimals = 0, group = "Fueling", defaultOn = false) { it.u(0) * 100.0 / 255.0 },
        obd("rail", "Fuel Rail Pressure", "psi", 0x23, decimals = 0, group = "Fueling", defaultOn = false) {
            ab(it) * 10.0 * KPA_TO_PSI
        },

        obd("coolant", "Coolant Temp", "F", 0x05, decimals = 0, group = "Temps") { cToF(it.u(0) - 40.0) },
        obd("iat", "Intake Air Temp", "F", 0x0F, decimals = 0, group = "Temps") { cToF(it.u(0) - 40.0) },
        obd("oil", "Oil Temp", "F", 0x5C, decimals = 0, group = "Temps", defaultOn = false) { cToF(it.u(0) - 40.0) },
        obd("ambient", "Ambient Air Temp", "F", 0x46, decimals = 0, group = "Temps", defaultOn = false) { cToF(it.u(0) - 40.0) },
        obd("catTemp", "Catalyst Temp", "F", 0x3C, decimals = 0, group = "Temps", defaultOn = false) { cToF(ab(it) / 10.0 - 40.0) },

        obd("speed", "Vehicle Speed", "mph", 0x0D, decimals = 0, group = "Vehicle", defaultOn = false) { it.u(0) * 0.621371 },
        obd("volts", "Battery Voltage", "V", 0x42, decimals = 2, group = "Vehicle", defaultOn = false) { ab(it) / 1000.0 },
        obd("runtime", "Engine Run Time", "s", 0x1F, decimals = 0, group = "Vehicle", defaultOn = false) { ab(it) },
        obd("distCleared", "Distance Since Codes Cleared", "mi", 0x31, decimals = 0, group = "Vehicle", defaultOn = false) {
            ab(it) * 0.621371
        },
    )

    private val byId = all.associateBy { it.id }

    fun get(id: String): Parameter? = byId[id]

    fun isAvailable(p: Parameter, supportedPids: Set<Int>, romId: String? = null, calId: String? = null): Boolean = when (val s = p.source) {
        is ParamSource.Obd -> s.pid in supportedPids
        is ParamSource.SubUds -> true // only offered for an ECU whose ID the SUBUDS definition lists
        is ParamSource.Did -> true // only offered on a 2022+ WRX
        is ParamSource.Derived -> s.inputs.all { id -> byId[id]?.let { isAvailable(it, supportedPids, romId, calId) } == true }
    }

    /** The selected parameters plus anything they're calculated from (always logged too). */
    fun withInputs(selected: List<Parameter>): List<Parameter> {
        val result = LinkedHashMap<String, Parameter>()
        fun add(p: Parameter) {
            val s = p.source
            if (s is ParamSource.Derived) s.inputs.forEach { id -> byId[id]?.let { add(it) } }
            result[p.id] = p
        }
        selected.forEach { add(it) }
        return result.values.toList()
    }
}

/**
 * Where Subaru-only values live in ECU memory. Addresses differ per ROM, so they're looked up by
 * the calibration ID (read from the ECU on connect, e.g. "LF75300H") or, for the simulator, the
 * SSM ROM ID. SSM addresses are 24-bit: the low 3 bytes of the RAM address (FFF8B3C8 -> F8B3C8).
 *
 * 2015-2018 WRX boost control: found from the ROM code (raytuned-defs/BOOST_LOGGING.md).
 * Every ROM keeps the values in one block with the same layout; only the start differs.
 * NOT yet checked on a running ECU.
 */
object SsmAddressBook {
    private val simulator = mapOf(
        "fbkc" to 0xFF8000, "flkc" to 0xFF8004, "dam" to 0xFF8008, "wgdc" to 0xFF800C, "targetBoost" to 0xFF8010,
    )

    /**
     * Standard Subaru SSM parameter addresses (3-byte), the same across every FA20DIT ROM, so no
     * per-calibration lookup is needed. Source: subaru-dit-defs FA20DIT_Logger.xml by Jengacat
     * (GPL-3.0, https://github.com/Jengacat/subaru-dit-defs). Verified in that project; not yet
     * checked by RayTuned on a running ECU.
     */
    private val fa20ditStd = mapOf(
        "ssmDam" to 0x0000F9, "ssmAf" to 0x000046, "ssmInj" to 0x000020, "ssmMafV" to 0x00001D,
        "ssmManRel" to 0x000024, "ssmIntakeCam" to 0x00003C, "ssmIntakeCam2" to 0x00003D,
        "ssmExhaustCam" to 0x000118, "ssmExhaustCam2" to 0x000119,
        "ssmFanDuty" to 0x00002F, "ssmAlternator" to 0x00003A, "ssmPurge" to 0x000032,
        "ssmEgr" to 0x000039, "ssmBrakeBoost" to 0x000104,
        "ssmFuelCorr" to 0x000009, "ssmEtc" to 0x0000FA,
        "ssmIntakeOcv1" to 0x000040, "ssmIntakeOcv2" to 0x000041,
        "ssmExhaustOcv1" to 0x00011C, "ssmExhaustOcv2" to 0x00011D,
    )

    /** Offsets inside the boost control block (from LF75300H, where every role was traced). */
    private val boostOffsets = mapOf(
        "boostError" to 0x00, "wgdcInitial" to 0x06, "boostFbI" to 0x0C, "wgdcMax" to 0x16,
        "boostFbP" to 0x1E, "boostFb" to 0x24, "targetBoost" to 0x2A, "wgdc" to 0x32,
    )

    /** Start of the boost block (low 24 bits of the RAM address) per calibration ID. */
    val boostBlock: Map<String, Int> = mapOf(
        "LF75200S" to 0xF8B322, "LF75300H" to 0xF8B396, "LF75300S" to 0xF8B396, "LF75301K" to 0xF8B396,
        "LF79002P" to 0xF8B9C2, "LF79100P" to 0xF8BA12, "LF79101P" to 0xF8BA12,
        "LF9C001P" to 0xF8C856, "LF9C100P" to 0xF8C856, "LF9C101P" to 0xF8C856,
        "LV9N100B" to 0xF8A770, "LV9N101C" to 0xF8A770, "LV9N101F" to 0xF8A770,
    )

    /** Where each known 2015-2020 WRX ROM keeps its 8-character calibration ID. */
    val calIdAddresses: Map<String, Int> = mapOf(
        "LF75200S" to 0x2D8D5, "LF75300H" to 0x2F7DD, "LF75300S" to 0x2F7DD, "LF75301K" to 0x2F7DD,
        "LF75400S" to 0x2F7DD, "LF75402S" to 0x2F7DD, "LF75403S" to 0x2F7DD, "LF75402H" to 0x2F7DD,
        "LF79002P" to 0x36BB9, "LF79100P" to 0x37C51, "LF79101P" to 0x37C51,
        "LF9C001P" to 0x38035, "LF9C100P" to 0x38035, "LF9C101P" to 0x38035,
        "LF9G001T" to 0x3B802,
        "LV9N100B" to 0x2AA20, "LV9N101C" to 0x2AA20, "LV9N101F" to 0x2AA20,
    )

    fun address(romId: String?, key: String, calId: String? = null): Int? {
        if (romId?.uppercase() == "53494D3031") return simulator[key] // Simulator (ROM ID "SIM01")
        fa20ditStd[key]?.let { return it } // standard SSM addresses, same across FA20DIT ROMs
        val block = calId?.let { boostBlock[it.uppercase()] } ?: return null
        val off = boostOffsets[key] ?: return null
        return block + off
    }
}
