package com.raytunes.protocol

import com.raytunes.transport.u
import kotlinx.coroutines.delay

/**
 * Detected phone Launch Control capability for the currently connected ECU.
 * A ROM has Kind B (`00 03 37..47`), Kind A (`00 03 48..4D`), or neither — never both.
 */
sealed class LaunchControlKind {
    /** Kind B: per-map launch control RPM (`00 03 37`–`00 03 47`, 1–4 maps). */
    data class PerMap(val state: LaunchRpmMaps.State) : LaunchControlKind()

    /** Kind A: single launch control RPM (`00 03 48`–`00 03 4D`). */
    data class Single(val state: LaunchRpm.State) : LaunchControlKind()

    /** Neither Kind B nor Kind A is present in this ROM. */
    data class Unsupported(val rawHex: String) : LaunchControlKind()

    companion object {
        /**
         * Probes Kind B (`337..33B`) first, then falls back to Kind A (`348..34D`).
         * Never writes anything.
         */
        suspend fun detect(ecu: EcuClient): LaunchControlKind =
            detect(request = { req -> ecu.request(req, LaunchRpm.REQUEST_TIMEOUT_MS) })

        suspend fun detect(
            request: suspend (ByteArray) -> ByteArray,
            pauseMs: suspend (Long) -> Unit = { delay(it) },
        ): LaunchControlKind {
            val kindB = LaunchRpmMaps(request, pauseMs).read()
            if (kindB.supported) return PerMap(kindB)
            val kindA = LaunchRpm(request, pauseMs).read()
            if (kindA.supported) return Single(kindA)
            return Unsupported(kindA.rawHex())
        }
    }
}

/**
 * Kind A: Reads and sets a single Launch Control RPM setpoint (`00 03 48`–`00 03 4D`) on
 * 2015–2021 manual WRX ECUs (rolling launch without maps, or earlier map-switching ROMs).
 *
 * Confirmed on a real 2020 WRX (`LF9G002T`).
 *
 * Safety invariant: writes are strictly restricted to addresses `00 03 48` (`value`) and
 * `00 03 49` (`check = 255 - value`), and are only allowed after [State.supported] passes.
 */
