package com.raytunes.rom

/** A ROM's integrity check: whether it's correct, how to fix it after an edit, and which bytes hold it. */
interface RomChecksum {
    fun isValid(rom: ByteArray): Boolean

    /** Recalculate so the ROM is valid again (in place). */
    fun fix(rom: ByteArray)

    /** Bytes that hold checksum values; skipped when fingerprinting a ROM. */
    fun area(rom: ByteArray): IntRange
}

/**
 * Subaru 32-bit ECU checksums ("subarudbw" in EcuFlash).
 *
 * A table of 12-byte entries (start, end inclusive, value). For each used range:
 *     sum of the big-endian 32-bit words in [start..end] + value == 0x5AA5A55A
 * Unused entries are (0, 0, 0x5AA5A55A) and end the table.
 * Some ECUs also have one "outer" entry after the table that covers the table itself.
 *
 * Proven on real Subaru ROMs (FR-S / BRZ / 86, now parked in parked/frs). The WRX layout comes
 * once a real WRX ROM has been read.
 */
class SubaruChecksum(private val tableAddress: Int, private val outerAddress: Int? = null) : RomChecksum {

    companion object {
        const val MAGIC = 0x5AA5A55A
        private const val MAX_ENTRIES = 64
    }

    class Entry(val address: Int, val start: Int, val endInclusive: Int, val stored: Int, val valid: Boolean) {
        override fun toString() = "%06X-%06X %s".format(start, endInclusive, if (valid) "ok" else "BAD")
    }

    /** Every checksum entry (table first, then the outer one), each with whether it's correct. */
    fun entries(rom: ByteArray): List<Entry> {
        val list = mutableListOf<Entry>()
        var off = tableAddress
        repeat(MAX_ENTRIES) {
            if (off + 12 > rom.size) return@repeat
            val s = rom.int(off); val e = rom.int(off + 4); val v = rom.int(off + 8)
            if (s == 0 && e == 0 && v == MAGIC) return@repeat
            list += entry(rom, off, s, e, v)
            off += 12
        }
        outerAddress?.let { o -> list += entry(rom, o, rom.int(o), rom.int(o + 4), rom.int(o + 8)) }
        return list
    }

    override fun isValid(rom: ByteArray): Boolean = entries(rom).let { it.isNotEmpty() && it.all(Entry::valid) }

    /** Recalculate every stored value so the ROM's checksums are correct again (in place). */
    override fun fix(rom: ByteArray) {
        // Table entries first: the outer entry covers the table, so it must be fixed last.
        entries(rom).forEach { e ->
            if (e.address == outerAddress) return@forEach
            rom.putInt(e.address + 8, MAGIC - sum(rom, e.start, e.endInclusive))
        }
        outerAddress?.let { o ->
            rom.putInt(o + 8, MAGIC - sum(rom, rom.int(o), rom.int(o + 4)))
        }
    }

    /** Bytes holding checksum values; skipped when fingerprinting a ROM. */
    override fun area(rom: ByteArray): IntRange {
        val last = (outerAddress ?: tableAddress) + 11
        val tableEnd = tableAddress + 12 * entries(rom).size + 11
        return tableAddress..maxOf(last, tableEnd)
    }

    private fun entry(rom: ByteArray, at: Int, s: Int, e: Int, v: Int): Entry {
        val inBounds = s in 0 until e && e < rom.size && (e + 1 - s) % 4 == 0
        val ok = inBounds && sum(rom, s, e) + v == MAGIC
        return Entry(at, s, e, v, ok)
    }

    private fun sum(rom: ByteArray, start: Int, endInclusive: Int): Int {
        var total = 0
        var i = start
        while (i + 3 <= endInclusive) {
            total += rom.int(i)
            i += 4
        }
        return total
    }
}

/**
 * 2015–2018 WRX (FA20DIT, Hitachi SH72543R) checksum: the 16-bit sum of every big-endian word from
 * [start] to [end] must equal [target]. The word at [correctionAt] is free to balance it.
 * The ECU also checks fixed marker words; RayTuned never edits those, only checks them.
 * Verified on 10 stock WRX ROMs (2015–2018). Matches the community tool in subaru-dit-defs.
 */
