package com.raytunes

import com.raytunes.definitions.DefinitionSet
import com.raytunes.definitions.EcuFlashXml
import com.raytunes.definitions.layout
import com.raytunes.definitions.RomTable
import com.raytunes.definitions.ScalingExpr
import com.raytunes.definitions.TableReader
import com.raytunes.rom.RomLayouts
import com.raytunes.rom.RomStatus
import com.raytunes.rom.RomVerifier
import com.raytunes.rom.StockRomList
import com.raytunes.rom.StockTrust
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Checks RayTuned against real 2015–2018 WRX ROMs and the subaru-dit-defs EcuFlash definitions.
 * The files are NOT in the project; these tests skip themselves if the folder isn't there.
 * Folder: RAYTUNES_GT86_FILES env var, or C:\Users\Raymond\Documents\GT86 Files.
 */
class WrxRealFilesTest {

    private val root = File(System.getenv("RAYTUNES_GT86_FILES") ?: "C:\\Users\\Raymond\\Documents\\GT86 Files")
    private val romDir = File(root, "wrx-2015-2021/stock-roms")
    /** subaru-dit-defs keeps its EcuFlash files in Metric/ and Imperial/ since late 2026; older copies were flat. */
    private val defDir = File(root, "wrx-2015-2021/subaru-dit-defs/definitions/ecuflash").let { d -> File(d, "Metric").takeIf { it.isDirectory } ?: d }
    private val layout = RomLayouts.FA20DIT_HITACHI_2MB
    private val stockList = StockRomList.parse(File("src/main/assets/stock_roms.csv").readText())

    /** Full 2 MB reads only (LV9N300E_1.5MB.bin is a partial read). */
    private fun roms(): List<File> {
        assumeTrue("ROM folder not found: $romDir", romDir.isDirectory)
        return romDir.listFiles { f -> f.extension == "bin" && f.length() == 0x200000L }!!.sortedBy { it.name }
    }

    private fun rom(id: String): ByteArray {
        val f = File(romDir, "$id.bin")
        assumeTrue("ROM not found: $f", f.isFile)
        return f.readBytes()
    }

    private fun definitions(): DefinitionSet {
        assumeTrue("Definition folder not found: $defDir", defDir.isDirectory)
        val files = defDir.listFiles { f -> f.extension == "xml" }!!.toList()
        return DefinitionSet(files.map { f -> f.inputStream().use(EcuFlashXml::parse) })
    }

    @Test
    fun checksumAndCalIdOnEveryStockRom() {
        val all = roms()
        assertEquals(10, all.size)
        all.forEach { f ->
            val r = f.readBytes()
            assertEquals(f.nameWithoutExtension, layout.calId(r))
            assertTrue("${f.name} checksum", layout.checksum.isValid(r))
        }
    }

    @Test
    fun checksumFixRepairsAnEditAndLeavesStockAlone() {
        val stock = rom("LF75300S")
        val fixedStock = stock.copyOf().also(layout.checksum::fix)
        assertTrue("fixing a good ROM must change nothing", fixedStock.contentEquals(stock))

        val edited = stock.copyOf()
        edited[0x1C6EE] = (edited[0x1C6EE] + 1).toByte() // injector scaling
        assertFalse(layout.checksum.isValid(edited))
        layout.checksum.fix(edited)
        assertTrue(layout.checksum.isValid(edited))
        val changed = stock.indices.filter { stock[it] != edited[it] }
        assertTrue(changed.all { it == 0x1C6EE || it in layout.checksum.area(stock) })

        // Breaking a marker word is caught even if the sum is balanced again.
        val marker = stock.copyOf()
        marker[0x6000] = 0
        layout.checksum.fix(marker)
        assertFalse(layout.checksum.isValid(marker))
    }

    @Test
    fun builtInListMatchesStockRoms() {
        val verifier = RomVerifier(stockList)
        assertTrue(stockList.entries.count { it.trust == StockTrust.Community && it.romId.startsWith("L") } >= 10)
        roms().forEach { f ->
            val status = verifier.classify(f.readBytes(), layout)
            assertTrue("${f.name}: $status", status is RomStatus.VerifiedStock)
            assertEquals(f.nameWithoutExtension, (status as RomStatus.VerifiedStock).stock.romId)
        }
    }

