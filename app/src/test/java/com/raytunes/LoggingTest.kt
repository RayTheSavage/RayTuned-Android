package com.raytunes

import com.raytunes.logging.DataLogger
import com.raytunes.logging.LogReader
import com.raytunes.logging.LogShare
import com.raytunes.params.StandardParams
import com.raytunes.session.EcuSession
import com.raytunes.sim.SimulatedEcu
import com.raytunes.sim.SimulatedTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LoggingTest {

    @Test
    fun simulatorGivesObdAndDerivedValues() = runBlocking {
        var now = 0L
        val session = EcuSession(SimulatedTransport(SimulatedEcu(clock = { now })))
        session.connect()
        val params = session.availableParams()
        val ids = params.map { it.id }.toSet()
        assertTrue(ids.containsAll(listOf("rpm", "loadGrev", "trimTotal", "catTemp", "absLoad")))

        now = 10_800 // in the pull, around 4370 rpm
        val v = session.sample(params)
        assertNotNull(v["rpm"])
        assertNotNull(v["loadGrev"])
        assertEquals(v["stft"]!! + v["ltft"]!!, v["trimTotal"]!!, 1e-9)
        session.disconnect()
    }

    @Test
    fun boostAddressesPerCalibration() {
        val book = com.raytunes.params.SsmAddressBook
        // LF75300H was traced in full: final duty FFF8B3C8, target boost FFF8B3C0 (SSM uses the low 24 bits).
        assertEquals(0xF8B3C8, book.address("4A10C0D007", "wgdc", "LF75300H"))
        assertEquals(0xF8B3C0, book.address(null, "targetBoost", "LF75300H"))
        assertEquals(0xF8BA18, book.address(null, "wgdcInitial", "LF79100P"))
        assertEquals(0xF8A776, book.address(null, "wgdcInitial", "LV9N101F"))
        assertEquals(null, book.address(null, "wgdc", "LF99999X"))
        assertEquals(null, book.address(null, "fbkc", "LF75300H")) // knock values not mapped yet
        // Target boost decoding: raw 25000 = 107.9 kPa abs -> about 0.95 psi gauge.
        assertEquals(((25000 + 3404) / 256.0 - 101.325) * 0.145038, com.raytunes.params.StandardParams.targetBoostPsi(25000), 1e-9)
    }

    @Test
    fun boostBlockMatchesSubUdsLoggerAddresses() {
        val table = com.raytunes.params.EcuIdTable.parse(File("src/main/assets/ecu-ids.csv").readText())
        val defs = File("src/main/assets/DIT_Logger_SUBUDS.xml").inputStream().use {
            com.raytunes.params.SubUdsDefinitions.parse(it)
        }
        val targetBoostDef = defs.first { it.id == "L11" || it.id == "E6" }
        val wgdcDef = defs.first { it.id == "L13" }
        val book = com.raytunes.params.SsmAddressBook
        var checked = 0
        for (cal in book.boostBlock.keys) {
            val ecuId = table.forCalibration(cal)?.takeIf { it.isNotEmpty() } ?: continue
            val xmlTb = targetBoostDef.addresses[ecuId]?.first ?: continue
            val xmlWgdc = wgdcDef.addresses[ecuId]?.first ?: continue
            val bookTb = book.address(null, "targetBoost", cal)!!.toLong() or 0xFF000000L
            val bookWgdc = book.address(null, "wgdc", cal)!!.toLong() or 0xFF000000L
            assertEquals("$cal ($ecuId) targetBoost", xmlTb, bookTb)
            assertEquals("$cal ($ecuId) wgdc", xmlWgdc, bookWgdc)
            checked++
        }
        assertTrue("Expected to cross-check boostBlock entries against DIT_Logger_SUBUDS.xml, got $checked", checked >= 10)
    }

    @Test
    fun connectFindsTheWrxCalibration() = runBlocking {
        val rom = ByteArray(0x200000)
        "LF79100P".toByteArray().copyInto(rom, 0x37C51)
        val session = EcuSession(SimulatedTransport(SimulatedEcu(rom = { rom })))
        val info = session.connect()
        assertEquals("LF79100P", info.calId)
        session.disconnect()
        // Without memory reads (or an unknown ROM) there's no calibration and no boost RAM values.
        val plain = EcuSession(SimulatedTransport(SimulatedEcu()))
        assertEquals(null, plain.connect().calId)
        plain.disconnect()
    }

    @Test
    fun readsLogCsv() {
        val f = File.createTempFile("log", ".csv")
        f.writeText(
            "Time (msec),Engine Speed (rpm),\"Boost, gauge (psi)\",Knock (deg)\n" +
                "0,2200,-8.1,\n100,2300,-7.9,0.0\n200,2500,1.5,-1.4\n\n",
        )
        val log = LogReader.read(f)
        assertEquals(3, log.rows)
        assertEquals(listOf("Engine Speed", "Boost, gauge", "Knock"), log.columns.map { it.name })
        assertEquals("psi", log.columns[1].unit)
        assertEquals(-8.1, log.columns[1].min, 1e-9)
        assertEquals(1.5, log.columns[1].max, 1e-9)
        assertTrue(log.columns[2].values[0].isNaN())
        assertEquals(1, log.indexAt(130.0))
        assertEquals(200.0, log.durationMs, 1e-9)
        f.delete()
    }

    @Test
    fun sharedMetaHasNoVin() {
        val meta = """{
  "vehicle": {
    "vin": "JF1VA1A60G9812345",
    "romId": "4B12345"
  }
}"""
        val out = LogShare.withoutVin(meta)
        assertFalse(out.contains("JF1VA1A60G9812345"))
        assertTrue(out.contains("\"vin\": null"))
        assertTrue(out.contains("\"romId\": \"4B12345\""))
        assertEquals("{\"vin\": null}", LogShare.withoutVin("{\"vin\": null}"))
    }

    @Test
    fun logReaderStripsBomAndHandlesUppercaseSecondsUnit() {
        val f = File.createTempFile("bomlog", ".csv")
        f.writeText("\uFEFFTime (S),Engine Speed (rpm)\n0.0,2000\n0.5,3000\n")
        val log = LogReader.read(f)
        assertEquals(2, log.rows)
        assertEquals(500.0, log.durationMs, 1e-6)
        assertEquals(listOf("Engine Speed"), log.columns.map { it.name })
        f.delete()
    }

    @Test
    fun dataLoggerPreventsCollisionsCleansShareCopyAndSkipsNonFinite() {
        val dir = java.nio.file.Files.createTempDirectory("raytuned_logger_test").toFile()
        try {
            val logger = DataLogger(dir)
            val cols = listOf(StandardParams.get("rpm")!!, StandardParams.get("boost")!!)
            val w1 = logger.start(cols, null, "1.0")
            val w2 = logger.start(cols, null, "1.0")
            assertTrue("Same-second starts must produce distinct files", w1.csvFile != w2.csvFile)
            w1.write(mapOf("rpm" to 3000.0, "boost" to Double.NaN))
            w1.write(mapOf("rpm" to Double.POSITIVE_INFINITY, "boost" to 12.5))
            w1.close()
            w2.close()

            val csvText = w1.csvFile.readText()
            assertFalse("Non-finite NaN must not be written to CSV", csvText.contains("NaN"))
            assertFalse("Non-finite Infinity must not be written to CSV", csvText.contains("Infinity"))

            val shareCopy = File(File(dir, "share").apply { mkdirs() }, logger.metaFor(w1.csvFile).name)
            shareCopy.writeText("{}")
            logger.delete(w1.csvFile)
            assertFalse(w1.csvFile.exists())
            assertFalse(logger.metaFor(w1.csvFile).exists())
            assertFalse("share/ copy must be deleted with log", shareCopy.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
