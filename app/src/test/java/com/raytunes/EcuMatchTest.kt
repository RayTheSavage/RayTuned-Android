package com.raytunes

import com.raytunes.params.EcuIdTable
import com.raytunes.params.EcuMatch
import com.raytunes.params.EcuMatchKind
import com.raytunes.params.SubUdsDefinitions
import com.raytunes.params.SubUdsParam
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EcuMatchTest {

    private val table: EcuIdTable by lazy {
        EcuIdTable.parse(File("src/main/assets/ecu-ids.csv").readText())
    }

    private val defs: List<SubUdsParam> by lazy {
        val dit = File("src/main/assets/DIT_Logger_SUBUDS.xml").inputStream().use { SubUdsDefinitions.parse(it) }
        val h4na = File("src/main/assets/H4NA_Logger_SUBUDS.xml").inputStream().use { SubUdsDefinitions.parse(it) }
        dit + h4na
    }

    private fun stripEcuId(list: List<SubUdsParam>, ecuId: String): List<SubUdsParam> =
        list.map { p ->
            SubUdsParam(
                id = p.id,
                name = p.name,
                units = p.units,
                expr = p.expr,
                storageType = p.storageType,
                format = p.format,
                addresses = p.addresses.filterKeys { it != ecuId },
                littleEndian = p.littleEndian,
            )
        }

    @Test
    fun exactAndCalibrationMatches() {
        val exact = EcuMatch.find(defs, table, "A669B07007", "LF75301K")
        assertEquals(EcuMatchKind.EXACT, exact.kind)
        assertEquals("A669B07007", exact.ecuId)
        assertEquals("", exact.note)

        val tuned = EcuMatch.find(defs, table, "A669B06F87", "LF75301K")
        assertEquals(EcuMatchKind.CALIBRATION, tuned.kind)
        assertEquals("A669B07007", tuned.ecuId)
        assertEquals("matched by calibration", tuned.note)
    }

    @Test
    fun allEightNewManualWrxAfterTuneMatchTheirStockId() {
        val cases = listOf(
            Triple("LF75400S", "8B145A7587", "8B145A7607"),
            Triple("LF75402S", "8B145A7787", "8B145A7807"),
            Triple("LF75403S", "8B145A7887", "8B145A7907"),
            Triple("LF75402H", "A629B07187", "A629B07207"),
            Triple("LF75301K", "A669B06F87", "A669B07007"),
            Triple("LF79101P", "B029B07087", "B029B07107"),
            Triple("LF9C101P", "B229B07087", "B229B07107"),
            Triple("LF9G001T", "CD29B06F87", "CD29B07007"),
        )
        for ((cal, tunedId, stockId) in cases) {
            val m = EcuMatch.find(defs, table, tunedId, cal)
            assertEquals("$cal ($tunedId)", EcuMatchKind.CALIBRATION, m.kind)
            assertEquals("$cal ($tunedId)", stockId, m.ecuId)
        }
    }

    @Test
    fun tuned2020WrxMatchesByCalibrationWhenHandAddedAliasIsAbsent() {
        val withoutAlias = stripEcuId(defs, "CD29B07087")
        val m = EcuMatch.find(withoutAlias, table, "CD29B07087", "LF9G002T")
        assertEquals(EcuMatchKind.CALIBRATION, m.kind)
        assertEquals("CD29B07107", m.ecuId)
        assertEquals("matched by calibration", m.note)
    }

    @Test
    fun missingEcuIdStillMatchesByCalibration() {
        val m = EcuMatch.find(defs, table, null, "LF9G002T")
        assertEquals(EcuMatchKind.CALIBRATION, m.kind)
        assertEquals("CD29B07107", m.ecuId)
    }

    @Test
    fun mismatchedPrefixUnknownAndUnlistedStockIdsReturnNothing() {
        // Tuned ID prefix B029B0 != LF75300H stock prefix (A629B0): refuse
        val mismatch = EcuMatch.find(defs, table, "B029B07087", "LF75300H")
        assertFalse(mismatch.found)
        assertEquals(EcuMatchKind.UNSURE, mismatch.kind)
        assertEquals("A tune changed this ECU's ID, so knock isn't available.", mismatch.whyStandard)

        // Tuned ID with no calibration
        val noCal = EcuMatch.find(defs, table, "B029B07087", null)
        assertFalse(noCal.found)
        assertEquals(EcuMatchKind.UNSURE, noCal.kind)

        // Tuned ID with unknown calibration
        val unknownCal = EcuMatch.find(defs, table, "B029B07087", "ZZ9Z999Z")
        assertFalse(unknownCal.found)
        assertEquals(EcuMatchKind.UNSURE, unknownCal.kind)

        // Stock ID not listed in logger files (even if cal is in table) -> NONE, never guess
        val unlistedStock = EcuMatch.find(defs, table, "A929703007", "ZA1JF00C")
        assertFalse(unlistedStock.found)
        assertEquals(EcuMatchKind.NONE, unlistedStock.kind)
        assertEquals("No logger definition matches this ECU, so knock isn't available.", unlistedStock.whyStandard)

        // Neither ECU ID nor calibration
        val neither = EcuMatch.find(defs, table, null, null)
        assertFalse(neither.found)
        assertEquals(EcuMatchKind.NONE, neither.kind)
        assertNull(neither.ecuId)
    }

    @Test
    fun calibrationLookupIsCaseSensitive() {
        // Verify case sensitivity directly on EcuIdTable
        val t = EcuIdTable.parse("LF9C000A,B229B07107\nLF9C000a,B229B07207\n")
        assertEquals("B229B07107", t.forCalibration("LF9C000A"))
        assertEquals("B229B07207", t.forCalibration("LF9C000a"))
        assertNull(t.forCalibration("lf9c000a"))
    }

    @Test
    fun everyListedCalibrationMatchesItsOwnIdWhenLoweredBy0x80() {
        val allListed = defs.flatMapTo(HashSet()) { it.addresses.keys }
        var checked = 0
        for ((cal, stockId) in table.calibrations) {
            if (stockId.isEmpty() || stockId !in allListed || stockId.length != 10) continue
            val low2 = stockId.substring(6).toInt(16)
            val tunedId = stockId.substring(0, 6) + "%04X".format((low2 - 0x80) and 0xFFFF)
            val m = EcuMatch.find(defs, table, tunedId, cal)
            if (cal == "LF9G002T" && tunedId == "CD29B07087") {
                // Hand-added alias in the app's bundled XML shares identical addresses
                assertTrue("LF9G002T should match", m.found)
            } else {
                assertEquals("$cal ($tunedId -> $stockId)", stockId, m.ecuId)
            }
            checked++
        }
        assertTrue("Expected many listed calibrations in ecu-ids.csv, got $checked", checked > 50)
    }
}
