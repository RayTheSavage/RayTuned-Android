package com.raytunes.logging

import com.raytunes.params.Parameter
import com.raytunes.session.EcuInfo
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileWriter
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Log format (see LOG_FORMAT.md):
 *   name.csv        "Time (msec),Engine Speed (rpm),Boost (psi),..."  one row per sample.
 *                   Same style as RomRaider logs, so Datazap, MegaLogViewer, Virtual Dyno
 *                   and Excel all open it.
 *   name.meta.json  VIN, ROM ID, app version, and what every column is and where it came
 *                   from. The future tune editor uses this to match logs to the right ROM.
 */
class DataLogger(private val dir: File) {

    @Synchronized
    fun start(columns: List<Parameter>, info: EcuInfo?, appVersion: String): LogWriter {
        dir.mkdirs()
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
        var csv = File(dir, "raytuned_$stamp.csv")
        var suffix = 1
        while (csv.exists()) {
            csv = File(dir, "raytuned_${stamp}_$suffix.csv")
            suffix++
        }
        return LogWriter(csv, metaFor(csv), columns, info, appVersion)
    }

    fun list(): List<File> =
        dir.listFiles { f -> f.extension == "csv" }?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun metaFor(csv: File): File = File(csv.parentFile, csv.nameWithoutExtension + ".meta.json")

    fun delete(csv: File) {
        val meta = metaFor(csv)
        csv.delete()
        meta.delete()
        csv.parentFile?.let { parent ->
            val shareDir = File(parent, "share")
            File(shareDir, meta.name).delete()
            File(shareDir, csv.name).delete()
        }
    }
}

class LogWriter internal constructor(
    val csvFile: File,
    private val metaFile: File,
    private val columns: List<Parameter>,
    private val info: EcuInfo?,
    private val appVersion: String,
) : Closeable {

    private val out = BufferedWriter(FileWriter(csvFile))
    private val startNanos = System.nanoTime()
    private val startedAt = Instant.now()
    private var closed = false

    @Volatile var samples = 0
        private set

    init {
        out.write("Time (msec)," + columns.joinToString(",") { csvEscape(it.columnHeader) })
        out.newLine()
        out.flush()
        writeMeta(endedAt = null)
    }

    @Synchronized
    fun write(values: Map<String, Double>) {
        if (closed) return
        val ms = (System.nanoTime() - startNanos) / 1_000_000
        val sb = StringBuilder().append(ms)
        for (p in columns) {
            sb.append(',')
            values[p.id]?.takeIf { it.isFinite() }?.let { sb.append(p.format(it)) }
        }
        out.write(sb.toString())
        out.newLine()
        samples++
        if (samples % 50 == 0) out.flush()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        val durationMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)
        out.flush()
        out.close()
        writeMeta(endedAt = Instant.now(), durationMs = durationMs)
    }

    private fun writeMeta(endedAt: Instant?, durationMs: Long? = null) {
        val rate = if (durationMs != null && durationMs > 0) samples * 1000.0 / durationMs else null
        val cols = columns.joinToString(",\n") { p ->
            "    {\"id\": ${q(p.id)}, \"name\": ${q(p.name)}, \"unit\": ${q(p.unit)}, " +
                "\"header\": ${q(p.columnHeader)}, \"decimals\": ${p.decimals}, \"source\": ${q(p.sourceLabel())}}"
        }
        val json = """
            |{
            |  "format": "raytunes-log",
            |  "formatVersion": 1,
            |  "app": ${q("RayTuned $appVersion")},
            |  "csvFile": ${q(csvFile.name)},
            |  "startedAt": ${q(startedAt.toString())},
            |  "endedAt": ${endedAt?.let { q(it.toString()) } ?: "null"},
            |  "samples": $samples,
            |  "durationMs": ${durationMs ?: "null"},
            |  "avgSampleRateHz": ${rate?.let { String.format(Locale.US, "%.2f", it) } ?: "null"},
            |  "vehicle": {
            |    "model": ${q(info?.vehicle?.name)},
            |    "platform": ${q(info?.vehicle?.platform?.name)},
            |    "vin": ${q(info?.vin)},
            |    "romId": ${q(info?.romId ?: info?.udsEcuId)},
            |    "ssmInit": ${q(info?.ssmInitHex)}
            |  },
            |  "interface": ${q(info?.transportName)},
            |  "timeColumn": "Time (msec)",
            |  "columns": [
            |$cols
            |  ]
            |}
            |""".trimMargin()
        metaFile.writeText(json)
    }

    private fun q(s: String?): String {
        if (s == null) return "null"
        val sb = StringBuilder("\"")
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c < ' ' -> sb.append(String.format(Locale.US, "\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    private fun csvEscape(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n') || s.contains('\r')) {
            "\"" + s.replace("\"", "\"\"") + "\""
        } else {
            s
        }
}

/** Shared logs leave the phone, so the VIN is taken out of the .meta.json copy that goes with them. */
object LogShare {
    private val vin = Regex(""""vin"\s*:\s*("(?:[^"\\]|\\.)*"|null)""")
    fun withoutVin(metaJson: String): String = vin.replace(metaJson, "\"vin\": null")
}