class Sum16Checksum(
    private val start: Int = 0x6000,
    private val end: Int = 0x200000,
    private val correctionAt: Int = 0x1FFFFE,
    private val target: Int = 0x5AA5,
    /** (address, value) words that must hold, plus pairs of addresses whose words must be equal. */
    private val markers: List<Pair<Int, Int>> = listOf(0x6000 to 0x5555, 0x1FFFF2 to 0xAAAA, 0x1FFFE0 to 0x5AA5, 0x1FFFE2 to 0x5AA5),
    private val equalWords: List<Pair<Int, Int>> = listOf(0x006C to 0x6010),
) : RomChecksum {

    private fun word(rom: ByteArray, at: Int) = ((rom[at].toInt() and 0xFF) shl 8) or (rom[at + 1].toInt() and 0xFF)

    private fun sum(rom: ByteArray, skipCorrection: Boolean): Int {
        var s = 0
        var a = start
        while (a < end) {
            if (!(skipCorrection && a == correctionAt)) s += word(rom, a)
            a += 2
        }
        return s and 0xFFFF
    }

    override fun isValid(rom: ByteArray): Boolean =
        rom.size >= end &&
            sum(rom, skipCorrection = false) == target &&
            markers.all { (a, v) -> word(rom, a) == v } &&
            equalWords.all { (a, b) -> word(rom, a) == word(rom, b) }

    override fun fix(rom: ByteArray) {
        val c = (target - sum(rom, skipCorrection = true)) and 0xFFFF
        rom[correctionAt] = (c shr 8).toByte()
        rom[correctionAt + 1] = c.toByte()
    }

    override fun area(rom: ByteArray): IntRange = correctionAt..correctionAt + 1
}

/**
 * 2022+ WRX (FA24DIT, RH850) checksum, from subaru-dit-defs (RH850Sum16): the 16-bit sum of every
 * LITTLE-endian word of the 4032 KB image must be 0x5AA5; the word at [correctionAt] (CPU 0x3FFF7E,
 * the build's trailer word) balances it. Holds on the three stock images the author checked; which
 * word the factory balances is inferred. Not proven on a car.
 */
class LittleSum16Checksum(
    private val start: Int = 0,
    private val end: Int = 0x3F0000,
    private val correctionAt: Int = 0x3EFF7E,
    private val target: Int = 0x5AA5,
) : RomChecksum {
    private fun word(rom: ByteArray, at: Int) = (rom[at].toInt() and 0xFF) or ((rom[at + 1].toInt() and 0xFF) shl 8)

    private fun sum(rom: ByteArray, skipCorrection: Boolean): Int {
        var s = 0
        var a = start
        while (a < end) {
            if (!(skipCorrection && a == correctionAt)) s += word(rom, a)
            a += 2
        }
        return s and 0xFFFF
    }

    override fun isValid(rom: ByteArray): Boolean = rom.size >= end && sum(rom, skipCorrection = false) == target

    override fun fix(rom: ByteArray) {
        val c = (target - sum(rom, skipCorrection = true)) and 0xFFFF
        rom[correctionAt] = c.toByte()
        rom[correctionAt + 1] = (c shr 8).toByte()
    }

    override fun area(rom: ByteArray): IntRange = correctionAt..correctionAt + 1
}

internal fun ByteArray.int(at: Int): Int =
    ((this[at].toInt() and 0xFF) shl 24) or ((this[at + 1].toInt() and 0xFF) shl 16) or
        ((this[at + 2].toInt() and 0xFF) shl 8) or (this[at + 3].toInt() and 0xFF)

internal fun ByteArray.putInt(at: Int, v: Int) {
    this[at] = (v ushr 24).toByte(); this[at + 1] = (v ushr 16).toByte()
    this[at + 2] = (v ushr 8).toByte(); this[at + 3] = v.toByte()
}

/**
 * What RayTuned knows about one ECU's ROM layout. Every address must be checked against real ROMs.
 */
class RomLayout(
    val name: String,
    val size: Int,
    /** Where the calibration ID sits, or null when it moves between ROMs (then [calIdPattern] finds it). */
    val calIdAddress: Int?,
    val calIdLength: Int,
    val checksum: RomChecksum,
    /** RayTuned must never change these areas (boot code, checksum table, areas not understood). */
    val doNotTouch: List<IntRange>,
    /** For a calibration ID that moves: what it looks like, and where to look. */
    val calIdPattern: Regex? = null,
    val calIdSearchArea: IntRange? = null,
) {
    fun calId(rom: ByteArray): String? {
        if (calIdAddress != null) {
            return if (rom.size < calIdAddress + calIdLength) null
            else String(rom, calIdAddress, calIdLength, Charsets.US_ASCII).takeIf { id -> id.all { it.isLetterOrDigit() } }
        }
        val pattern = calIdPattern ?: return null
        val area = calIdSearchArea ?: return null
        if (rom.size <= area.last) return null
        val text = String(rom, area.first, area.last - area.first + 1, Charsets.ISO_8859_1)
        return pattern.find(text)?.value
    }

    fun touchesProtected(address: Int, length: Int): Boolean {
        val r = address until address + length
        return doNotTouch.any { p -> r.first <= p.last && p.first <= r.last }
    }
}

