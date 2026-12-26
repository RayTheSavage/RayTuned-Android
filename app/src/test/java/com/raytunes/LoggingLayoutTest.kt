package com.raytunes

import com.raytunes.params.Fa24Dids
import com.raytunes.params.LoggingLayout
import com.raytunes.params.ParamSource
import com.raytunes.params.StandardParams
import com.raytunes.params.SubUdsDefinitions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LoggingLayoutTest {

    private val subUdsDefs = File("src/main/assets/DIT_Logger_SUBUDS.xml")
        .inputStream()
        .use(SubUdsDefinitions::parse)

    private val fa24Dids = Fa24Dids.parse(
        File("src/main/assets/FA24DIT_LHBKC40M_Torque.csv").readText(),
        File("src/main/assets/FA24DIT_LHBKC40M_DIDs.csv").readText(),
    )

    private val expectedShDefaults = listOf(
        "subuds_J01", // Engine Speed
        "subuds_J02", // Coolant Temperature
        "subuds_J03", // Intake Air Temperature
        "subuds_J04", // Ignition Timing
        "subuds_J05", // Mass Airflow
        "subuds_J06", // MAF Sensor Voltage
        "subuds_J08", // Manifold Relative Pressure (Boost)
        "subuds_J09", // Barometric Pressure
        "subuds_J10", // Wastegate Duty
        "subuds_J12", // Battery Voltage
        "subuds_J14", // Knock Learning (DAM)
        "subuds_J15", // Throttle Position
        "subuds_J20", // Closed Loop Target (Lambda)
        "subuds_J21", // Fuel Correction (STFT)
        "subuds_J28", // Long-Term Fuel Trim
        "subuds_J33", // Accelerator Pedal
        "subuds_J35", // A/F Sensor Lambda
        "subuds_J36", // Calculated Engine Load (OBD)
        "subuds_J37", // Injector Pulse Width
        "subuds_L04", // Feedback Knock Correction
        "subuds_L05", // Fine Learning Knock Correction
        "subuds_L09", // Fuel Rail Pressure
        "subuds_L11", // Target Boost
    )

    @Test
    fun subUdsPresentExcludesObdDerivedAndMode22FromAvailableAndSelection() {
        val subUds = SubUdsDefinitions.forEcu(subUdsDefs, "CD29B07087")
        val mode22 = Fa24Dids.paramsGeneric(fa24Dids)
        val combined = StandardParams.all + subUds + mode22

        val filtered = LoggingLayout.filterLoggingParams(combined)
        assertEquals(subUds.size, filtered.size)
        assertTrue(filtered.all { it.source is ParamSource.SubUds })
        assertTrue(filtered.none { it.source is ParamSource.Obd || it.source is ParamSource.Derived || it.source is ParamSource.Did })

        val selected = LoggingLayout.resolveLayout(filtered, emptyList())
        val subUdsIds = filtered.map { it.id }.toSet()
        assertTrue(selected.isNotEmpty())
        assertTrue(selected.all { it in subUdsIds })
        assertEquals(expectedShDefaults, selected)
    }

    @Test
    fun legacySavedObdIdsMigrateToSubUdsTwinsAndDropNonSubUdsItems() {
        val subUds = SubUdsDefinitions.forEcu(subUdsDefs, "CD29B07087")
        val filtered = LoggingLayout.filterLoggingParams(StandardParams.all + subUds + Fa24Dids.paramsGeneric(fa24Dids))
        val subUdsIds = filtered.map { it.id }.toSet()

        val selected = LoggingLayout.resolveLayout(
            filtered,
            savedOrder = listOf("rpm", "boost", "oil", "subuds_J01", "did_10A1"),
        )

        assertEquals("subuds_J01", selected[0])
        assertEquals("subuds_J08", selected[1])
        assertFalse("OBD Oil Temp must be dropped", "oil" in selected)
        assertFalse("OBD rpm must be migrated, not kept", "rpm" in selected)
        assertFalse("Derived boost must be migrated, not kept", "boost" in selected)
        assertFalse("Mode 22 DID must be dropped", "did_10A1" in selected)
        assertEquals("Duplicate rpm + subuds_J01 must collapse", 1, selected.count { it == "subuds_J01" })
        assertTrue(selected.all { it in subUdsIds })
    }

    @Test
    fun savedOrderWithOnlyUnsupportedItemsFallsBackToSubUdsDefaults() {
        val subUds = SubUdsDefinitions.forEcu(subUdsDefs, "CD29B07087")
        val filtered = LoggingLayout.filterLoggingParams(StandardParams.all + subUds)

        val selected = LoggingLayout.resolveLayout(filtered, savedOrder = listOf("oil", "did_10A1"))
        assertEquals(expectedShDefaults, selected)
    }

    @Test
    fun resetLayoutRestoresFullSubUdsDefaultSetOnSh7254xAndRh850() {
        val shFiltered = LoggingLayout.filterLoggingParams(
            StandardParams.all + SubUdsDefinitions.forEcu(subUdsDefs, "CD29B07087") + Fa24Dids.paramsGeneric(fa24Dids),
        )
        assertEquals(expectedShDefaults, LoggingLayout.defaultLayout(shFiltered))
        assertEquals(LoggingLayout.resolveLayout(shFiltered, emptyList()), LoggingLayout.defaultLayout(shFiltered))

        val rhFiltered = LoggingLayout.filterLoggingParams(
            StandardParams.all + SubUdsDefinitions.forEcu(subUdsDefs, "E52CA07007") + Fa24Dids.params(fa24Dids),
        )
        assertTrue(rhFiltered.isNotEmpty())
        assertTrue(rhFiltered.all { it.source is ParamSource.SubUds })
        val rhDefaults = LoggingLayout.defaultLayout(rhFiltered)
        assertEquals(13, rhDefaults.size)
        assertTrue(rhDefaults.containsAll(listOf("subuds_D700C", "subuds_D10A1", "subuds_D1113", "subuds_D1114", "subuds_D130C")))
        assertEquals(LoggingLayout.resolveLayout(rhFiltered, emptyList()), rhDefaults)
    }

    @Test
    fun renumberedGitHubSubUdsIdsStillMatchDefaultsByName() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <logger><protocols><protocol id="SUBUDS"><ecuparams>
              <ecuparam id="P8" name="Engine Speed"><ecu id="CD29B07087"><address length="2">0xF80000</address></ecu><conversions><conversion units="rpm" expr="x/4" format="0" storagetype="uint16"/></conversions></ecuparam>
              <ecuparam id="P25" name="Manifold Relative Pressure"><ecu id="CD29B07087"><address length="2">0xF80004</address></ecu><conversions><conversion units="psi" expr="x*0.01" format="0.0" storagetype="int16"/></conversions></ecuparam>
              <ecuparam id="E10" name="Feedback Knock Correction"><ecu id="CD29B07087"><address length="1">0xF80008</address></ecu><conversions><conversion units="deg" expr="x*0.35" format="0.00" storagetype="int8"/></conversions></ecuparam>
              <ecuparam id="E6" name="Target Boost"><ecu id="CD29B07087"><address length="2">0xF8000C</address></ecu><conversions><conversion units="psi" expr="x*0.01" format="0.0" storagetype="int16"/></conversions></ecuparam>
              <ecuparam id="X99" name="Unrelated Sensor"><ecu id="CD29B07087"><address length="1">0xF80010</address></ecu><conversions><conversion units="v" expr="x" format="0.0" storagetype="uint8"/></conversions></ecuparam>
            </ecuparams></protocol></protocols></logger>
        """.trimIndent()
        val parsed = SubUdsDefinitions.parse(xml.byteInputStream())
        val ecuParams = SubUdsDefinitions.forEcu(parsed, "CD29B07087")
        assertEquals(
            listOf("subuds_P8", "subuds_P25", "subuds_E10", "subuds_E6"),
            LoggingLayout.defaultLayout(ecuParams),
        )
    }

    @Test
    fun fallbackWithoutSubUdsPreservesObdDerivedAndMode22Params() {
        val mode22 = Fa24Dids.paramsGeneric(fa24Dids)
        val combined = StandardParams.all + mode22

        val filtered = LoggingLayout.filterLoggingParams(combined)
        assertEquals(combined.size, filtered.size)
        assertTrue(filtered.any { it.source is ParamSource.Obd })
        assertTrue(filtered.any { it.source is ParamSource.Derived })
        assertTrue(filtered.any { it.source is ParamSource.Did })

        val resolved = LoggingLayout.resolveLayout(filtered, savedOrder = listOf("rpm", "boost", "oil"))
        assertEquals(listOf("rpm", "boost", "oil"), resolved)

        val defaults = LoggingLayout.defaultLayout(filtered)
        assertEquals(listOf("rpm", "throttle", "stft", "ltft", "coolant", "iat"), defaults)
    }

    @Test
    fun removedDefaultChannelsStayRemovedAcrossReconnects() {
        val subUds = SubUdsDefinitions.forEcu(subUdsDefs, "CD29B07087") + com.raytunes.protocol.FlexFuelParams.all
        val customSaved = listOf("subuds_J01", "subuds_J08", "flex_ethanol")
        val resolved = LoggingLayout.resolveLayout(subUds, savedOrder = customSaved)
        assertEquals(customSaved, resolved)
    }
}
