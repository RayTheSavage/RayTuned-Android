package com.raytunes.definitions

import java.util.Locale

/** One axis of a table, ready to show: its name, units and a label per row/column. */
data class AxisView(val name: String, val units: String, val labels: List<String>)

/**
 * A table read from a ROM, laid out as a grid (read-only).
 *   1D: one value.  2D: one column, rows follow the axis.  3D: rows = Y axis, columns = X axis.
 * EcuFlash's default order (no swapxy) is X fastest: value(row, col) = values[row * cols + col].
 * Checked on real WRX ROMs: 229 of 239 3D tables are smooth in this order and only 10 in the other.
 */
class TableView(
    val name: String,
    val category: String?,
    val description: String?,
    val units: String,
    val rows: Int,
    val cols: Int,
    val values: DoubleArray,
    val decimals: Int,
    /** Columns (3D only). */
    val x: AxisView?,
    /** Rows (2D and 3D). */
    val y: AxisView?,
    /**
     * Switch tables only: the names the values stand for. Each value is then an index into this list
     * (so the colouring still works), and [text] shows the name.
     */
    val valueNames: List<String>? = null,
) {
    fun value(row: Int, col: Int): Double = values[row * cols + col]
    fun text(v: Double): String = valueNames?.getOrNull(v.toInt()) ?: format(v, decimals)
    val min: Double
    val max: Double

    init {
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (v in values) {
            if (v.isFinite()) {
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
        }
        min = if (lo <= hi) lo else 0.0
        max = if (lo <= hi) hi else 0.0
    }

    companion object {
        private val PRINTF_FLOAT_DECIMALS = Regex("""\.(\d+)f""")
        private val PRINTF_INT = Regex("""%[-+# 0]*\d*[diuxX]""")
        private val DECIMAL_FRAC = Regex("""\.([0#]+)""")
        private val DECIMAL_INT = Regex("""^[0#,]+$""")

        /**
         * Decimals to display for either printf formats (`"%.2f"`, `"%0.2f"`, `"%d"`) or
         * RomRaider Java DecimalFormat patterns (`"0"`, `"0.0"`, `"0.000"`, `"#.##"`).
         */
        fun decimalsOf(format: String?): Int {
            val f = format?.trim()?.takeIf { it.isNotEmpty() } ?: return 2
            PRINTF_FLOAT_DECIMALS.find(f)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
            if (PRINTF_INT.containsMatchIn(f)) return 0
            DECIMAL_FRAC.find(f)?.groupValues?.get(1)?.length?.let { return it }
            if (DECIMAL_INT.matches(f)) return 0
            return 2
        }

        fun format(v: Double, decimals: Int): String = String.format(Locale.US, "%.${decimals.coerceIn(0, 6)}f", v)
    }
}

object TableReader {

    /** Read [name] from [rom] using [def]. Throws with a plain reason if the table can't be shown. */
    fun read(rom: ByteArray, def: ResolvedDefinition, name: String): TableView {
        val t = def.table(name) ?: error("$name isn't in this definition")
        val scaling = def.scalings[t.scaling] ?: error("$name: its scaling (${t.scaling}) is missing")
        val data = RomTable(t, scaling)
        // Switch (bloblist) tables have names, not numbers: each value becomes an index into [valueNames].
        val cellNames: List<String>? = if (scaling.isBlobList) data.readNames(rom) else null
        val valueNames: List<String>? = cellNames?.let { cells -> (scaling.blobs.map { it.first } + cells).distinct() }
        val values = if (cellNames != null) DoubleArray(cellNames.size) { valueNames!!.indexOf(cellNames[it]).toDouble() } else data.read(rom)
        val decimals = TableView.decimalsOf(scaling.format)

        fun axis(a: TableDef): AxisView {
            val labels: List<String>
            val units: String
            if (a.address == null) {
                // Static axis: the labels are written in the definition.
                labels = a.staticData
                units = ""
            } else {
                val s = def.scalings[a.scaling] ?: error("$name: axis ${a.name} has no scaling")
                labels = RomTable(a, s).read(rom).map { TableView.format(it, TableView.decimalsOf(s.format)) }
                units = s.units.orEmpty()
            }
            return AxisView(a.name, units, labels)
        }

        return when (t.type) {
            "1D" -> TableView(t.name, t.category, t.description, scaling.units.orEmpty(), values.size, 1, values, decimals, null, null, valueNames)
            "2D" -> {
                val a = t.axes.firstOrNull() ?: error("$name has no axis")
                val av = axis(a).let { if (it.labels.size == values.size) it else it.copy(labels = List(values.size) { i -> "${i + 1}" }) }
                TableView(t.name, t.category, t.description, scaling.units.orEmpty(), values.size, 1, values, decimals, null, av, valueNames)
            }
            "3D" -> {
                val xa = t.axes.first { it.type?.contains("X") == true }
                val ya = t.axes.first { it.type?.contains("Y") == true }
                val x = axis(xa)
                val y = axis(ya)
                require(x.labels.size * y.labels.size == values.size) { "$name: axis sizes don't match the data" }
                TableView(t.name, t.category, t.description, scaling.units.orEmpty(), y.labels.size, x.labels.size, values, decimals, x, y, valueNames)
            }
            else -> error("$name: ${t.type} tables can't be shown")
        }
    }
}
