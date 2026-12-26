package com.raytunes

import com.raytunes.definitions.DefinitionSet
import com.raytunes.definitions.EcuFlashXml
import com.raytunes.definitions.RomTable
import com.raytunes.definitions.TableReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * RayTuned's own clean-room definition (tools/make_definition.py) must load in the app and every
 * table in it must read from the real ROM. Skips if the files aren't on this computer.
 */
class OwnDefinitionTest {
    private val root = File(System.getenv("RAYTUNES_GT86_FILES") ?: "C:\\Users\\Raymond\\Documents\\GT86 Files")
    private val xml = File(root, "wrx-2015-2021/raytuned-defs/own/RayTuned_LF75300H.xml")
    private val rom = File(root, "wrx-2015-2021/stock-roms/LF75300H.bin")

    @Test
    fun ownDefinitionReadsEveryTable() {
        assumeTrue(xml.isFile && rom.isFile)
        val bytes = rom.readBytes()
        val set = DefinitionSet(listOf(xml.inputStream().use(EcuFlashXml::parse)))
        val def = set.resolve(set.identify(bytes) ?: error("our definition didn't recognise the ROM"))
        var read = 0
        val failed = mutableListOf<String>()
        for (t in def.tables) {
            runCatching { TableReader.read(bytes, def, t.name) }.onSuccess { read++ }.onFailure { failed += "${t.name}: ${it.message}" }
        }
        assertTrue(failed.take(5).joinToString("\n"), failed.isEmpty())
        println("Own definition: $read tables read")
        // Spot checks against values decoded from the code.
        assertEquals(6700.0, RomTable.find(def, "Rev Limit On (set A)")!!.read(bytes)[0], 0.5)
        val maf = RomTable.find(def, "MAF Sensor Scaling")!!.read(bytes)
        assertEquals(64, maf.size)
        assertEquals(416.39, maf.last(), 0.01)
    }

    /**
     * The merged definition (reference names + RayTuned extras, one standalone file) must read every
     * table, and give exactly the same values as the original reference files resolved through includes.
     */
    @Test
    fun mergedDefinitionsMatchReferenceForEveryRom() {
        val dir = File(root, "wrx-2015-2021/raytuned-defs/merged")
        val refDir = File(root, "wrx-2015-2021/subaru-dit-defs/definitions/ecuflash")
        assumeTrue(dir.isDirectory && refDir.isDirectory)
        val ref = DefinitionSet(refDir.listFiles { f -> f.extension == "xml" }!!.map { f -> f.inputStream().use(EcuFlashXml::parse) })
        val files = dir.listFiles { f -> f.name.endsWith("_merged.xml") }!!.sortedBy { it.name }
        assertEquals(10, files.size)
        for (merged in files) {
            val id = merged.name.removePrefix("RayTuned_").removeSuffix("_merged.xml")
            val romFile = File(root, "wrx-2015-2021/stock-roms/$id.bin")
            checkMerged(merged, romFile.readBytes(), ref.resolve(id), id)
        }
    }

    private fun checkMerged(merged: File, bytes: ByteArray, rdef: com.raytunes.definitions.ResolvedDefinition?, id: String) {
        val m = DefinitionSet(listOf(merged.inputStream().use(EcuFlashXml::parse)))
        val mdef = m.resolve(m.identify(bytes) ?: error("$id: merged definition didn't recognise the ROM"))

        val failed = mutableListOf<String>()
        var extras = 0
        for (t in mdef.tables) {
            runCatching { TableReader.read(bytes, mdef, t.name) }.onFailure { failed += "${t.name}: ${it.message}" }
            if (t.category?.startsWith("RayTuned extra") == true) extras++
        }
        assertTrue("$id: " + failed.take(5).joinToString("\n"), failed.isEmpty())

        var compared = 0
        val differ = mutableListOf<String>()
        if (rdef == null) {
            println("$id merged: ${mdef.tables.size} tables, no reference definition to compare")
            return
        }
        for (t in rdef.tables) {
            val a = runCatching { TableReader.read(bytes, rdef, t.name) }.getOrNull() ?: continue
            val b = TableReader.read(bytes, mdef, t.name)
            compared++
            val same = a.rows == b.rows && a.cols == b.cols &&
                (0 until a.rows).all { r -> (0 until a.cols).all { c -> a.value(r, c) == b.value(r, c) } }
            if (!same) differ += t.name
        }
        assertTrue("$id differ: ${differ.take(5)}", differ.isEmpty())
        println("$id merged: ${mdef.tables.size} tables ($extras RayTuned extras); $compared reference tables identical")
    }
}
