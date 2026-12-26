package com.raytunes.definitions

import com.raytunes.rom.RomChange
import kotlin.math.roundToLong

/**
 * Evaluates EcuFlash scaling expressions ("x*0.1953125", "7610.3/x", "(x/409.6-40)*1.8+32").
 * Numbers, x, + - * / % (remainder, used by logger definitions for signed values), brackets and unary minus.
 * Nothing else, so a definition file can't run code.
 */
class ScalingExpr(private val text: String) {
    private var pos = 0
    private var x = 0.0

    fun eval(value: Double): Double {
        x = value
        pos = 0
        val v = sum()
        skip()
        require(pos == text.length) { "Unexpected '${text.substring(pos)}' in scaling \"$text\"" }
        return v
    }

    private fun skip() { while (pos < text.length && text[pos] == ' ') pos++ }

    private fun sum(): Double {
        var v = product()
        while (true) {
            skip()
            when (text.getOrNull(pos)) {
                '+' -> { pos++; v += product() }
                '-' -> { pos++; v -= product() }
                else -> return v
            }
        }
    }

    private fun product(): Double {
        var v = unary()
        while (true) {
            skip()
            when (text.getOrNull(pos)) {
                '*' -> { pos++; v *= unary() }
                '/' -> { pos++; v /= unary() }
                '%' -> { pos++; v %= unary() }
                else -> return v
            }
        }
    }

    private fun unary(): Double {
        skip()
        return if (text.getOrNull(pos) == '-') { pos++; -unary() } else atom()
    }

    private fun atom(): Double {
        skip()
        val c = text.getOrNull(pos) ?: error("Scaling \"$text\" ends too early")
        return when {
            c == '(' -> { pos++; val v = sum(); skip(); require(text.getOrNull(pos) == ')') { "Missing ) in \"$text\"" }; pos++; v }
            c == 'x' || c == 'X' -> { pos++; x }
            c.isDigit() || c == '.' -> {
                val start = pos
                while (pos < text.length && (text[pos].isDigit() || text[pos] == '.' || text[pos] == 'e' || text[pos] == 'E' ||
                        ((text[pos] == '-' || text[pos] == '+') && (text[pos - 1] == 'e' || text[pos - 1] == 'E')))) pos++
                text.substring(start, pos).toDouble()
            }
            else -> error("Unexpected '$c' in scaling \"$text\"")
        }
    }
}

/**
 * One table of a real ROM, ready to read and change in real units (rpm, g/s...).
 * Built from an imported definition; refuses tables whose layout or scaling it doesn't fully understand.
 */
class RomTable(val def: TableDef, val scaling: Scaling) {
    val address: Int = def.address ?: error("${def.name} has no address in this definition")
    private val bytes: Int
    private val signed: Boolean
    private val float: Boolean
    private val toPhysical by lazy { ScalingExpr(scaling.toExpr ?: error("${def.name}: scaling has no conversion")) }
    private val toRaw by lazy { ScalingExpr(scaling.frExpr ?: error("${def.name}: scaling has no reverse conversion")) }

    /** How many values the table holds (1D = 1, 2D = its axis length, 3D = X x Y). */
    val count: Int = when {
        def.type?.endsWith("Axis") == true -> def.elements ?: error("${def.name}: axis length unknown")
        else -> when (def.type) {
        "1D" -> def.elements ?: 1
        "2D" -> def.axes.firstNotNullOfOrNull { it.elements } ?: error("${def.name}: axis length unknown")
        "3D" -> {
            val x = def.axes.firstOrNull { it.type?.contains("X") == true }?.elements
            val y = def.axes.firstOrNull { it.type?.contains("Y") == true }?.elements
            (x ?: error("${def.name}: X axis length unknown")) * (y ?: error("${def.name}: Y axis length unknown"))
        }
        else -> error("${def.name}: table type ${def.type} not supported")
        }
    }

    init {
        require(scaling.endian == null || scaling.endian.equals("big", true) || scaling.endian.equals("little", true)) {
            "${def.name}: byte order ${scaling.endian} not supported"
        }
        if (!scaling.isBlobList) {
            // Fail early, like before: an ordinary table needs its formula.
            requireNotNull(scaling.toExpr) { "${def.name}: scaling has no conversion" }
        }
        when (scaling.storageType?.lowercase()) {
            "bloblist" -> {
                val len = scaling.blobs.firstOrNull()?.second?.length ?: error("${def.name}: switch scaling has no values")
                require(len % 2 == 0 && scaling.blobs.all { it.second.length == len }) { "${def.name}: switch values have different sizes" }
                bytes = len / 2; signed = false; float = false
            }
            "uint8" -> { bytes = 1; signed = false; float = false }
            "int8" -> { bytes = 1; signed = true; float = false }
            "uint16" -> { bytes = 2; signed = false; float = false }
            "int16" -> { bytes = 2; signed = true; float = false }
            "uint32" -> { bytes = 4; signed = false; float = false }
            "int32" -> { bytes = 4; signed = true; float = false }
            "float" -> { bytes = 4; signed = true; float = true }
            else -> error("${def.name}: storage type ${scaling.storageType} not supported")
        }
    }

    val size: Int get() = count * bytes

    /** 2022+ (RH850) ROMs store values low byte first. */
    private val little: Boolean = scaling.endian.equals("little", true)

    private fun rawAt(rom: ByteArray, i: Int): Double {
        var v = 0L
        for (b in 0 until bytes) {
            val at = address + i * bytes + (if (little) bytes - 1 - b else b)
            v = (v shl 8) or (rom[at].toLong() and 0xFF)
        }
        if (float) return java.lang.Float.intBitsToFloat(v.toInt()).toDouble()
        if (signed && v >= 1L shl (8 * bytes - 1)) v -= 1L shl (8 * bytes)
        return v.toDouble()
    }

