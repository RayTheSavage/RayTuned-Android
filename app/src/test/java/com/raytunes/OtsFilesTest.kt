package com.raytunes

import com.raytunes.rom.RomFiles
import com.raytunes.rom.RomLayouts
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The real 2015-2026 WRX OTS tune images in the engine_roms folder are saved encrypted by another tool.
 * RayTuned must refuse every one of them: no viewing, no writing, nothing decrypted. Skipped where the
 * folder isn't present.
 */
class OtsFilesTest {
    private val dir = System.getenv("RAYTUNES_OTS_CAPTURES")?.let(::File)
        ?: listOf("U:/RayTuned/keys/engine_roms", "Y:/RayTuned/keys/engine_roms").map(::File).firstOrNull { it.isDirectory }

    private fun files(): List<File> {
        assumeTrue("engine_roms folder not found", dir?.isDirectory == true)
        return dir!!.listFiles { f -> f.name.startsWith("Subaru - WRX - ") || f.name.startsWith("ots_sent") }!!.sortedBy { it.name }
    }

    @Test
    fun everyOtherToolsFileIsRefused() {
        val all = files()
        assumeTrue(all.isNotEmpty())
        all.forEach { f ->
            val b = f.readBytes()
            assertTrue("${f.name} should be seen as encrypted", RomFiles.isOtherToolsEncryptedFile(b))
            assertNull("${f.name} must not be writable", RomFiles.forWrite(b))
            assertTrue("${f.name} must be left untouched", RomFiles.forViewing(b) === b)
            assertTrue("${f.name}: no calibration ID readable", RomLayouts.all.none { it.size == b.size && it.calId(b) != null })
        }
    }
}
