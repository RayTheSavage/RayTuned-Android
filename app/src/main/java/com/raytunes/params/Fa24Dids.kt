package com.raytunes.params

import com.raytunes.definitions.ScalingExpr
import com.raytunes.transport.u

/**
 * One Subaru value read with UDS mode 22. [did], [bytes] long, raw -> units by [expr] (in x).
 * [genericSubaru] marks a DID the source lists as being on "the public Subaru extended OBD-II list" —
 * i.e. a value Subaru reuses across ECU generations, not something read from 2022+-only RAM — so it's
 * the only subset offered on 2015-2021 (SH7254x) cars; see [Fa24Dids.paramsGeneric].
 */
class Fa24Did(val did: Int, val name: String, val unit: String, val bytes: Int, val expr: String, val genericSubaru: Boolean = false)

/**
 * Subaru logging values read with UDS ReadDataByIdentifier (mode 22), readable in the default session
 * with no unlock. From subaru-dit-defs by Jengacat (GPL-3.0): FA24DIT_LHBKC40M_Torque.csv (88 named
 * values with their conversions) joined with FA24DIT_LHBKC40M_DIDs.csv (each identifier's length, and
 * whether its basis is 2022+-specific RAM or the public Subaru DID list, below).
 * Read from the 2023 ROM (LHBKC40M); the author found the same identifiers, lengths and sessions on the
 * 2022 and 2024 ROMs. Per Jengacat, the 2015-2021 SH7254x also answers mode 22, though only the 15
 * values marked [Fa24Did.genericSubaru] are known to apply there (see [paramsGeneric]) — the rest read
 * 2022+-only internal RAM. NOT yet tried on a car, either ECU.
 */
object Fa24Dids {

    fun parse(torqueCsv: String, didsCsv: String): List<Fa24Did> {
        val didRows = rows(didsCsv).mapNotNull { r -> r["DID"]?.toIntOrNull(16)?.let { it to r } }.toMap()
        return rows(torqueCsv).mapNotNull { r ->
            val pid = r["ModeAndPID"]?.uppercase() ?: return@mapNotNull null
            if (!pid.startsWith("22") || pid.length != 6) return@mapNotNull null
            val did = pid.substring(2).toIntOrNull(16) ?: return@mapNotNull null
            val didRow = didRows[did] ?: return@mapNotNull null
            val bytes = didRow["Bytes"]?.toIntOrNull() ?: return@mapNotNull null
            if (bytes !in 1..2) return@mapNotNull null
            val expr = toExpr(r["Equation"] ?: return@mapNotNull null, bytes) ?: return@mapNotNull null
            val generic = didRow["Basis / formula"]?.contains("public Subaru", ignoreCase = true) == true
            Fa24Did(did, r["Name"].orEmpty().ifEmpty { "DID %04X".format(did) }, r["Units"].orEmpty(), bytes, expr, generic)
        }
    }

    /**
     * A Torque-style equation (A = first byte, B = second) as a formula in x = the raw value, big-endian:
     * "A*0.02" -> "x*0.02", "(A*256+B)*0.25" -> "(x)*0.25". Null for anything else (it's skipped).
     */
    fun toExpr(equation: String, bytes: Int): String? {
        var e = equation.replace(" ", "")
        if (bytes == 2) e = e.replace("A*256+B", "(x)")
        if (e.contains('B')) return null
        e = e.replace("A", "x")
        if (e.any { it.isLetter() && it != 'x' }) return null
        return e.takeIf { runCatching { ScalingExpr(it).eval(1.0) }.isSuccess }
    }

    /** Every value in [defs]: for a 2022+ (RH850) car. */
    fun params(defs: List<Fa24Did>): List<Parameter> = params(defs, "Subaru 2022+ (mode 22)")

    /**
     * Only the values known to apply beyond the 2022+ RH850 (the public Subaru DID list): for a
     * 2015-2021 (SH7254x) car, per Jengacat's note that this ECU answers mode 22 too.
     */
    fun paramsGeneric(defs: List<Fa24Did>): List<Parameter> = params(defs.filter { it.genericSubaru }, "Subaru mode 22")

    private fun params(defs: List<Fa24Did>, group: String): List<Parameter> = defs.map { d ->
        val expr = ScalingExpr(d.expr)
        Parameter(
            id = "fa24_%04X".format(d.did),
            name = d.name,
            unit = d.unit,
            source = ParamSource.Did(d.did, d.bytes),
            decimals = 2,
            group = group,
            defaultOn = false,
            decode = { b ->
                var v = 0L
                for (i in 0 until d.bytes) v = (v shl 8) or b.u(i).toLong()
                synchronized(expr) { expr.eval(v.toDouble()) }
            },
        )
    }

    /** CSV with a header row; handles quoted cells (commas and "" inside quotes). */
    private fun rows(csv: String): List<Map<String, String>> {
        val lines = csv.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotBlank() }.toList()
        if (lines.isEmpty()) return emptyList()
        val header = cells(lines.first())
        return lines.drop(1).map { line -> header.zip(cells(line)).toMap() }
    }

    private fun cells(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                quoted && c == '"' && line.getOrNull(i + 1) == '"' -> { cur.append('"'); i++ }
                c == '"' -> quoted = !quoted
                c == ',' && !quoted -> { out += cur.toString().trim(); cur.clear() }
                else -> cur.append(c)
            }
            i++
        }
        out += cur.toString().trim()
        return out
    }
}
