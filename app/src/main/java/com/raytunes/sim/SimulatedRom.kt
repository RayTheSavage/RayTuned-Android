package com.raytunes.sim

import com.raytunes.flash.featureById
import com.raytunes.rom.RomChange
import com.raytunes.rom.RomLayout
import com.raytunes.rom.SubaruChecksum
import com.raytunes.rom.StockRom
import com.raytunes.rom.StockTrust
import com.raytunes.rom.RomFingerprint
import com.raytunes.rom.int
import com.raytunes.rom.putInt
import kotlin.random.Random

/**
 * A made-up ECU ROM for practising backup and flashing in the simulator. It is NOT a real Subaru
 * ROM: random filler plus a few pretend maps at fixed addresses. It uses a real Subaru checksum
 * scheme and layout (from the FR-S work), so the real safety code (ROM check, checksum fix)
 * runs on it unchanged. The map values are practice numbers, not tuning advice.
 */
object SimulatedRom {
    const val CAL_ID = "RTSIM001"

    val layout = RomLayout(
        name = "Simulated ECU (practice only)",
        size = 0x140000,
        calIdAddress = 0x8000,
        calIdLength = 8,
        checksum = SubaruChecksum(tableAddress = 0x13F500, outerAddress = 0x13F5E8),
        doNotTouch = listOf(0x000000 until 0x008000, 0x13F500 until 0x140000),
    )

    // Pretend maps (all big-endian float32 unless noted).
    private const val MAF = 0x20000          // 32 values, g/s
    private const val WGDC = 0x20100         // 8x8 wastegate duty, %
    private const val EBCS_FREQ = 0x20200    // solenoid frequency, Hz
    private const val INJ_SCALE = 0x20300    // injector flow multiplier
    private const val REV_ON = 0x20400       // fuel cut on, rpm
    private const val REV_OFF = 0x20404      // fuel cut off, rpm
    private const val PATCH_LAUNCH = 0x20500 // u32 enable, float rpm, float mph, float timing
    private const val PATCH_FFS = 0x20510    // u32 enable, float rpm, float throttle %, float hold rpm
    private const val PATCH_MAPS = 0x20520   // u32 enable, u32 map count

    /** The factory ROM of the pretend car. Always the same bytes. */
    fun stock(): ByteArray {
        val r = ByteArray(layout.size) { 0xFF.toByte() }
        val rnd = Random(2020)
        for (i in 0 until 0xC0000) r[i] = rnd.nextInt(256).toByte() // pretend code and calibration
        CAL_ID.toByteArray(Charsets.US_ASCII).copyInto(r, 0x8000)

        for (i in 0 until 32) r.putFloat(MAF + 4 * i, 2f + i * i * 0.35f)
        for (i in 0 until 64) r.putFloat(WGDC + 4 * i, 20f + (i % 8) * 6f)
        r.putFloat(EBCS_FREQ, 10f)
        r.putFloat(INJ_SCALE, 1f)
        r.putFloat(REV_ON, 6700f)
        r.putFloat(REV_OFF, 6680f)
        for (i in PATCH_LAUNCH until PATCH_MAPS + 8) r[i] = 0 // patches off

        // Checksum table: four ranges, an unused entry, then the outer check.
        val ranges = listOf(0x8000 to 0x3FFFF, 0x40000 to 0x7FFFF, 0x80000 to 0xBFFFF, 0xC0000 to 0x13F4FF)
        ranges.forEachIndexed { n, (s, e) -> r.putInt(0x13F500 + 12 * n, s); r.putInt(0x13F504 + 12 * n, e); r.putInt(0x13F508 + 12 * n, 0) }
        val end = 0x13F500 + 12 * ranges.size
        r.putInt(end, 0); r.putInt(end + 4, 0); r.putInt(end + 8, SubaruChecksum.MAGIC)
        r.putInt(0x13F5E8, 0x8000); r.putInt(0x13F5EC, 0x13F5E7); r.putInt(0x13F5F0, 0)
        layout.checksum.fix(r)
        return r
    }

    /** The pretend car's ROM, as if another tuning tool had changed it (checksums fixed). */
    fun tunedByAnotherTool(): ByteArray = stock().also { r ->
        for (i in 0 until 64) r.putFloat(WGDC + 4 * i, r.getFloat(WGDC + 4 * i) + 8f)
        r.putFloat(REV_ON, 7400f)
        layout.checksum.fix(r)
    }

    /** The pretend car's ROM with a corrupted byte (checksums now wrong). */
    fun damaged(): ByteArray = stock().also { r -> r[0x30000] = (r[0x30000] + 1).toByte() }

    val stockEntry: StockRom by lazy {
        StockRom(CAL_ID, RomFingerprint.hex(RomFingerprint.sha256(stock())), "Simulated ECU (practice only)", StockTrust.Verified)
    }

    /** The map changes for the chosen features and settings, made on top of [base] (a factory ROM). */
    fun changes(base: ByteArray, selection: Map<String, Map<String, String>>): List<RomChange> {
        val out = mutableListOf<RomChange>()
        fun floats(at: Int, count: Int, f: (Int, Float) -> Float) {
            val b = ByteArray(4 * count)
            for (i in 0 until count) b.putFloat(4 * i, f(i, base.getFloat(at + 4 * i)))
            out += RomChange(at, b)
        }
        fun words(at: Int, vararg v: Int) {
            val b = ByteArray(4 * v.size)
            v.forEachIndexed { i, x -> b.putInt(4 * i, x) }
            out += RomChange(at, b)
        }
        selection.forEach { (id, values) ->
            val feature = featureById(id) ?: error("Unknown feature $id")
            fun num(key: String): Float {
                val setting = feature.settings.filterIsInstance<com.raytunes.flash.FeatureSetting.Number>().first { it.key == key }
                val v = values[key]?.toDoubleOrNull() ?: setting.defaultValue
                require(v in setting.min..setting.max) { "${setting.label} must be ${setting.format(setting.min)}-${setting.format(setting.max)} ${setting.unit}" }
                return v.toFloat()
            }
            when (id) {
                "intake" -> floats(MAF, 32) { _, v -> v * (1f + num("maf") / 100f) }
                "ebcs" -> {
                    // A 3-port works the opposite way. Start conservative: 85% of the inverted duty.
                    floats(WGDC, 64) { _, v -> (100f - v) * 0.85f }
                    floats(EBCS_FREQ, 1) { _, _ -> 30f }
                }
                "injectors" -> floats(INJ_SCALE, 1) { _, v -> v / (1f + num("flow") / 100f) }
                "revlimit" -> floats(REV_ON, 2) { i, _ -> num("rpm") - 20f * i }
                "launch" -> {
                    words(PATCH_LAUNCH, 1)
                    floats(PATCH_LAUNCH + 4, 3) { i, _ -> listOf(num("rpm"), num("mph"), num("timing"))[i] }
                }
                "ffs" -> {
                    words(PATCH_FFS, 1)
                    floats(PATCH_FFS + 4, 3) { i, _ -> listOf(num("rpm"), num("throttle"), num("hold"))[i] }
                }
                "mapswitch" -> {
                    require(!values["map2"].isNullOrBlank()) { "Map switching needs a second map. Pick one first." }
                    words(PATCH_MAPS, 1, 2)
                }
                else -> error("${feature.name} can't be written yet")
            }
        }
        return out
    }

    private fun ByteArray.putFloat(at: Int, v: Float) = putInt(at, java.lang.Float.floatToIntBits(v))
    private fun ByteArray.getFloat(at: Int): Float = java.lang.Float.intBitsToFloat(int(at))
}