object RomLayouts {
    /**
     * 2015–2018 WRX (FA20DIT), Hitachi SH72543R, 2 MB. Checked against 10 stock ROMs.
     * The calibration ID ("LF75300S", "LV9N101C", but also real, lowercase-suffixed ones like
     * "LF9D050h", "LF9D012h", "LF78002j" — confirmed against subaru-dit-defs' own filenames)
     * moves between ROMs, so it's searched for.
     * Boot block (0-0x5FFF), the header words at 0x6000, and the end markers + correction word are never changed.
     * 2019–2021 ECUs are the 2.5 MB SH72544R, see [FA20DIT_HITACHI_2_5MB].
     */
    val FA20DIT_HITACHI_2MB = RomLayout(
        name = "FA20DIT Hitachi SH72543R, 2 MB (2015–2018 WRX)",
        size = 0x200000,
        calIdAddress = null,
        calIdLength = 8,
        checksum = Sum16Checksum(),
        doNotTouch = listOf(0x000000 until 0x006100, 0x1FFFE0 until 0x200000),
        calIdPattern = Regex("(?<![A-Za-z0-9])L[FV][0-9A-Za-z]{6}(?![A-Za-z0-9])"),
        calIdSearchArea = 0x20000 until 0x60000,
    )

    /**
     * 2019–2021 WRX (FA20DIT), Hitachi SH72544R, 2.5 MB (0x280000: the 0x6000 boot area + 317 blocks
     * of code). Same checksum rule as the 2 MB ROM, same end markers: the sum of every big-endian
     * word from 0x6000 to the end is 0x5AA5, the last word balances it. Checked against a decrypted
     * 2020 ROM capture (LF9G100T) and a second, different tune from the same capture session:
     * both pass. The boot-area words (0x6C/0x6010 pairing) aren't in those files, so they aren't checked.
     */
    val FA20DIT_HITACHI_2_5MB = RomLayout(
        name = "FA20DIT Hitachi SH72544R, 2.5 MB (2019–2021 WRX)",
        size = 0x280000,
        calIdAddress = null,
        calIdLength = 8,
        checksum = Sum16Checksum(
            start = 0x6000,
            end = 0x280000,
            correctionAt = 0x27FFFE,
            markers = listOf(0x6000 to 0x5555, 0x27FFF2 to 0xAAAA, 0x27FFE0 to 0x5AA5, 0x27FFE2 to 0x5AA5),
            equalWords = emptyList(),
        ),
        doNotTouch = listOf(0x000000 until 0x006100, 0x27FFE0 until 0x280000),
        calIdPattern = Regex("(?<![A-Za-z0-9])L[FV][0-9A-Za-z]{6}(?![A-Za-z0-9])"),
        calIdSearchArea = 0x20000 until 0x60000,
    )

    /**
     * 2022+ WRX (FA24DIT), Renesas RH850, as the definitions use it: the 4032 KB image (the 4 MB flash
     * without its 64 KB boot block). Calibration IDs like "LHBKC40M" sit between 0x1611 and 0x1907A.
     * Only plaintext images are opened; other tools' encrypted files are refused (see [RomFiles]).
     * For viewing and checking files only: the app can't read or write this ECU yet.
     */
    val FA24DIT_RH850 = RomLayout(
        name = "FA24DIT Renesas RH850, 4 MB (2022+ WRX)",
        size = 0x3F0000,
        calIdAddress = null,
        calIdLength = 8,
        checksum = LittleSum16Checksum(),
        doNotTouch = listOf(0x3EFF7E until 0x3EFF80),
        // Exactly 8 characters: in real images the ID runs straight into more text ("LHBKC50My0G…").
        calIdPattern = Regex("(?<![A-Za-z0-9])LHB[A-Z][0-9A-Z]{3}[0-9A-Za-z]"),
        calIdSearchArea = 0x1000 until 0x20000,
    )

    /**
     * 2013–2020 Subaru BRZ / Scion FR-S / Toyota 86 (FA20D), Denso SH72531, 1.25 MB (`0x140000`).
     * Uses Subaru's 32-bit `0x5AA5A55A` checksum table at `0x13F500` (17 × 12-byte entries),
     * matching FastECU's `sub_ecu_denso_sh72531_can` (`file_actions.cpp:2799`).
     */
    val BRZ_DENSO_SH72531 = RomLayout(
        name = "FA20D Denso SH72531, 1.25 MB (2013–2020 BRZ / FR-S / 86)",
        size = 0x140000,
        calIdAddress = null,
        calIdLength = 8,
        checksum = SubaruChecksum(tableAddress = 0x13F500),
        doNotTouch = listOf(0x000000 until 0x008000, 0x13F500 until 0x140000),
        calIdPattern = Regex("(?<![A-Za-z0-9])ZA1[A-Z][0-9A-Za-z]{4}(?![A-Za-z0-9])"),
        calIdSearchArea = 0x8000 until 0x13F000,
    )

    /** Every ECU layout RayTuned knows, to match a ROM against. */
    val all: List<RomLayout> get() = listOf(FA20DIT_HITACHI_2MB, FA20DIT_HITACHI_2_5MB, BRZ_DENSO_SH72531, FA24DIT_RH850)

    /** True if [rom] matches a known ECU layout's exact size and passes its built-in checksum & marker words. */
    fun hasValidChecksum(rom: ByteArray): Boolean = all.any { it.size == rom.size && it.checksum.isValid(rom) }
}
