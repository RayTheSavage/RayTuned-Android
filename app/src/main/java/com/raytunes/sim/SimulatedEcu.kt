package com.raytunes.sim

import com.raytunes.transport.u
import java.io.ByteArrayOutputStream
import java.util.Random
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fake engine computer. Repeats a 20 second loop:
 *   0-4 s   stopped at idle (0 mph), so the drag timer can arm
 *   4-8 s   pulling away at ~2200 rpm, 0 to 40 mph
 *   8-14 s  full-throttle pull from 2500 to 6500 rpm, ~18 psi boost, 40 to 105 mph
 *   14-20 s coasting and braking back to a stop
 * Every loop is a standing-start run for the Timer tab (0-60, 1/4 mile...).
 * It answers standard OBD-II requests and the Subaru SSM "init" request.
 * It also has check engine problems for testing the Codes screen (see "test problems").
 */
enum class LaunchControlMode { SINGLE, PER_MAP, NONE, BRZ_PER_MAP, BRZ_NONE }

class SimulatedEcu(
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** The pretend ECU's flash ROM, for SSM memory reads (0xA0). Null = refuse memory reads. */
    private val rom: (() -> ByteArray)? = null,
    /** Selects Kind A (SINGLE), Kind B (PER_MAP), Kind C (BRZ_PER_MAP / BRZ_NONE), or NONE. */
    var launchMode: LaunchControlMode = LaunchControlMode.PER_MAP,
    /** Number of maps in Kind B / Kind C mode (1..4). */
    var launchMapCount: Int = 4,
    /** Currently active map in Kind B / Kind C mode (1..launchMapCount). */
    var activeLaunchMap: Int = 1,
    /** When true, `00 03 30..35` answer with [flexFuelBytes]; when false, all 0xFF. */
    var flexFuelSupported: Boolean = false,
    /** BRZ / FR-S / 86: when true, `23 14 00 0E E0 00 04` returns magic `3C A5 C3 5A` and `23 14 FF F8 FF B6 06` returns [flexFuelBytes]. */
    var brzFlexFuelSupported: Boolean = false,
    /** Kind C (BRZ) KEPT RAM address (default 2020 ZA1JV00C: 0xFFF81D70). */
    var brzKeptAddr: Long = 0xFFF81D70L,
    /** Kind C (BRZ): when false, `FFF8FF98` returns `00 00 00 00` (engine off). */
    var brzEngineRunning: Boolean = true,
    /** Kind C (BRZ): byte 0x1B in settings (`01` = starts on last map, `00` = always map 1). */
    var brzStartsOnLastMap: Boolean = true,
    /** Kind C (BRZ_NONE): simulates an unlocked ECU without the phone option returning non-magic bytes. */
    var brzUnlockedWithoutOption: Boolean = false,
) {

    companion object {
        const val REQUEST_ID = 0x7E0
        const val RESPONSE_ID = 0x7E8
        const val VIN = "JF1VA1A60G9SIM001" // fake 2016 WRX VIN (2015–2018 ECU, so tuning screens apply)
        val SUPPORTED = setOf(
            0x01, 0x04, 0x05, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11,
            0x15, 0x1F, 0x23, 0x2F, 0x31, 0x33, 0x34, 0x3C, 0x42, 0x43, 0x44, 0x45, 0x46, 0x49, 0x4C, 0x5C,
        )
    }

    data class Snapshot(
        val rpm: Double, val load: Double, val throttle: Double, val pedal: Double,
        val mapKpa: Double, val baroKpa: Double, val timing: Double, val maf: Double,
        val lambda: Double, val cmdLambda: Double, val stft: Double, val ltft: Double,
        val railKpa: Double, val coolantC: Double, val iatC: Double, val oilC: Double,
        val ambientC: Double, val speedKmh: Double, val volts: Double,
        // Extra values (defaults are cruise-like)
        val o2rearV: Double = 0.68, val fuelLevel: Double = 62.0, val catC: Double = 620.0,
        val wgdc: Double = 0.0, val targetBoostPsi: Double = -6.0,
        val fbkc: Double = 0.0, val flkc: Double = 0.0, val dam: Double = 1.0,
    )

    private val startMs = clock()
    private val random = Random(42)

    fun handle(req: ByteArray): ByteArray {
        if (req.isEmpty()) return bytes(0x7F, 0x00, 0x13)
        return when (req.u(0)) {
            0x01 -> mode01(req)
            0x09 -> if (req.size >= 2 && req.u(1) == 0x02) {
                bytes(0x49, 0x02, 0x01) + VIN.toByteArray(Charsets.US_ASCII)
            } else {
                bytes(0x7F, 0x09, 0x12)
            }
            // SSM init: FF, 3 id bytes, 5-byte ROM id ("SIM01"), capability bytes
            0xA8 -> ssmRead(req)
            0xB8 -> ssmWrite(req)
            0x23 -> udsReadMemory(req)
            0x3D -> udsWriteMemory(req)
            0xA0 -> romRead(req)
            0xBF -> bytes(0xFF, 0xA2, 0x10, 0x11, 0x53, 0x49, 0x4D, 0x30, 0x31) + ByteArray(8) { 0xFF.toByte() }
            0x02 -> freezeFrame(req)
            0x03 -> codeList(0x43, stored)
            0x07 -> codeList(0x47, pending)
            0x0A -> codeList(0x4A, permanent)
            0x04 -> {
                // Clearing: light off, stored/pending gone, readiness tests reset.
                // Permanent codes stay (like a real car).
                stored.clear()
                pending.clear()
                freeze = null
                monitorsIncomplete = true
                bytes(0x44)
            }
            else -> bytes(0x7F, req.u(0), 0x11)
        }
    }

    // ---- test problems: reset every time you connect to the simulator ----------------

    /** Underboost and a cylinder 1 misfire are stored (light on). Lean condition is pending. */
    private val stored = mutableListOf("P0299", "P0301")
    private val pending = mutableListOf("P0171")
    private val permanent = listOf("P0299")
    private var monitorsIncomplete = false

    // ---- phone launch control RAM state (Kind A: 348..34D, Kind B: 337..347) -------
    private var launchValue: Int = 0x00
    private var launchCheck: Int = 0x00
    private val launchRom: Int = 0x50   // 4,000 RPM
    private val launchLeast: Int = 0x28 // 2,000 RPM
    private val launchMost: Int = 0x78  // 6,000 RPM

    // Kind B per-map values (maps 1..4): ROM defaults 4000, 4200, 4400, 4600 RPM (0x50, 0x54, 0x58, 0x5C).
    val launchMapRom: IntArray = intArrayOf(0x50, 0x54, 0x58, 0x5C)
    private val launchMapVal: IntArray = intArrayOf(0x00, 0x00, 0x00, 0x00)
    private val launchMapChk: IntArray = intArrayOf(0x00, 0x00, 0x00, 0x00)

    // Kind C (BRZ) 16-bit ROM launch limits (rpm * 5.12): default 0x5000, 0x5400, 0x5800, 0x5C00 (>= 0x9500 = off).
    val brzMapRomRaw: IntArray = intArrayOf(0x5000, 0x5400, 0x5800, 0x5C00)
    private val brzMapVal: IntArray = intArrayOf(0x00, 0x00, 0x00, 0x00)
    private val brzMapChk: IntArray = intArrayOf(0x00, 0x00, 0x00, 0x00)

    // Read-only Flex Fuel RAM state (00 03 30..35): default 20% ethanol, good, 49% mix, 1.29 V, +4% fuel, slot 0.
    val flexFuelBytes: IntArray = intArrayOf(0x14, 0x01, 0x31, 0x42, 0x68, 0x00)

    private fun launchNowSingleByte(): Int =
        if (launchCheck == 255 - launchValue && launchValue in launchLeast..launchMost) launchValue else launchRom

    private fun launchNowPerMapByte(): Int {
        val idx = (activeLaunchMap - 1).coerceIn(0, 3)
        val romByte = launchMapRom[idx]
        if (romByte == 0xFF) return 0xFF
        val v = launchMapVal[idx]
        val c = launchMapChk[idx]
        return if (c == 255 - v && v in launchLeast..launchMost) v else romByte
    }

    /** Engine snapshot from when P0299 (underboost) was set: a pull that only made ~11 psi. */
    private var freeze: Snapshot? = Snapshot(
        rpm = 4800.0, load = 88.0, throttle = 100.0, pedal = 100.0, mapKpa = 177.0, baroKpa = 101.0,
        timing = 9.0, maf = 160.0, lambda = 0.79, cmdLambda = 0.78, stft = 0.0, ltft = 2.3,
        railKpa = 14000.0, coolantC = 92.0, iatC = 38.0, oilC = 98.0, ambientC = 24.0,
        speedKmh = 88.0, volts = 14.1,
    )

    /** Mode 01 PID 01: light status, code count, readiness monitors. */
    private fun status(): ByteArray {
        val a = (if (stored.isNotEmpty()) 0x80 else 0x00) or stored.size
        // Misfire/fuel/components supported; catalyst, EVAP, O2, O2 heater supported.
        return bytes(a, 0x07, 0x65, if (monitorsIncomplete) 0x65 else 0x00)
    }

    private fun codeList(responseSid: Int, codes: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(responseSid)
        out.write(codes.size)
        codes.forEach { out.write(encodeDtc(it), 0, 2) }
        return out.toByteArray()
    }

    private fun freezeFrame(req: ByteArray): ByteArray {
        val ff = freeze ?: return bytes(0x7F, 0x02, 0x12)
        if (req.size < 2) return bytes(0x7F, 0x02, 0x13)
        val pid = req.u(1)
        val data = if (pid == 0x02) encodeDtc("P0299") else encode(pid, ff) ?: return bytes(0x7F, 0x02, 0x12)
        return bytes(0x42, pid, 0x00) + data
    }

    /** "P0301" -> two raw bytes (the reverse of Diagnostics.decode). */
    private fun encodeDtc(code: String): ByteArray {
        val letter = "PCBU".indexOf(code[0])
        val hi = (letter shl 6) or (code[1].digitToInt() shl 4) or code[2].digitToInt(16)
        return bytes(hi, code.substring(3, 5).toInt(16))
    }

    private fun mode01(req: ByteArray): ByteArray {
        val s = snapshot()
        val out = ByteArrayOutputStream()
        out.write(0x41)
        for (i in 1 until req.size) {
            val pid = req.u(i)
            val data = if (pid % 0x20 == 0) supportMask(pid) else encode(pid, s)
            if (data != null) {
                out.write(pid)
                out.write(data, 0, data.size)
            }
        }
        return if (out.size() > 1) out.toByteArray() else bytes(0x7F, 0x01, 0x12)
    }

    private fun supportMask(base: Int): ByteArray? {
        val inRange = SUPPORTED.filter { it in (base + 1)..(base + 0x20) }
        val more = SUPPORTED.any { it > base + 0x20 }
        if (inRange.isEmpty() && !more) return null
        val mask = ByteArray(4)
        val bits = inRange + (if (more) listOf(base + 0x20) else emptyList())
        for (pid in bits) {
            val idx = pid - base - 1
            mask[idx / 8] = (mask[idx / 8].toInt() or (0x80 shr (idx % 8))).toByte()
        }
        return mask
    }

    /** Road speed over the 20 s loop: stopped, pull away, the pull, slow to a stop. */
    private fun speedKmh(t: Double): Double {
        val mph = when {
            t < 4.0 -> 0.0
            t < 8.0 -> 40.0 * (t - 4.0) / 4.0
            t < 14.0 -> 40.0 + 65.0 * (t - 8.0) / 6.0
            else -> 105.0 * (1.0 - (t - 14.0) / 6.0)
        }
        return mph.coerceAtLeast(0.0) * 1.609344
    }

    fun snapshot(): Snapshot {
        val t = ((clock() - startMs) % 20_000L) / 1000.0
        fun n(scale: Double) = random.nextGaussian() * scale
        val baro = 101.0
        return when {
            t < 4.0 -> Snapshot(
                rpm = 800 + n(10.0), load = 18 + n(0.5), throttle = 0.0, pedal = 0.0,
                mapKpa = 33 + n(0.5), baroKpa = baro, timing = 12 + n(0.5), maf = 4 + n(0.1),
                lambda = 1.0 + n(0.01), cmdLambda = 1.0, stft = n(2.0), ltft = 2.3,
                railKpa = 4000 + n(50.0), coolantC = 90.0, iatC = 32.0, oilC = 95.0,
                ambientC = 24.0, speedKmh = 0.0, volts = 14.3 + n(0.02),
            )
            t < 8.0 -> Snapshot(
                rpm = 2200 + n(15.0), load = 28 + n(1.0), throttle = 14 + n(0.3), pedal = 15 + n(0.3),
                mapKpa = 55 + n(1.0), baroKpa = baro, timing = 26 + n(0.5), maf = 14 + n(0.3),
                lambda = 1.0 + n(0.01), cmdLambda = 1.0, stft = n(2.0), ltft = 2.3,
                railKpa = 4000 + n(50.0), coolantC = 90.0, iatC = 32.0, oilC = 95.0,
                ambientC = 24.0, speedKmh = speedKmh(t), volts = 14.2 + n(0.02),
            )
            t < 14.0 -> {
                val f = (t - 8.0) / 6.0
                val spool = min(1.0, f * 3)
                val rpm = 2500 + 4000 * f
                Snapshot(
                    rpm = rpm + n(10.0), load = 60 + 35 * spool, throttle = 100.0, pedal = 100.0,
                    mapKpa = baro + spool * 124 - 15 * f + n(1.5), baroKpa = baro,
                    timing = 6 + 8 * f + n(0.5), maf = 30 + 200 * f + n(2.0),
                    lambda = 0.80 - 0.03 * spool + n(0.01), cmdLambda = 0.78, stft = 0.0, ltft = 2.3,
                    railKpa = 12000 + 3000 * spool + n(100.0), coolantC = 92.0, iatC = 32 + 6 * f,
                    oilC = 97.0, ambientC = 24.0, speedKmh = speedKmh(t), volts = 14.1 + n(0.02),
                    o2rearV = 0.82, catC = 700 + 150 * f,
                    wgdc = 35 + 45 * spool - 10 * f, targetBoostPsi = 18.0 * spool,
                    // A little knock around 4300 rpm, so there's something to find in a log.
                    fbkc = if (rpm in 4100.0..4500.0) -1.41 else 0.0,
                    flkc = if (rpm in 3800.0..4800.0) -1.05 else 0.0,
                )
            }
            else -> {
                val f = (t - 14.0) / 6.0
                val rpm = 6500 - 4300 * f
                Snapshot(
                    rpm = rpm + n(10.0), load = 12.0, throttle = 0.0, pedal = 0.0,
                    mapKpa = 30 + n(1.0), baroKpa = baro, timing = 30 + n(0.5), maf = 6 + n(0.3),
                    lambda = 1.6, cmdLambda = 1.6, stft = 0.0, ltft = 2.3,
                    railKpa = 5000 + n(50.0), coolantC = 92.0, iatC = 36.0, oilC = 97.0,
                    ambientC = 24.0, speedKmh = speedKmh(t), volts = 14.3 + n(0.02),
                    o2rearV = 0.1, catC = 760 - 100 * f, targetBoostPsi = -10.0,
                )
            }
        }
    }

    private fun encode(pid: Int, s: Snapshot): ByteArray? = when (pid) {
        0x01 -> status()
        0x04 -> b1(s.load * 255 / 100)
        0x05 -> b1(s.coolantC + 40)
        0x06 -> b1(s.stft * 128 / 100 + 128)
        0x07 -> b1(s.ltft * 128 / 100 + 128)
        0x0B -> b1(s.mapKpa)
        0x0C -> b2(s.rpm * 4)
        0x0D -> b1(s.speedKmh)
        0x0E -> b1((s.timing + 64) * 2)
        0x0F -> b1(s.iatC + 40)
        0x10 -> b2(s.maf * 100)
        0x11 -> b1(s.throttle * 255 / 100)
        0x23 -> b2(s.railKpa / 10)
        0x33 -> b1(s.baroKpa)
        0x34 -> b2(s.lambda * 32768) + b2(128.0 * 256)
        0x42 -> b2(s.volts * 1000)
        0x44 -> b2(s.cmdLambda * 32768)
        0x46 -> b1(s.ambientC + 40)
        0x49 -> b1(s.pedal * 255 / 100)
        0x5C -> b1(s.oilC + 40)
        0x15 -> b1(s.o2rearV * 200) + b1(255.0)
        0x1F -> b2((clock() - startMs) / 1000.0)
        0x2F -> b1(s.fuelLevel * 255 / 100)
        0x31 -> b2(412.0)
        0x3C -> b2((s.catC + 40) * 10)
        0x43 -> b2(s.load * 255 / 100)
        0x45 -> b1(s.throttle * 255 / 100)
        0x4C -> b1(s.throttle * 255 / 100)
        else -> null
    }

    /** SSM block read of the pretend flash ROM: A0 00 [address x3] [length-1]. */
    private fun romRead(req: ByteArray): ByteArray {
        if (req.size != 6) return bytes(0x7F, 0xA0, 0x13)
        val flash = rom?.invoke() ?: return bytes(0x7F, 0xA0, 0x22)
        val addr = (req.u(2) shl 16) or (req.u(3) shl 8) or req.u(4)
        val len = req.u(5) + 1
        if (addr + len > flash.size) return bytes(0x7F, 0xA0, 0x31)
        return byteArrayOf(0xE0.toByte()) + flash.copyOfRange(addr, addr + len)
    }

    /** Pretend ECU memory for SSM reads (addresses match SsmAddressBook's simulator entry). */
    private fun ssmRead(req: ByteArray): ByteArray {
        if (req.size < 5 || (req.size - 2) % 3 != 0) return bytes(0x7F, 0xA8, 0x13)
        val s = snapshot()
        val ram = mapOf(0xFF8000 to s.fbkc, 0xFF8004 to s.flkc, 0xFF8008 to s.dam)
        // Boost values in the real ECU's format: duty u16 raw/256, target boost u16 kPa*256 - 3404.
        val ram16 = mapOf(
            0xFF800C to (s.wgdc * 256).roundToInt().coerceIn(0, 65535),
            0xFF8010 to ((s.targetBoostPsi / 0.145038 + 101.325) * 256 - 3404).roundToInt().coerceIn(0, 65535),
        )
        val out = ByteArrayOutputStream()
        out.write(0xE8)
        var i = 2
        while (i + 2 < req.size) {
            val addr = (req.u(i) shl 16) or (req.u(i + 1) shl 8) or req.u(i + 2)
            if (addr in 0x000330..0x000335) {
                out.write(if (flexFuelSupported) flexFuelBytes[addr - 0x000330] else 0xFF)
                i += 3
                continue
            }
            if (addr in 0x000337..0x00034D) {
                val byteOut = when (launchMode) {
                    LaunchControlMode.NONE, LaunchControlMode.BRZ_PER_MAP, LaunchControlMode.BRZ_NONE -> 0xFF
                    LaunchControlMode.SINGLE -> when (addr) {
                        0x000348 -> launchValue
                        0x000349 -> launchCheck
                        0x00034A -> launchNowSingleByte()
                        0x00034B -> launchRom
                        0x00034C -> launchLeast
                        0x00034D -> launchMost
                        else -> 0xFF
                    }
                    LaunchControlMode.PER_MAP -> when (addr) {
                        0x000337 -> launchMapCount
                        0x000338 -> activeLaunchMap
                        0x000339 -> launchNowPerMapByte()
                        0x00033A -> launchLeast
                        0x00033B -> launchMost
                        in 0x00033C..0x00033F -> {
                            val m = addr - 0x00033C
                            if (m < launchMapCount) launchMapRom[m] else 0xFF
                        }
                        in 0x000340..0x000347 -> {
                            val m = (addr - 0x000340) / 2
                            val isCheck = ((addr - 0x000340) and 1) == 1
                            if (m < launchMapCount) (if (isCheck) launchMapChk[m] else launchMapVal[m]) else 0xFF
                        }
                        else -> 0xFF
                    }
                }
                out.write(byteOut)
                i += 3
                continue
            }
            val base = addr and 0xFFFFFC
            val word = ram16[addr and 0xFFFFFE]
            val bits = ram[base]?.let { java.lang.Float.floatToIntBits(it.toFloat()) }
            out.write(
                when {
                    word != null -> if (addr and 1 == 0) word shr 8 else word and 0xFF
                    bits != null -> (bits ushr (8 * (3 - (addr - base)))) and 0xFF
                    else -> 0
                },
            )
            i += 3
        }
        return out.toByteArray()
    }

    /** SSM single-byte write (`B8 <addr3> <byte>` -> `F8 <byte>`): only allows active kind's addresses. */
    private fun ssmWrite(req: ByteArray): ByteArray {
        if (req.size != 5) return bytes(0x7F, 0xB8, 0x13)
        val addr = (req.u(1) shl 16) or (req.u(2) shl 8) or req.u(3)
        val value = req.u(4)
        return when (launchMode) {
            LaunchControlMode.NONE, LaunchControlMode.BRZ_PER_MAP, LaunchControlMode.BRZ_NONE -> bytes(0x7F, 0xB8, 0x12)
            LaunchControlMode.SINGLE -> when (addr) {
                0x000348 -> { launchValue = value; bytes(0xF8, launchValue) }
                0x000349 -> { launchCheck = value; bytes(0xF8, launchCheck) }
                else -> bytes(0x7F, 0xB8, 0x13)
            }
            LaunchControlMode.PER_MAP -> {
                if (addr !in 0x000340..0x000347) return bytes(0x7F, 0xB8, 0x13)
                val m = (addr - 0x000340) / 2
                if (m >= launchMapCount) return bytes(0x7F, 0xB8, 0x13)
                val isCheck = ((addr - 0x000340) and 1) == 1
                if (isCheck) {
                    launchMapChk[m] = value
                    bytes(0xF8, launchMapChk[m])
                } else {
                    launchMapVal[m] = value
                    bytes(0xF8, launchMapVal[m])
                }
            }
        }
    }

    /** UDS 0x23 ReadMemoryByAddress (`23 14 <addr4> <len1>` -> `63 <bytes>`) for BRZ Kind C and BRZ Flex Fuel simulation. */
    private fun udsReadMemory(req: ByteArray): ByteArray {
        if (req.size != 7 || req.u(1) != 0x14) return bytes(0x7F, 0x23, 0x13)
        val addr = ((req.u(2).toLong() shl 24) or (req.u(3).toLong() shl 16) or (req.u(4).toLong() shl 8) or req.u(5).toLong()) and 0xFFFFFFFFL
        val len = req.u(6)

        // BRZ / FR-S / 86 Flex Fuel (read-only): works alongside or independent of Kind C Launch Control.
        if (addr == 0x000EE000L && len == 4) {
            return when {
                brzFlexFuelSupported -> bytes(0x63, 0x3C, 0xA5, 0xC3, 0x5A)
                brzUnlockedWithoutOption -> bytes(0x63, 0xFF, 0xFF, 0xFF, 0xFF)
                else -> bytes(0x7F, 0x23, 0x33)
            }
        }
        if (addr == 0xFFF8FFB6L && len == 6) {
            return if (brzFlexFuelSupported) {
                byteArrayOf(
                    0x63,
                    flexFuelBytes[0].toByte(),
                    flexFuelBytes[1].toByte(),
                    flexFuelBytes[2].toByte(),
                    flexFuelBytes[3].toByte(),
                    flexFuelBytes[4].toByte(),
                    flexFuelBytes[5].toByte(),
                )
            } else {
                bytes(0x7F, 0x23, 0x31)
            }
        }

        if (launchMode == LaunchControlMode.BRZ_NONE) {
            if (brzUnlockedWithoutOption && addr == 0x000E5700L && len == 0x30) {
                return byteArrayOf(0x63) + ByteArray(0x30) { 0xFF.toByte() }
            }
            return when (addr) {
                0x000E5700L -> bytes(0x7F, 0x23, 0x33)
                else -> bytes(0x7F, 0x23, 0x31)
            }
        }
        if (launchMode != LaunchControlMode.BRZ_PER_MAP) return bytes(0x7F, 0x23, 0x31)

        return when {
            addr == 0x000E5700L && len == 0x30 -> {
                val out = ByteArray(0x30) { 0xFF.toByte() }
                // Magic 5A C3 A5 3C, maps at 0x09, start-on-last-map at 0x1B, phone magic 3C 96 at 0x20..21,
                // least/most at 0x24..25, KEPT address at 0x28..2B.
                out[0] = 0x5A; out[1] = 0xC3.toByte(); out[2] = 0xA5.toByte(); out[3] = 0x3C
                out[0x09] = launchMapCount.toByte()
                out[0x1B] = if (brzStartsOnLastMap) 0x01 else 0x00
                out[0x20] = 0x3C; out[0x21] = 0x96.toByte()
                out[0x24] = launchLeast.toByte(); out[0x25] = launchMost.toByte()
                out[0x28] = ((brzKeptAddr ushr 24) and 0xFF).toByte()
                out[0x29] = ((brzKeptAddr ushr 16) and 0xFF).toByte()
                out[0x2A] = ((brzKeptAddr ushr 8) and 0xFF).toByte()
                out[0x2B] = (brzKeptAddr and 0xFF).toByte()
                byteArrayOf(0x63) + out
            }
            addr == 0x000E5740L && len == 0x40 -> {
                val out = ByteArray(0x40) { 0xFF.toByte() }
                for (m in 0 until 4) {
                    val raw = brzMapRomRaw[m]
                    out[16 * m] = ((raw ushr 8) and 0xFF).toByte()
                    out[16 * m + 1] = (raw and 0xFF).toByte()
                }
                byteArrayOf(0x63) + out
            }
            addr == 0xFFF8FF98L && len == 0x04 -> {
                if (!brzEngineRunning) return bytes(0x63, 0x00, 0x00, 0x00, 0x00)
                val idx = (activeLaunchMap - 1).coerceIn(0, 3)
                val rawRom = brzMapRomRaw[idx]
                if (rawRom >= 0x9500) {
                    bytes(0x63, 0xFF, 0xFF, 0xFF, activeLaunchMap)
                } else {
                    val v = brzMapVal[idx]
                    val c = brzMapChk[idx]
                    val effByte = if (c == 255 - v && v in launchLeast..launchMost) v else ((rawRom ushr 8) and 0xFF)
                    bytes(0x63, effByte, 0x00, effByte, activeLaunchMap)
                }
            }
            addr == brzKeptAddr && len == 0x10 -> {
                val out = ByteArray(0x10)
                for (m in 0 until 4) {
                    out[4 + 2 * m] = brzMapVal[m].toByte()
                    out[5 + 2 * m] = brzMapChk[m].toByte()
                }
                // ECU's own mark at bytes 12..15.
                out[12] = 0x42; out[13] = 0xFA.toByte(); out[14] = 0x58; out[15] = 0x00
                byteArrayOf(0x63) + out
            }
            else -> bytes(0x7F, 0x23, 0x31)
        }
    }

    /** UDS 0x3D WriteMemoryByAddress (`3D 14 <addr4> 02 <val> <chk>` -> `7D 14 <addr4> 02`) for BRZ Kind C simulation. */
    private fun udsWriteMemory(req: ByteArray): ByteArray {
        if (req.size < 8 || req.u(1) != 0x14) return bytes(0x7F, 0x3D, 0x13)
        if (launchMode != LaunchControlMode.BRZ_PER_MAP) return bytes(0x7F, 0x3D, 0x33)
        val addr = ((req.u(2).toLong() shl 24) or (req.u(3).toLong() shl 16) or (req.u(4).toLong() shl 8) or req.u(5).toLong()) and 0xFFFFFFFFL
        val len = req.u(6)
        if (req.size != 7 + len) return bytes(0x7F, 0x3D, 0x13)
        // Only allow writing the 8 bytes at KEPT + 4..KEPT + 11 (2 bytes per map).
        val offset = addr - (brzKeptAddr + 4L)
        if (len != 2 || offset < 0L || offset > 6L || (offset % 2L) != 0L) {
            return bytes(0x7F, 0x3D, 0x33)
        }
        val m = (offset / 2L).toInt()
        if (m >= launchMapCount) return bytes(0x7F, 0x3D, 0x33)
        brzMapVal[m] = req.u(7)
        brzMapChk[m] = req.u(8)
        return byteArrayOf(0x7D, 0x14, req[2], req[3], req[4], req[5], 0x02)
    }

    private fun b1(v: Double): ByteArray = byteArrayOf(v.roundToInt().coerceIn(0, 255).toByte())

    private fun b2(v: Double): ByteArray {
        val i = v.roundToInt().coerceIn(0, 65535)
        return byteArrayOf((i shr 8).toByte(), i.toByte())
    }

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }
}