    @Test
    fun definitionsParseAndIdentifyRoms() {
        val set = definitions()
        val def = set.resolve("LF75300S")!!
        assertTrue(def.missingIncludes.isEmpty())
        assertEquals(layout, def.romId.layout())
        val inj = def.table("Injector Scaling")!!
        assertEquals(0x1C6EE, inj.address)
        assertNotNull(def.scalings[inj.scaling])
        assertTrue(def.tables.size > 100)

        val withDefs = listOf("LF75300H", "LF75300S", "LF79002P", "LF79100P", "LF9C001P", "LF9C100P", "LV9N100B")
        withDefs.forEach { id -> assertEquals(id, set.identify(rom(id))?.xmlId) }
    }

    /** Every file in the current subaru-dit-defs parses, and the 2019+ (SH72544R) ones map to the 2.5 MB layout. */
    @Test
    fun everyDefinitionFileParses() {
        assumeTrue("Definition folder not found: $defDir", defDir.isDirectory)
        val defs = defDir.listFiles { f -> f.extension == "xml" }!!.map { f -> f.inputStream().use(EcuFlashXml::parse) }
        assertTrue("expected the full set, got ${defs.size}", defs.size > 100)
        val late = defs.filter { it.romId.memModel.equals("SH72544R", true) }
        assertTrue(late.isNotEmpty())
        late.forEach { assertEquals(RomLayouts.FA20DIT_HITACHI_2_5MB, it.romId.layout()) }
    }

    @Test
    fun scalingExpressions() {
        assertEquals(6700.0, ScalingExpr("x*0.1953125").eval(34304.0), 1e-9)
        assertEquals(2.608, ScalingExpr("7610.3/x").eval(2918.0), 1e-3)
        assertEquals(32.0, ScalingExpr("((x-32)/1.8+40)*409.6").let { fr -> ScalingExpr("(x/409.6-40)*1.8+32").eval(fr.eval(32.0)) }, 1e-9)
        assertEquals(-4.0, ScalingExpr("-x*2").eval(2.0), 1e-9)
    }






    @Test
    fun tableViewerReadsEveryTable() {
        val set = definitions()
        listOf("LF75300S", "LF9C100P", "LV9N100B").forEach { id ->
            val stock = rom(id)
            val def = set.resolve(set.identify(stock)!!)
            val tables = def.tables.filter { it.type in setOf("1D", "2D", "3D") }
            val failed = tables.mapNotNull { t -> runCatching { TableReader.read(stock, def, t.name) }.exceptionOrNull()?.let { "${t.name}: ${it.message}" } }
            assertTrue("$id: ${failed.size} of ${tables.size} unreadable, e.g. ${failed.take(5)}", failed.isEmpty())
        }
        val stock = rom("LF75300S")
        val def = set.resolve("LF75300S")!!
        // 1D: the rev limit.
        val rev = TableReader.read(stock, def, "Rev Limit RPM")
        assertEquals("6700", rev.text(rev.values[0]))
        // Switch (bloblist) table: shows the definition's name for the stored bytes, e.g. "off".
        val switch = def.tables.first { it.type == "1D" && def.scalings[it.scaling]?.isBlobList == true }
        val sw = TableReader.read(stock, def, switch.name)
        assertTrue("${switch.name}: ${sw.text(sw.values[0])}", sw.text(sw.values[0]) in def.scalings[switch.scaling]!!.blobs.map { it.first })
        // 2D with a static axis: MAF scaling, 64 voltages.
        val maf = TableReader.read(stock, def, "MAF Sensor Scaling")
        assertEquals(64, maf.rows)
        assertEquals("0.000", maf.y!!.labels.first())
        // 3D: wastegate duty, rows = rpm (17), columns = target torque (14).
        val wg = TableReader.read(stock, def, "Wastegate Duty Initial")
        assertEquals(17, wg.rows)
        assertEquals(14, wg.cols)
        // Older definitions called it "Engine Speed (RPM)"; newer ones "Engine Speed" with RPM as the unit.
        assertTrue(wg.y!!.name.contains("RPM") || (wg.y!!.name.contains("Engine Speed") && wg.y!!.units.contains("RPM", ignoreCase = true)))
        // Rpm axis rises down the rows.
        val rpm = wg.y!!.labels.map { it.toDouble() }
        assertTrue((1 until rpm.size).all { rpm[it] > rpm[it - 1] })
    }
}
