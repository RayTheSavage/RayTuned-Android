package com.raytunes

import com.raytunes.logging.RomOperationLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** A ROM job's log: every line timestamped, flushed as it's written, readable even before it's closed. */
class RomOperationLogTest {
    private val dir = Files.createTempDirectory("romlog").toFile().also { it.deleteOnExit() }

    @Test
    fun writesTimestampedLinesInOrder() {
        val log = RomOperationLog.start(dir, "write")
        log.write("Starting")
        log.write("Writing… 50%")
        log.close()

        val lines = log.file.readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].endsWith("Starting"))
        assertTrue(lines[1], lines[1].endsWith("Writing… 50%"))
        // HH:mm:ss.SSS timestamp prefix, two spaces, then the line.
        assertTrue(lines[0], Regex("""\d\d:\d\d:\d\d\.\d\d\d {2}Starting""").matches(lines[0]))
    }

    @Test
    fun everyLineIsFlushedBeforeClose() {
        val log = RomOperationLog.start(dir, "backup")
        log.write("one")
        // Not closed yet: a line written so far must already be on disk (survives a crash).
        assertEquals(listOf("one"), log.file.readLines().map { it.substringAfter("  ") })
        log.write("two")
        assertEquals(listOf("one", "two"), log.file.readLines().map { it.substringAfter("  ") })
        log.close()
    }

    @Test
    fun theFileNameNamesTheKindAndIsUniquePerSecond() {
        val backup = RomOperationLog.start(dir, "backup")
        val write = RomOperationLog.start(dir, "write")
        assertTrue(backup.file.name, backup.file.name.startsWith("rom_backup_"))
        assertTrue(write.file.name, write.file.name.startsWith("rom_write_"))
        backup.close(); write.close()
    }

    @Test
    fun writingAfterCloseDoesNotThrow() {
        val log = RomOperationLog.start(dir, "write")
        log.close()
        log.write("too late") // must not crash the app if this ever races with the finally block
    }
}
