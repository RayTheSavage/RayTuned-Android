package com.raytunes.protocol

import com.raytunes.transport.u
import com.raytunes.vehicle.Platform
import kotlinx.coroutines.delay

/**
 * Detected phone Launch Control capability for the currently connected ECU.
 * - 2013–2020 manual BRZ / FR-S / 86 (`ZA1*` / `BRZ_GEN1`): Kind C (`0x23`/`0x3D`) only.
 * - 2015–2021 manual WRX: Kind B (`00 03 37..47`) or Kind A (`00 03 48..4D`).
 */
sealed class LaunchControlKind {
    /** Kind C: per-map launch control RPM on 2013–2020 manual BRZ / FR-S / 86 (`0x23`/`0x3D`, 1–4 maps). */
    data class BrzPerMap(val found: LaunchRpmBrz.Found) : LaunchControlKind()

    /** Kind B: per-map launch control RPM on 2015–2021 manual WRX (`00 03 37`–`00 03 47`, 1–4 maps). */
    data class PerMap(val state: LaunchRpmMaps.State) : LaunchControlKind()

    /** Kind A: single launch control RPM on 2015–2021 manual WRX (`00 03 48`–`00 03 4D`). */
    data class Single(val state: LaunchRpm.State) : LaunchControlKind()

    /** Neither Kind C, Kind B, nor Kind A is present in this ROM. */
    data class Unsupported(val rawHex: String) : LaunchControlKind()

