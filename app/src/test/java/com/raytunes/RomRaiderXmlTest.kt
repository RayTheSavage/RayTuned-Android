package com.raytunes

import com.raytunes.definitions.DefinitionSet
import com.raytunes.definitions.RomRaiderXml
import com.raytunes.definitions.RomTable
import com.raytunes.definitions.TableReader
import com.raytunes.definitions.TableView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Jengacat's RomRaider-format definitions: one <roms> per platform, one <rom> per calibration. */
class RomRaiderXmlTest {

    private val platform = """
        <?xml version="1.0" encoding="UTF-8"?>
        <roms>
         <rom>
          <romid>
           <xmlid>FA20DIT_BASE</xmlid>
           <internalidaddress>0</internalidaddress>
           <internalidstring />
           <memmodel>SH72543</memmodel>
          </romid>
          <table type="1D" name="Injector Scaling" category="Fueling//Injectors &amp; Rail Pressure" storagetype="uint16" endian="big" storageaddress="0x01c6ee">
           <scaling category="Default" units="g/s" expression="x*0.1" to_byte="x/0.1" format="0.0" />
           <scaling category="raw" units="raw" expression="x" to_byte="x" format="0" />
           <description>Base injector size.</description>
          </table>
          <table type="2D" name="Closed Loop Target" category="Fueling//Closed Loop &amp; Fuel Trims" storagetype="uint8" endian="big" sizey="3" storageaddress="0x020000">
           <scaling units="ratio" expression="x/128" to_byte="x*128" format="0.00" />
           <table type="Static Y Axis" name="Engine Speed (RPM)" sizey="3">
            <data>1000</data>
            <data>2000</data>
            <data>3000</data>
           </table>
          </table>
          <table type="BitwiseSwitch" name="(P0335) Crankshaft Position Sensor A Circuit" category="Diagnostics &amp; Switches//DTC Switches" storageaddress="0x0d3359">
           <bit position="0" name="DTC Enabled" />
           <description>1 = can set, 0 = never sets.</description>
          </table>
          <table type="3D" name="(P000A) Intake Camshaft Position Slow Response (Bank 1)" category="Diagnostics &amp; Switches//DTC Switches" storagetype="uint8" endian="big" sizex="2" sizey="1" swapxy="true" skipCells="100" mask="04" storageaddress="0x421e0">
           <scaling units="1 = yes, 0 = no" expression="x" to_byte="x" format="0" />
           <table type="Static X Axis" name="DTC Enabled | Triggers Fail-Safe" sizex="2">
            <data>Enabled</data>
            <data>Fail-Safe</data>
           </table>
           <table type="Static Y Axis" name="" sizey="1">
            <data>P000A</data>
           </table>
           <description>Left cell, Enabled. Right cell, Fail-Safe.</description>
          </table>
         </rom>
         <rom base="FA20DIT_BASE">
          <romid>
           <xmlid>LF75300S</xmlid>
           <internalidaddress>20000</internalidaddress>
           <internalidstring>LF75300S</internalidstring>
           <memmodel>SH72543</memmodel>
          </romid>
          <table type="1D" name="Injector Scaling" storageaddress="0x019000" />
         </rom>
         <rom base="LF75300S">
          <romid>
           <xmlid>LF75300T</xmlid>
           <internalidaddress>20000</internalidaddress>
           <internalidstring>LF75300T</internalidstring>
           <memmodel>SH72543</memmodel>
          </romid>
         </rom>
        </roms>
    """.trimIndent()

    @Test
    fun parsesEveryRomInThePlatformFile() {
        val defs = platform.byteInputStream().use(RomRaiderXml::parseAll)
        assertEquals(listOf("FA20DIT_BASE", "LF75300S", "LF75300T"), defs.map { it.xmlId })
        assertTrue(defs[0].isBase)
        assertTrue(!defs[1].isBase)
    }

    @Test
    fun chainedBaseInheritanceResolvesThroughAnIntermediateRom() {
        val defs = platform.byteInputStream().use(RomRaiderXml::parseAll)
        val set = DefinitionSet(defs)
        // LF75300T has no tables of its own at all: everything comes from LF75300S, which itself
        // overrides Injector Scaling's address from the base and inherits the rest.
        val resolved = set.resolve("LF75300T")!!
        val injector = resolved.table("Injector Scaling")!!
        assertEquals(0x019000, injector.address) // from LF75300S's override, not the base's 0x01c6ee
        assertEquals("Fueling//Injectors & Rail Pressure", injector.category) // inherited from base
        assertEquals("Base injector size.", injector.description)
        assertTrue(resolved.table("Closed Loop Target") != null) // inherited straight from the base
    }

    @Test
    fun aDefaultScalingIsPickedWhenATableOffersMoreThanOne() {
        val defs = platform.byteInputStream().use(RomRaiderXml::parseAll)
        val set = DefinitionSet(defs)
        val resolved = set.resolve("FA20DIT_BASE")!!
        assertEquals("g/s", resolved.scalings.getValue(resolved.table("Injector Scaling")!!.scaling!!).units)
    }

