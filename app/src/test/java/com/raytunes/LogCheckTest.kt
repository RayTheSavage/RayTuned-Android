package com.raytunes

import com.raytunes.logging.LogCheck
import com.raytunes.logging.LogCheck.Level
import com.raytunes.logging.LogReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LogCheckTest {

    /** A 10 s log at 20 Hz: cruise, then a full-throttle pull from 3000 to 6500 rpm between 4 s and 8 s. */
    private fun log(
        headers: String = "Time (ms),Engine Speed (rpm),Throttle Position (%),Boost (psi),Target Boost (psi)," +
            "Feedback Knock Correction (deg),Dynamic Advance Multiplier (DAM),Air/Fuel Ratio (AFR),Short Term Fuel Trim (%),Long Term Fuel Trim (%)",
        row: (t: Int, rpm: Double, pull: Boolean) -> List<Double>,
    ): File {
        val f = File.createTempFile("logcheck", ".csv")
        f.deleteOnExit()
        f.bufferedWriter().use { w ->
            w.write(headers + "\n")
            for (i in 0 until 200) {
                val t = i * 50
                val pull = t in 4000..8000
                val rpm = if (pull) 3000 + (t - 4000) * 3500.0 / 4000 else 2200.0
                w.write((listOf(t.toDouble()) + row(t, rpm, pull)).joinToString(",") + "\n")
            }
        }
        return f
    }

    private fun normal(t: Int, rpm: Double, pull: Boolean, knock: Double = 0.0, afr: Double? = null, boostAdd: Double = 0.0) = listOf(
        rpm,
        if (pull) 100.0 else 15.0,
        (if (pull) 17.0 else -8.0) + boostAdd,
        if (pull) 17.0 else -8.0,
        knock,
        1.0,
        afr ?: if (pull) 11.2 else 14.7,
        1.0,
        2.0,
    )

    private fun check(f: File) = LogCheck.check(LogReader.read(f))

    @Test
    fun cleanLogLooksGood() {
        val r = check(log { t, rpm, pull -> normal(t, rpm, pull) })
        assertEquals(Level.Ok, r.worst)
        assertEquals(1, r.pulls)
        assertTrue(r.findings.any { it.title == "No knock" })
        assertTrue(r.findings.any { it.title == "Air/fuel under load OK" })
        assertTrue(r.findings.any { it.title == "Boost follows target" })
        assertTrue(r.findings.any { it.title == "Fuel trims OK" })
        assertTrue(r.skipped.isEmpty())
    }

    @Test
    fun heavyKnockUnderLoadIsDanger() {
        val r = check(log { t, rpm, pull -> normal(t, rpm, pull, knock = if (t in 6000..6200) -4.2 else 0.0) })
        assertEquals(Level.Danger, r.worst)
        val k = r.findings.first { it.title.startsWith("Knock") }
        assertEquals(Level.Danger, k.level)
        assertTrue(k.title, k.title.contains("1 event") && k.title.contains("-4.20"))
        assertEquals(6000.0, k.atMs!!, 1.0)
    }

    @Test
    fun lightKnockAtCruiseIsOnlyANote() {
        val r = check(log { t, rpm, pull -> normal(t, rpm, pull, knock = if (t in 1000..1100) -1.4 else 0.0) })
        assertEquals(Level.Note, r.findings.first { it.title.startsWith("Knock") }.level)
    }

    @Test
    fun leanUnderLoadIsFlagged() {
        val r = check(log { t, rpm, pull -> normal(t, rpm, pull, afr = if (pull && t > 7000) 12.9 else null) })
        val lean = r.findings.first { it.title.startsWith("Lean") }
        assertEquals(Level.Danger, lean.level)
        // Lean at cruise (14.7) is normal and must not be flagged.
        assertTrue(lean.detail, lean.detail.contains("1 time"))
    }

    @Test
    fun boostOvershootIsFlagged() {
        val r = check(log { t, rpm, pull -> normal(t, rpm, pull, boostAdd = if (t in 4500..4700) 3.0 else 0.0) })
        val b = r.findings.first { it.title.startsWith("Boost overshoot") }
        assertEquals(Level.Warning, b.level)
    }

    @Test
    fun romRaiderStyleLogIsUnderstood() {
        val headers = "Time (msec),Engine Speed (rpm),Throttle Opening Angle (%),Manifold Relative Pressure (psi)," +
            "Feedback Knock Correction (degrees),A/F Sensor #1 (AFR)"
        val r = check(log(headers) { t, rpm, pull ->
            listOf(rpm, if (pull) 98.0 else 12.0, if (pull) 16.0 else -9.0, if (t == 6000) -3.5 else 0.0, if (pull) 11.0 else 14.7)
        })
        assertEquals(Level.Danger, r.findings.first { it.title.startsWith("Knock") }.level)
        assertTrue(r.findings.any { it.title == "Air/fuel under load OK" })
        assertTrue(r.findings.any { it.title.startsWith("Peak boost") })
    }

    @Test
    fun missingValuesAreListedAsSkipped() {
        val r = check(log("Time (ms),Engine Speed (rpm)") { _, rpm, _ -> listOf(rpm) })
        assertTrue(r.skipped.any { it.startsWith("Knock") })
        assertTrue(r.skipped.any { it.startsWith("Air/fuel") })
        assertTrue(r.skipped.any { it.startsWith("Boost") })
    }

    @Test
    fun tipInBeforeBoostIsNotLean() {
        // Full throttle at 2600 rpm, 1 psi, 12.2:1 for a moment while the turbo spools: not a lean problem.
        val r = check(log { t, rpm, pull ->
            val spooling = pull && t < 4400
            normal(t, rpm, pull, afr = if (spooling) 12.2 else null).toMutableList().also { if (spooling) it[2] = 1.0 }
        })
        assertTrue(r.findings.none { it.title.startsWith("Lean") })
    }

    @Test
    fun lambdaColumnsAreConvertedToAfrAndCatchLeanPull() {
        for (lambdaHeader in listOf("A/F Sensor Lambda (lambda)", "Lambda (Wideband) (lambda)")) {
            val headers = "Time (ms),Engine Speed (rpm),Throttle Position (%),Boost (psi),$lambdaHeader"
            val r = check(log(headers) { t, rpm, pull ->
                val lam = if (pull && t in 5500..6500) 0.98 else if (pull) 0.76 else 1.00
                listOf(rpm, if (pull) 100.0 else 15.0, if (pull) 17.0 else -8.0, lam)
            })
            val lean = r.findings.firstOrNull { it.title.startsWith("Lean") }
            assertTrue("Expected lean finding for $lambdaHeader, got ${r.findings.map { it.title }}", lean != null)
            assertEquals("Expected Danger for 0.98 lambda (~14.4 AFR) on $lambdaHeader", Level.Danger, lean!!.level)
            assertTrue(lean.title, lean.title.contains("14.4"))
        }
    }

    @Test
    fun subudsColumnsPsiMapMinusBaroAndNoFalseIdleOvershoot() {
        // 1. Default SUBUDS STFT/LTFT aliases + psi MAP-Baro + C temps + L06/L07 excluded from FBKC.
        val headers = "Time (ms),Engine Speed (rpm),Throttle Position (%),Manifold Absolute Pressure (psia)," +
            "Barometric Pressure (psia),Fuel Correction (%),Long-Term Fuel Trim (Learned Cell) (%)," +
            "Knock Correction Advance (degrees),Total Knock Correction (degrees)," +
            "Coolant Temperature (C),Intake Air Temperature (°C)"
        val r = check(log(headers) { _, rpm, pull ->
            listOf(
                rpm,
                if (pull) 100.0 else 15.0,
                if (pull) 31.7 else 6.7, // 31.7 - 14.7 = 17.0 psi boost
                14.7,
                6.0,
                8.0, // total trim = +14% -> Warning
                -4.0, // L06 advance (must NOT match FBKC)
                -5.0, // L07 total (must NOT match FBKC)
                110.0, // 230 F -> Warning
                65.0, // 149 F under load -> Warning
            )
        })
        assertTrue("L06/L07 must not be mistaken for FBKC", r.skipped.any { it.startsWith("Knock") })
        assertTrue("Expected fuel trims warning, got ${r.findings.map { it.title }}", r.findings.any { it.title.startsWith("Fuel trims off") })
        assertTrue("Expected ~17.0 psi peak boost (not kPa-scaled), summary=${r.summary}", r.summary.any { it.contains("17.0 psi") })
        assertTrue("Expected hot coolant warning from C", r.findings.any { it.title.startsWith("Coolant hot") })
        assertTrue("Expected hot IAT warning from °C", r.findings.any { it.title.startsWith("Intake air hot") })

        // 2. 2022+ VB WRX "Manifold Pressure (psia)" without baro column subtracts 14.696.
        val vbHeaders = "Time (ms),Engine Speed (rpm),Throttle Position (%),Manifold Pressure (psia)"
        val vb = check(log(vbHeaders) { _, rpm, pull ->
            listOf(rpm, if (pull) 100.0 else 15.0, if (pull) 32.696 else 6.0)
        })
        assertTrue("Expected ~18.0 psi peak boost for VB WRX, summary=${vb.summary}", vb.summary.any { it.contains("18.0 psi") })

        // 3. Idle/cruise log where Target Boost is always < 2.0 must NOT false-alarm boost overshoot.
        val idleHeaders = "Time (ms),Engine Speed (rpm),Throttle Position (%),Boost (psi),Target Boost (psi)"
        val idle = check(log(idleHeaders) { _, _, _ -> listOf(800.0, 2.0, -8.0, -14.0) })
        val boostFinding = idle.findings.first { it.title.startsWith("Boost") }
        assertEquals(Level.Ok, boostFinding.level)
        assertEquals("Boost follows target", boostFinding.title)

        // 4. Heavy knock at light load only must NOT claim "timing pulled under load".
        val lightKnock = check(log { t, rpm, pull ->
            normal(t, rpm, pull, knock = if (t in 1000..1100) -3.5 else 0.0)
        })
        val k = lightKnock.findings.first { it.title.startsWith("Knock") }
        assertEquals(Level.Danger, k.level)
        assertTrue("Message should not contradict light-load-only finding: ${k.detail}", !k.detail.contains("pulled under load"))
    }
}
