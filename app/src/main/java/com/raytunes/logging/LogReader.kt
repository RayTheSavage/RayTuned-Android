package com.raytunes.logging

import java.io.File

/** One logged value, all its samples. Missing samples are NaN. */
class LogColumn(val header: String, val values: DoubleArray) {
    /** "Boost (psi)" -> "Boost" and "psi". */
    val name: String = header.substringBeforeLast(" (", header).trim()
    val unit: String = if (header.endsWith(")") && " (" in header) header.substringAfterLast(" (").dropLast(1) else ""

    val min: Double = values.filter { !it.isNaN() }.minOrNull() ?: Double.NaN
    val max: Double = values.filter { !it.isNaN() }.maxOrNull() ?: Double.NaN
}

class LogData(val file: File, val timeMs: DoubleArray, val columns: List<LogColumn>) {
    val rows get() = timeMs.size
    val durationMs: Double get() = if (timeMs.isEmpty()) 0.0 else timeMs.last() - timeMs.first()

    /** Index of the sample nearest to [ms]. */
    fun indexAt(ms: Double): Int {
        if (timeMs.isEmpty()) return -1
        var lo = 0
        var hi = timeMs.size - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (timeMs[mid] < ms) lo = mid + 1 else hi = mid
        }
        return if (lo > 0 && ms - timeMs[lo - 1] < timeMs[lo] - ms) lo - 1 else lo
    }
}

/**
 * Reads a CSV log: RayTuned's own, or RomRaider-style ("Time (msec)" first). Any column
 * whose header starts with "Time" is used as the time axis.
 */
object LogReader {

    fun read(file: File, maxRows: Int = 500_000): LogData {
        return file.bufferedReader().use { reader ->
            val lines = reader.lineSequence().iterator()
            if (!lines.hasNext()) return@use LogData(file, DoubleArray(0), emptyList())
            val headers = splitCsv(lines.next().removePrefix("\uFEFF"))
            val timeIdx = headers.indexOfFirst { it.trim().startsWith("Time", ignoreCase = true) }
            val timeScale = when {
                timeIdx < 0 -> 1.0
                headers[timeIdx].contains("(sec", ignoreCase = true) || headers[timeIdx].contains("(s)", ignoreCase = true) -> 1000.0
                else -> 1.0
            }

            val time = DoubleList()
            val cols = List(headers.size) { DoubleList() }
            var row = 0
            while (lines.hasNext() && row < maxRows) {
                val line = lines.next()
                if (line.isBlank()) continue
                val cells = splitCsv(line)
                for (c in headers.indices) cols[c].add(cells.getOrNull(c)?.trim()?.toDoubleOrNull() ?: Double.NaN)
                time.add(if (timeIdx >= 0) (cols[timeIdx].last() * timeScale) else row * 100.0)
                row++
            }

            // A row with a broken time value is dropped.
            val keep = (0 until row).filter { !time[it].isNaN() }
            val timeArr = DoubleArray(keep.size) { time[keep[it]] }
            val columns = headers.indices
                .filter { it != timeIdx }
                .map { c -> LogColumn(headers[c].trim(), DoubleArray(keep.size) { cols[c][keep[it]] }) }
                .filter { col -> col.values.any { !it.isNaN() } }
            LogData(file, timeArr, columns)
        }
    }

    internal fun splitCsv(line: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                quoted && ch == '"' && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                ch == ',' && !quoted -> { out += sb.toString(); sb.clear() }
                else -> sb.append(ch)
            }
            i++
        }
        out += sb.toString()
        return out
    }

    /** Growable list of doubles without boxing. */
    private class DoubleList {
        private var data = DoubleArray(1024)
        var size = 0
            private set
        fun add(v: Double) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
        fun last() = data[size - 1]
        operator fun get(i: Int) = data[i]
    }
}
