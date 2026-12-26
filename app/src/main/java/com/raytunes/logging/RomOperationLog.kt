package com.raytunes.logging

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A line-by-line log of one ROM read or write, so a bench failure can be seen afterwards and fixed
 * rather than guessed at. Every console note for that job (voltage checks, which backup was used,
 * "Writing… 45%", the exact error) is mirrored here as it happens, flushed to disk after every line —
 * so even a crash or a force-kill mid-write leaves everything up to that point on the phone.
 *
 * Turn on "Show raw traffic" (Connect tab) before starting a job to also capture every adapter command
 * and CAN frame in this same file: that goes through the console too, so it's mirrored here for free,
 * at the cost of a much bigger file and a slower transfer — worth it for the first real bench run.
 */
class RomOperationLog private constructor(val file: File) {
    private val writer = file.bufferedWriter()
    private val lock = Any()

    /** Appends one timestamped line and flushes immediately. */
    fun write(line: String) {
        synchronized(lock) {
            runCatching {
                writer.write("${timeFormat.format(Date())}  $line")
                writer.newLine()
                writer.flush()
            }
        }
    }

    fun close() {
        synchronized(lock) { runCatching { writer.close() } }
    }

    companion object {
        private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        private val fileStamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)

        /** Starts a new log file for [kind] (e.g. "backup", "write") inside [dir], creating it if needed. */
        fun start(dir: File, kind: String): RomOperationLog {
            dir.mkdirs()
            return RomOperationLog(File(dir, "rom_${kind}_${fileStamp.format(Date())}.log"))
        }
    }
}