class LaunchRpm(
    private val request: suspend (ByteArray) -> ByteArray,
    private val pauseMs: suspend (Long) -> Unit = { delay(it) },
) {
    constructor(ecu: EcuClient) : this(
        request = { req -> ecu.request(req, REQUEST_TIMEOUT_MS) },
    )

    data class State(
        val value: Int,
        val check: Int,
        val now: Int,
        val rom: Int,
        val least: Int,
        val most: Int,
    ) {
        /** True only when the ROM reports sane min/max limits (`0x14 <= least < most <= 0xA0`). */
        val supported: Boolean get() = least >= MIN_VALID_LIMIT && most > least && most <= MAX_VALID_LIMIT

        /** Phone-stored RPM, or null if no valid paired value/check is stored. */
        val phoneRpm: Int?
            get() = if (supported && check == 255 - value && value in least..most) value * RPM_STEP else null

        /**
         * Currently active launch control RPM in the ECU, or null if `0xFF` (launch control off on active map).
         * Note: only valid while the engine is running.
         */
        val nowRpm: Int?
            get() = if (now == 0xFF) null else now * RPM_STEP

        /** True when the ECU reports `0xFF` (launch control disabled on the currently active map). */
        val mapLaunchOff: Boolean get() = now == 0xFF

        /** The ROM's built-in launch RPM (map 1 if map switching is active). */
        val romRpm: Int get() = rom * RPM_STEP

        /** Lowest RPM this tune accepts. */
        val leastRpm: Int get() = least * RPM_STEP

        /** Highest RPM this tune accepts. */
        val mostRpm: Int get() = most * RPM_STEP

        /** Raw 6-byte hex summary for diagnostics (e.g. `5A A5 5A 50 28 78`). */
        fun rawHex(): String = listOf(value, check, now, rom, least, most).joinToString(" ") { "%02X".format(it and 0xFF) }
    }

    /**
     * Reads all six launch control bytes (`00 03 48`..`00 03 4D`) one at a time via `0xA8`
     * so single-frame Bluetooth ELM327 adapters work identically to OBDX / OpenPort.
     */
    suspend fun read(): State {
        val b = IntArray(6)
        for (i in 0..5) {
            val low = (ADDR_VALUE_LOW + i).toByte()
            val r = request(byteArrayOf(SID_READ, 0x00, 0x00, ADDR_MID, low))
            if (r.size >= 3 && r.u(0) == 0x7F) {
                throw LaunchRpmException(formatNrc(r.u(1), r.u(2)))
            }
            if (r.size != 2 || r.u(0) != RESP_READ) {
                throw LaunchRpmException("Unexpected ECU answer reading launch control (0x${"%02X".format(low.toInt() and 0xFF)})")
            }
            b[i] = r.u(1)
        }
        return State(b[0], b[1], b[2], b[3], b[4], b[5])
    }

    /**
     * Writes a new launch RPM (rounded to nearest 50 RPM) or clears the phone override when [rpm] is null.
     * Caller must verify engine is running (> 500 RPM) and car is stopped (0 km/h) before calling.
     */
    suspend fun set(rpm: Int?): State {
        val before = read()
        if (!before.supported) {
            throw LaunchRpmException("This ROM doesn't have phone launch control enabled.")
        }
        val v = if (rpm == null) 0 else (rpm + RPM_STEP / 2) / RPM_STEP
        if (rpm != null && v !in before.least..before.most) {
            throw LaunchRpmException("Requested RPM is outside this tune's allowed range (${before.leastRpm}–${before.mostRpm} RPM).")
        }
        val checkByte = if (rpm == null) 0 else 255 - v
        writeByte(ADDR_VALUE_LOW, v)
        writeByte(ADDR_CHECK_LOW, checkByte)
        pauseMs(VERIFY_DELAY_MS)
        val after = read()
        val expectedPhoneRpm = if (rpm == null) null else v * RPM_STEP
        if (after.phoneRpm != expectedPhoneRpm) {
            throw LaunchRpmException("The ECU didn't keep the new launch RPM (read back ${after.rawHex()}). Try again.")
        }
        return after
    }

    private suspend fun writeByte(low: Int, value: Int) {
        // Hard safety guard: Kind A may ONLY write 00 03 48 and 00 03 49.
        require(low == ADDR_VALUE_LOW || low == ADDR_CHECK_LOW) {
            "Refusing to write non-Kind-A launch address 00 03 ${"%02X".format(low)}"
        }
        require(value in 0..0xFF) { "Byte value out of range: $value" }
        val r = request(byteArrayOf(SID_WRITE, 0x00, ADDR_MID, low.toByte(), value.toByte()))
        if (r.size >= 3 && r.u(0) == 0x7F) {
            throw LaunchRpmException(formatNrc(r.u(1), r.u(2)))
        }
        if (r.size != 2 || r.u(0) != RESP_WRITE || r.u(1) != value) {
            throw LaunchRpmException("The ECU refused or didn't store the byte at 00 03 ${"%02X".format(low)}")
        }
    }

    companion object {
        internal const val SID_READ: Byte = 0xA8.toByte()
        internal const val RESP_READ = 0xE8
        internal const val SID_WRITE: Byte = 0xB8.toByte()
        internal const val RESP_WRITE = 0xF8
        internal const val ADDR_MID: Byte = 0x03
        const val ADDR_VALUE_LOW = 0x48
        const val ADDR_CHECK_LOW = 0x49
        const val RPM_STEP = 50
        const val MIN_VALID_LIMIT = 0x14 // 1,000 RPM
        const val MAX_VALID_LIMIT = 0xA0 // 8,000 RPM
        const val VERIFY_DELAY_MS = 100L
        const val REQUEST_TIMEOUT_MS = 1000L

        internal fun formatNrc(sid: Int, nrc: Int): String = when {
            sid == 0xB8 && nrc == 0x12 -> "The ECU didn't keep the value (NRC 0x12). Try again."
            sid == 0xB8 && nrc == 0x13 -> "ECU rejected the write format or address (NRC 0x13)."
            else -> "ECU refused request 0x${"%02X".format(sid)} (NRC 0x${"%02X".format(nrc)})."
        }
    }
}