    /**
     * A switch table's values: each cell's stored bytes matched to the scaling's names. Cells holding
     * bytes the definition doesn't name show as their hex value (e.g. "0x40"). EcuFlash's "DTC enabled
     * bN ..." scalings enumerate every combination of the OTHER codes sharing the byte (so still match
     * on the whole byte), but RomRaider's just name the bit itself ("Enabled"/"Disabled" and nothing
     * else), so only bit N is compared there, not the whole byte.
     */
    fun readNames(rom: ByteArray): List<String> {
        require(scaling.isBlobList) { "${def.name} isn't a switch table" }
        require(address + size <= rom.size) { "${def.name} is outside the ROM" }
        val bit = dtcBit?.takeIf { isSynthesizedBitSwitch }
        return List(count) { i ->
            val hex = if (bit != null) {
                "%02X".format((rom[address + i * bytes].toInt() shr bit) and 1)
            } else {
                (0 until bytes).joinToString("") { b -> "%02X".format(rom[address + i * bytes + b].toInt() and 0xFF) }
            }
            scaling.blobs.firstOrNull { it.second == hex }?.first ?: "0x$hex"
        }
    }

    /** Whether [scaling] is RomRaider's plain "just this bit" shape rather than EcuFlash's enumerated one. */
    private val isSynthesizedBitSwitch: Boolean
        get() = scaling.blobs == listOf("Enabled" to "01", "Disabled" to "00")

    /** The table's values in real units. */
    fun read(rom: ByteArray): DoubleArray {
        require(!scaling.isBlobList) { "${def.name} is a switch table: use readNames" }
        require(address + size <= rom.size) { "${def.name} is outside the ROM" }
        return DoubleArray(count) { toPhysical.eval(rawAt(rom, it)) }
    }

    /**
     * The bytes for [values] (real units) as a ROM change. Refuses values outside the scaling's range
     * or that don't fit the storage type, rather than quietly clipping them.
     */
    fun change(values: DoubleArray): RomChange {
        require(!scaling.isBlobList) { "${def.name} is a switch table: it can't be changed by value" }
        require(values.size == count) { "${def.name}: expected $count values, got ${values.size}" }
        val out = ByteArray(size)
        values.forEachIndexed { i, v ->
            scaling.min?.let { require(v >= it - 1e-9) { "${def.name}: $v is below the table's minimum $it" } }
            scaling.max?.let { require(v <= it + 1e-9) { "${def.name}: $v is above the table's maximum $it" } }
            val raw = toRaw.eval(v)
            val bits: Long = if (float) {
                java.lang.Float.floatToIntBits(raw.toFloat()).toLong() and 0xFFFFFFFFL
            } else {
                val r = raw.roundToLong()
                val lo = if (signed) -(1L shl (8 * bytes - 1)) else 0L
                val hi = if (signed) (1L shl (8 * bytes - 1)) - 1 else (1L shl (8 * bytes)) - 1
                require(r in lo..hi) { "${def.name}: $v doesn't fit the table" }
                r and ((1L shl (8 * bytes)) - 1)
            }
            for (b in 0 until bytes) {
                val shift = if (little) 8 * b else 8 * (bytes - 1 - b)
                out[i * bytes + b] = (bits shr shift).toByte()
            }
        }
        return RomChange(address, out)
    }

    /** Switches this table (a single on/off byte, like a DTC enable switch) to one of its named values. */
    fun changeByName(name: String): RomChange {
        require(scaling.isBlobList) { "${def.name} isn't a switch table: use change" }
        require(count == 1) { "${def.name}: has more than one switch, can't be set as a single value" }
        val hex = scaling.blobs.firstOrNull { it.first == name }?.second
            ?: error("${def.name}: \"$name\" isn't one of this switch's values")
        val out = ByteArray(bytes) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        return RomChange(address, out)
    }

    /**
     * subaru-dit-defs' "DTC enabled bN ..." scalings: several fault codes often share one byte, one bit
     * each, so its blob list spans every combination of the OTHER codes' bits too (easily 20+ entries
     * for one switch). [dtcBit] pulls out just this table's bit, if this is that kind of scaling, so it
     * can be flipped on its own without disturbing whatever other codes share the byte.
     */
    val dtcBit: Int? get() = if (scaling.isBlobList && bytes == 1) DTC_BIT_PATTERN.find(scaling.name)?.groupValues?.get(1)?.toIntOrNull() else null

    /** Sets just [bit] of this table's current byte in [rom], leaving every other bit as it is. */
    fun changeBit(rom: ByteArray, bit: Int, enabled: Boolean): RomChange {
        require(address < rom.size) { "${def.name} is outside the ROM" }
        val current = rom[address].toInt() and 0xFF
        val updated = if (enabled) current or (1 shl bit) else current and (1 shl bit).inv()
        return RomChange(address, byteArrayOf(updated.toByte()))
    }

    companion object {
        private val DTC_BIT_PATTERN = Regex("""^DTC enabled b(\d+)\b""")

        /** The named table from [def], or null if the definition doesn't have it (or it can't be handled). */
        fun find(def: ResolvedDefinition, name: String): RomTable? {
            val t = def.table(name) ?: return null
            val s = def.scalings[t.scaling ?: return null] ?: return null
            return runCatching { RomTable(t, s) }.getOrNull()
        }
    }
}