    companion object {
        fun isBrzPlatform(platform: Platform?, calId: String?): Boolean =
            platform == Platform.BRZ_GEN1 || calId?.startsWith("ZA1", ignoreCase = true) == true

        /**
         * Probes Kind C ONLY on BRZ / FR-S / 86 (`BRZ_GEN1` or `ZA1*` CalID), and Kind B -> Kind A
         * ONLY on all other cars. Never sends `0x23`/`0x3D` to a WRX or `0xA8`/`0xB8` to a BRZ.
         * Never writes anything.
         */
        suspend fun detect(
            ecu: EcuClient,
            platform: Platform? = null,
            calId: String? = null,
        ): LaunchControlKind = detect(
            request = { req -> ecu.request(req, LaunchRpm.REQUEST_TIMEOUT_MS) },
            platform = platform,
            calId = calId,
        )

        suspend fun detect(
            request: suspend (ByteArray) -> ByteArray,
            pauseMs: suspend (Long) -> Unit = { delay(it) },
            platform: Platform? = null,
            calId: String? = null,
        ): LaunchControlKind {
            if (isBrzPlatform(platform, calId)) {
                val found = LaunchRpmBrz(request, pauseMs).read()
                return if (found != null) BrzPerMap(found) else Unsupported("Not enabled")
            }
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
            sid == 0x3D && nrc == 0x33 -> "ECU refused the write address (NRC 0x33). Nothing was written."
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

/**
 * Kind C: Reads and sets per-map Launch Control RPM setpoints on 2013–2020 manual
 * BRZ / FR-S / 86 ECUs (Denso SH72531, `ZA1*`) using UDS `0x23` (ReadMemoryByAddress)
 * and `0x3D` (WriteMemoryByAddress) with no security unlock (`0x27`).
 *
 * Reuses [LaunchRpmMaps.State] so the per-map UI card is shared cleanly with Kind B.
 *
 * Safety invariant: writes are strictly restricted to the 8 bytes `KEPT + 4..KEPT + 11`
 * (2 bytes per map: `value`, `check`) where `KEPT` was validated in `0xFFF80000..0xFFF83FF0`
 * (16-byte aligned) and the settings magic (`5A C3 A5 3C` + `3C 96`) matched on this connection.
 */
class LaunchRpmBrz(
    private val request: suspend (ByteArray) -> ByteArray,
    private val pauseMs: suspend (Long) -> Unit = { delay(it) },
) {
    constructor(ecu: EcuClient) : this(
        request = { req -> ecu.request(req, LaunchRpm.REQUEST_TIMEOUT_MS) },
    )

    data class Found(
        val state: LaunchRpmMaps.State,
        val kept: Long,
        val startsOnLastMap: Boolean,
    ) {
        fun keptHex(): String = "%08X".format(kept)
    }

    /** Returns null when the ECU refuses `0x23` with NRC `0x31` or `0x33` (option not in ROM). */
    private suspend fun readMemory(address: Long, length: Int): ByteArray? {
        val r = request(byteArrayOf(0x23, 0x14) + addrBytes(address) + length.toByte())
        if (r.size >= 3 && r.u(0) == 0x7F && r.u(1) == 0x23 && r.u(2) in listOf(0x31, 0x33)) return null
        if (r.size >= 3 && r.u(0) == 0x7F) throw LaunchRpmException(LaunchRpm.formatNrc(r.u(1), r.u(2)))
        if (r.size != length + 1 || r.u(0) != 0x63) {
            throw LaunchRpmException("Unexpected ECU answer reading 0x${"%08X".format(address)}")
        }
        return r.copyOfRange(1, r.size)
    }

    /** Reads settings, per-map ROM limits, live map/now, and KEPT phone values. Returns null if not supported. Never writes. */
    suspend fun read(): Found? {
        val s = readMemory(SETTINGS_ADDR, 0x30) ?: return null
        val kept = ((s.u(0x28).toLong() shl 24) or
            (s.u(0x29).toLong() shl 16) or
            (s.u(0x2A).toLong() shl 8) or
            s.u(0x2B).toLong()) and 0xFFFFFFFFL
        val header = LaunchRpmMaps.State(
            maps = s.u(0x09),
            map = 0,
            now = 0,
            least = s.u(0x24),
            most = s.u(0x25),
            each = emptyList(),
        )
        val magicOk = s.u(0) == 0x5A && s.u(1) == 0xC3 && s.u(2) == 0xA5 && s.u(3) == 0x3C &&
            s.u(0x20) == 0x3C && s.u(0x21) == 0x96
        if (!magicOk || !header.supported || kept !in KEPT_MIN until KEPT_MAX || kept % 16L != 0L) {
            return null
        }

        val rom = readMemory(EACH_MAP_ADDR, 0x40) ?: return null
        val now = readMemory(NOW_ADDR, 4) ?: return null
        val k = readMemory(kept, 16) ?: return null

        val each = (0 until header.maps).map { m ->
            val raw = (rom.u(16 * m) shl 8) or rom.u(16 * m + 1)
            val romByte = if (raw >= REV_LIMIT_RAW) 0xFF else rom.u(16 * m)
            LaunchRpmMaps.MapRpm(
                value = k.u(4 + 2 * m),
                check = k.u(5 + 2 * m),
                rom = romByte,
            )
        }
        return Found(
            state = header.copy(map = now.u(3), now = now.u(2), each = each),
            kept = kept,
            startsOnLastMap = s.u(0x1B) != 0,
        )
    }

    /**
     * Writes a new launch RPM for [map] (`1..maps`), or clears that map's phone override when [rpm] is null.
     * Caller must verify engine is running (> 500 RPM) and car is stopped (0 km/h) before calling.
     */
    suspend fun set(map: Int, rpm: Int?): Found {
        val before = read() ?: throw LaunchRpmException("This ROM doesn't have phone launch control enabled.")
        val st = before.state
        if (map !in 1..st.maps) throw LaunchRpmException("This tune only has ${st.maps} map(s) (requested Map $map).")
        if (st.off(map)) throw LaunchRpmException("Launch control is off on Map $map in this tune.")
        val v = if (rpm == null) 0 else (rpm + LaunchRpm.RPM_STEP / 2) / LaunchRpm.RPM_STEP
        if (rpm != null && v !in st.least..st.most) {
            throw LaunchRpmException("Requested RPM is outside this tune's allowed range (${st.leastRpm}–${st.mostRpm} RPM).")
        }
        writeMapPair(before.kept, map, v, if (rpm == null) 0 else 255 - v)
        pauseMs(LaunchRpm.VERIFY_DELAY_MS)
        val after = read() ?: throw LaunchRpmException("The ECU stopped answering after the write. Read it again.")
        val expected = if (rpm == null) null else v * LaunchRpm.RPM_STEP
        if (after.state.phoneRpm(map) != expected) {
            throw LaunchRpmException("The ECU didn't keep Map $map's launch RPM. Try again.")
        }
        return after
    }

    /** Clears all phone overrides (`1..maps`) back to each map's ROM default. */
    suspend fun resetAll(): Found {
        val before = read() ?: throw LaunchRpmException("This ROM doesn't have phone launch control enabled.")
        val st = before.state
        for (m in 1..st.maps) {
            writeMapPair(before.kept, m, 0, 0)
        }
        pauseMs(LaunchRpm.VERIFY_DELAY_MS)
        val after = read() ?: throw LaunchRpmException("The ECU stopped answering after reset. Read it again.")
        for (m in 1..after.state.maps) {
            if (after.state.phoneRpm(m) != null) {
                throw LaunchRpmException("The ECU didn't clear Map $m's phone override. Try again.")
            }
        }
        return after
    }

    private suspend fun writeMapPair(kept: Long, map: Int, value: Int, check: Int) {
        // Hard safety guard: ONLY the 8 bytes at KEPT + 4..KEPT + 11 can ever be written.
        require(kept in KEPT_MIN until KEPT_MAX && kept % 16L == 0L && map in 1..4) {
            "Refusing invalid Kind C write target: kept=0x${"%08X".format(kept)} map=$map"
        }
        require((value == 0 && check == 0) || (value in 1..254 && check == 255 - value)) {
            "Refusing invalid value/check pair: value=$value check=$check"
        }
        val targetAddr = kept + 4L + 2L * (map - 1)
        require(targetAddr in (kept + 4L)..(kept + 10L)) { "Target address out of phone launch block" }
        val at = addrBytes(targetAddr)
        val r = request(byteArrayOf(0x3D, 0x14) + at + byteArrayOf(0x02, value.toByte(), check.toByte()))
        if (r.size >= 3 && r.u(0) == 0x7F) throw LaunchRpmException(LaunchRpm.formatNrc(r.u(1), r.u(2)))
        val expected = byteArrayOf(0x7D, 0x14) + at + byteArrayOf(0x02)
        if (!r.contentEquals(expected)) {
            throw LaunchRpmException("The ECU didn't accept the write for Map $map.")
        }
    }

    private fun addrBytes(a: Long): ByteArray = byteArrayOf(
        ((a ushr 24) and 0xFF).toByte(),
        ((a ushr 16) and 0xFF).toByte(),
        ((a ushr 8) and 0xFF).toByte(),
        (a and 0xFF).toByte(),
    )

    companion object {
        const val SETTINGS_ADDR = 0x000E5700L
        const val EACH_MAP_ADDR = 0x000E5740L
        const val NOW_ADDR = 0xFFF8FF98L
        const val KEPT_MIN = 0xFFF80000L
        const val KEPT_MAX = 0xFFF84000L
        const val REV_LIMIT_RAW = 0x9500 // 7,450 RPM * 5.12
    }
}

class LaunchRpmException(message: String) : Exception(message)