/**
 * Kind B: Reads and sets per-map Launch Control RPM setpoints (`00 03 37`–`00 03 47`) on
 * 2015–2021 manual WRX ECUs running map switching with per-map phone Launch Control.
 *
 * Safety invariant: writes are strictly restricted to addresses `00 03 40`–`00 03 47`
 * (and only for `map in 1..maps` after [State.supported] passes). Never writes `348`/`349`.
 */
class LaunchRpmMaps(
    private val request: suspend (ByteArray) -> ByteArray,
    private val pauseMs: suspend (Long) -> Unit = { delay(it) },
) {
    constructor(ecu: EcuClient) : this(
        request = { req -> ecu.request(req, LaunchRpm.REQUEST_TIMEOUT_MS) },
    )

    data class MapRpm(val value: Int, val check: Int, val rom: Int)

    data class State(
        val maps: Int,
        val map: Int,
        val now: Int,
        val least: Int,
        val most: Int,
        val each: List<MapRpm>,
    ) {
        val supported: Boolean
            get() = maps in 1..4 && least >= LaunchRpm.MIN_VALID_LIMIT && most > least && most <= LaunchRpm.MAX_VALID_LIMIT

        /** Currently active launch control RPM in the ECU, or null if `0xFF` (off on active map). Valid while engine runs. */
        val nowRpm: Int? get() = if (now == 0xFF) null else now * LaunchRpm.RPM_STEP

        val mapLaunchOff: Boolean get() = now == 0xFF

        val leastRpm: Int get() = least * LaunchRpm.RPM_STEP

        val mostRpm: Int get() = most * LaunchRpm.RPM_STEP

        /** True when map [m] (1..maps) has launch control disabled in the ROM (`0xFF`). */
        fun off(m: Int): Boolean = each.getOrNull(m - 1)?.rom == 0xFF

        /** Phone-stored RPM for map [m] (1..maps), or null if no valid paired value/check is stored. */
        fun phoneRpm(m: Int): Int? {
            val e = each.getOrNull(m - 1) ?: return null
            return if (supported && e.check == 255 - e.value && e.value in least..most) e.value * LaunchRpm.RPM_STEP else null
        }

        /** ROM's own launch RPM for map [m] (1..maps), or null if off (`0xFF`). */
        fun romRpm(m: Int): Int? {
            val e = each.getOrNull(m - 1) ?: return null
            return if (e.rom == 0xFF) null else e.rom * LaunchRpm.RPM_STEP
        }

        /** Effective launch RPM for map [m] (1..maps): phone override if valid, else ROM default, or null if off in ROM. */
        fun rpm(m: Int): Int? = if (off(m)) null else phoneRpm(m) ?: romRpm(m)

        /** Compact diagnostic summary of header bytes `337..33B`. */
        fun headerHex(): String = listOf(maps, map, now, least, most).joinToString(" ") { "%02X".format(it and 0xFF) }
    }

    private suspend fun readByte(number: Int): Int {
        val r = request(byteArrayOf(LaunchRpm.SID_READ, 0x00, 0x00, (number shr 8).toByte(), number.toByte()))
        if (r.size >= 3 && r.u(0) == 0x7F) {
            throw LaunchRpmException(LaunchRpm.formatNrc(r.u(1), r.u(2)))
        }
        if (r.size != 2 || r.u(0) != LaunchRpm.RESP_READ) {
            throw LaunchRpmException("Unexpected ECU answer reading 0x${"%04X".format(number)}")
        }
        return r.u(1)
    }

    suspend fun read(): State {
        val maps = readByte(0x337)
        val activeMap = readByte(0x338)
        val now = readByte(0x339)
        val least = readByte(0x33A)
        val most = readByte(0x33B)
        val header = State(maps, activeMap, now, least, most, emptyList())
        if (!header.supported) return header
        val perMap = (0 until maps).map { i ->
            val v = readByte(0x340 + 2 * i)
            val c = readByte(0x341 + 2 * i)
            val rom = readByte(0x33C + i)
            MapRpm(v, c, rom)
        }
        return header.copy(each = perMap)
    }

    /**
     * Writes a new launch RPM for [map] (`1..maps`), or clears that map's phone override when [rpm] is null.
     * Caller must verify engine is running (> 500 RPM) and car is stopped (0 km/h) before calling.
     */
    suspend fun set(map: Int, rpm: Int?): State {
        val before = read()
        if (!before.supported) {
            throw LaunchRpmException("This ROM doesn't have per-map phone launch control enabled.")
        }
        if (map !in 1..before.maps) {
            throw LaunchRpmException("This tune only has ${before.maps} map(s) (requested Map $map).")
        }
        val v = if (rpm == null) 0 else (rpm + LaunchRpm.RPM_STEP / 2) / LaunchRpm.RPM_STEP
        if (rpm != null && v !in before.least..before.most) {
            throw LaunchRpmException("Requested RPM is outside this tune's allowed range (${before.leastRpm}–${before.mostRpm} RPM).")
        }
        val checkByte = if (rpm == null) 0 else 255 - v
        writeMapByte(map, part = 0, value = v)
        writeMapByte(map, part = 1, value = checkByte)
        pauseMs(LaunchRpm.VERIFY_DELAY_MS)
        val after = read()
        val expectedPhoneRpm = if (rpm == null) null else v * LaunchRpm.RPM_STEP
        if (after.phoneRpm(map) != expectedPhoneRpm) {
            throw LaunchRpmException("The ECU didn't keep Map $map's launch RPM (header ${after.headerHex()}). Try again.")
        }
        return after
    }

    /** Clears all phone overrides (`1..maps`) back to each map's ROM default. */
    suspend fun resetAll(): State {
        val before = read()
        if (!before.supported) {
            throw LaunchRpmException("This ROM doesn't have per-map phone launch control enabled.")
        }
        for (m in 1..before.maps) {
            writeMapByte(m, part = 0, value = 0)
            writeMapByte(m, part = 1, value = 0)
        }
        pauseMs(LaunchRpm.VERIFY_DELAY_MS)
        val after = read()
        for (m in 1..after.maps) {
            if (after.phoneRpm(m) != null) {
                throw LaunchRpmException("The ECU didn't clear Map $m's phone override. Try again.")
            }
        }
        return after
    }

    private suspend fun writeMapByte(map: Int, part: Int, value: Int) {
        // Hard safety guard: Kind B may ONLY write 00 03 40..00 03 47.
        require(map in 1..4 && part in 0..1 && value in 0..0xFF) {
            "Invalid Kind B write target: map=$map part=$part value=$value"
        }
        val number = 0x340 + 2 * (map - 1) + part
        require(number in 0x340..0x347) { "Refusing to write non-Kind-B address 0x${"%04X".format(number)}" }
        val r = request(byteArrayOf(LaunchRpm.SID_WRITE, 0x00, LaunchRpm.ADDR_MID, (number and 0xFF).toByte(), value.toByte()))
        if (r.size >= 3 && r.u(0) == 0x7F) {
            throw LaunchRpmException(LaunchRpm.formatNrc(r.u(1), r.u(2)))
        }
        if (r.size != 2 || r.u(0) != LaunchRpm.RESP_WRITE || r.u(1) != value) {
            throw LaunchRpmException("The ECU refused or didn't store the byte at 00 03 ${"%02X".format(number and 0xFF)}")
        }
    }
}

class LaunchRpmException(message: String) : Exception(message)