    @Test
    fun aBitwiseSwitchBecomesADtcBitRomTableCanFlip() {
        val defs = platform.byteInputStream().use(RomRaiderXml::parseAll)
        val set = DefinitionSet(defs)
        val resolved = set.resolve("FA20DIT_BASE")!!
        val t = RomTable.find(resolved, "(P0335) Crankshaft Position Sensor A Circuit")!!
        assertEquals(0, t.dtcBit)
        val rom = ByteArray(0x0d3400)
        val on = t.changeBit(rom, 0, true)
        on.bytes.copyInto(rom, on.address)
        val view = TableReader.read(rom, resolved, t.def.name)
        assertEquals("Enabled", view.text(view.values[0]))
    }

    @Test
    fun aFa20ditMaskSwitchSplitsIntoTwoCleanBitSwitches() {
        val defs = platform.byteInputStream().use(RomRaiderXml::parseAll)
        val set = DefinitionSet(defs)
        val resolved = set.resolve("FA20DIT_BASE")!!
        val enabledName = "(P000A) Intake Camshaft Position Slow Response (Bank 1) — Enabled"
        val failSafeName = "(P000A) Intake Camshaft Position Slow Response (Bank 1) — Fail-Safe"
        val enabled = RomTable.find(resolved, enabledName)!!
        val failSafe = RomTable.find(resolved, failSafeName)!!
        assertEquals(2, enabled.dtcBit) // mask "04" -> bit 2
        assertEquals(2, failSafe.dtcBit)
        assertEquals(0x421e0, enabled.address)
        assertEquals(0x421e0 + 100, failSafe.address) // skipCells apart, same bit
        val rom = ByteArray(0x0d3400)
        val on = enabled.changeBit(rom, 2, true)
        on.bytes.copyInto(rom, on.address)
        assertEquals("Enabled", TableReader.read(rom, resolved, enabledName).let { it.text(it.values[0]) })
        assertEquals("Disabled", TableReader.read(rom, resolved, failSafeName).let { it.text(it.values[0]) })
    }

    @Test
    fun aStaticAxisReadsItsOwnLiteralLabels() {
        val defs = platform.byteInputStream().use(RomRaiderXml::parseAll)
        val set = DefinitionSet(defs)
        val resolved = set.resolve("FA20DIT_BASE")!!
        val rom = ByteArray(0x020010)
        val view = TableReader.read(rom, resolved, "Closed Loop Target")
        assertEquals(listOf("1000", "2000", "3000"), view.y!!.labels)
    }

    @Test
    fun identifyFindsTheRightCalibrationByItsInternalIdString() {
        val defs = platform.byteInputStream().use(RomRaiderXml::parseAll)
        val set = DefinitionSet(defs)
        val rom = ByteArray(0x20000 + 16)
        "LF75300T".toByteArray(Charsets.US_ASCII).copyInto(rom, 0x20000)
        assertEquals("LF75300T", set.identify(rom)?.xmlId)
        assertNull(set.identify(ByteArray(10))) // too short to hold the ID anywhere
    }

    @Test
    fun aSingleRomRoundTripsThroughSerializeAndParseOne() {
        val defs = platform.byteInputStream().use(RomRaiderXml::parseAll)
        val base = defs.first { it.xmlId == "FA20DIT_BASE" }
        val bytes = RomRaiderXml.serialize(base)
        val reparsed = bytes.inputStream().use(RomRaiderXml::parseOne)
        assertEquals(base.xmlId, reparsed.xmlId)
        assertEquals(base.tables.map { it.name }.sorted(), reparsed.tables.map { it.name }.sorted())
        val rt = RomTable.find(DefinitionSet(listOf(reparsed)).resolve(reparsed), "(P0335) Crankshaft Position Sensor A Circuit")!!
        assertEquals(0, rt.dtcBit)
    }

    @Test
    fun parseOneRefusesAFileWithMoreThanOneRom() {
        assertTrue(runCatching { platform.byteInputStream().use(RomRaiderXml::parseOne) }.isFailure)
    }

    @Test
    fun tableViewDecimalsOfSupportsPrintfAndRomRaiderDecimalFormat() {
        assertEquals(2, TableView.decimalsOf(null))
        assertEquals(2, TableView.decimalsOf("%.2f"))
        assertEquals(3, TableView.decimalsOf("%0.3f"))
        assertEquals(0, TableView.decimalsOf("%d"))
        assertEquals(0, TableView.decimalsOf("0"))
        assertEquals(1, TableView.decimalsOf("0.0"))
        assertEquals(2, TableView.decimalsOf("0.00"))
        assertEquals(3, TableView.decimalsOf("0.000"))
        assertEquals(2, TableView.decimalsOf("#,##0.00"))
    }

    @Test
    fun tableViewMinMaxIgnoresNonFiniteValues() {
        val view = TableView(
            name = "Test", category = null, description = null, units = "",
            rows = 2, cols = 2,
            values = doubleArrayOf(Double.NaN, -5.0, Double.POSITIVE_INFINITY, 12.5),
            decimals = 1, x = null, y = null,
        )
        assertEquals(-5.0, view.min, 1e-9)
        assertEquals(12.5, view.max, 1e-9)
        val allNan = TableView(
            name = "Empty", category = null, description = null, units = "",
            rows = 1, cols = 2,
            values = doubleArrayOf(Double.NaN, Double.NEGATIVE_INFINITY),
            decimals = 1, x = null, y = null,
        )
        assertEquals(0.0, allNan.min, 1e-9)
        assertEquals(0.0, allNan.max, 1e-9)
    }
}
