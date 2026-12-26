package com.raytunes

import com.raytunes.logging.LogReader
import com.raytunes.logging.MafAssist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MafAssistTest {

    /** A MAF table shaped like the WRX one: flat at the bottom, then rising (64 points, 0-4.92 V). */
    private val table = DoubleArray(64) { i -> if (i < 8) 1.41 else 1.41 + (i - 7) * (i - 7) * 0.11 }
    private val volts = List(64) { String.format(java.util.Locale.US, "%.3f", it * 0.078125) }

    private class Row(val maf: Double, val stft: Double, val ltft: Double, val lambda: Double, val cmd: Double,
                      val throttle: Double, val rpm: Double = 2500.0, val coolant: Double = 195.0)

    private fun log(rows: List<Row>): File {
        val f = File.createTempFile("maf", ".csv")
        f.deleteOnExit()
        f.bufferedWriter().use { w ->
            w.write("Time (ms),Mass Airflow (g/s),Short Term Fuel Trim (%),Long Term Fuel Trim (%),Lambda (Wideband) (lambda)," +
                "Commanded Lambda (lambda),Throttle Position (%),Engine Speed (rpm),Coolant Temp (F)\n")
            rows.forEachIndexed { i, r ->
                w.write("${i * 50},${r.maf},${r.stft},${r.ltft},${r.lambda},${r.cmd},${r.throttle},${r.rpm},${r.coolant}\n")
            }
        }
        return f
    }

    /** Slow sweep of airflow from [from] to [to] g/s, fuel error [err](g/s) %. */
    private fun sweep(from: Double, to: Double, steps: Int, open: Boolean = false, err: (Double) -> Double): List<Row> =
        (0 until steps).map { i ->
            val g = from + (to - from) * i / (steps - 1)
            if (open) Row(g, 0.0, 0.0, 0.78 * (1 + err(g) / 100), 0.78, 100.0, 5000.0)
            else Row(g, err(g) - 2.0, 2.0, 1.0, 1.0, 20.0)
        }

    @Test
    fun cruiseTrimsLandOnTheRightPoints() {
        val rows = sweep(5.0, 60.0, 1500) { g -> if (g in 10.0..30.0) 8.0 else 0.0 }
        val r = MafAssist.analyze(listOf(LogReader.read(log(rows))), table, volts)
        val inside = r.points.filter { it.gps in 13.0..27.0 && it.errorPct != null }
        val outside = r.points.filter { it.gps in 36.0..55.0 && it.errorPct != null }
        assertTrue(inside.isNotEmpty() && outside.isNotEmpty())
        inside.forEach { assertEquals("${it.volts} V", 8.0, it.errorPct!!, 0.6) }
        outside.forEach { assertEquals("${it.volts} V", 0.0, it.errorPct!!, 0.6) }
        assertTrue(r.usedClosed > 1000)
        assertEquals(0, r.usedOpen)
    }

    @Test
    fun wotUsesWidebandAgainstCommanded() {
        // Measured 0.80 vs commanded 0.78 = 2.6 % leaner than expected.
        val rows = sweep(120.0, 200.0, 800, open = true) { 2.564 }
        val r = MafAssist.analyze(listOf(LogReader.read(log(rows))), table, volts)
        val pts = r.points.filter { it.errorPct != null }
        assertTrue(pts.isNotEmpty())
        pts.forEach { assertEquals(2.56, it.errorPct!!, 0.1) }
        assertTrue(r.usedOpen > 700)
    }

    @Test
    fun badSamplesAreLeftOut() {
        val cold = sweep(10.0, 30.0, 300) { 20.0 }.map { Row(it.maf, it.stft, it.ltft, 1.0, 1.0, 20.0, coolant = 120.0) }
        val decel = (0 until 100).map { Row(4.0, 0.0, 2.0, 2.0, 1.0, 0.0, rpm = 3000.0) }
        val r = MafAssist.analyze(listOf(LogReader.read(log(cold + decel))), table, volts)
        assertEquals(300, r.skipped["Engine not warm yet"])
        assertEquals(100, r.skipped["Decel fuel cut"])
        assertNull(r.averagePct)
    }

    @Test
    fun bigErrorsAreCappedPerRound() {
        val rows = sweep(10.0, 30.0, 800) { 18.0 }
        val r = MafAssist.analyze(listOf(LogReader.read(log(rows))), table, volts)
        val p = r.points.first { it.errorPct != null && it.gps in 15.0..25.0 }
        assertEquals(18.0, p.errorPct!!, 0.5)
        assertEquals(10.0, p.suggestedPct!!, 1e-9)
        assertEquals(p.gps * 1.10, p.suggestedGps!!, 1e-9)
    }

    @Test
    fun missingValuesAreReported() {
        val f = File.createTempFile("maf", ".csv").apply { deleteOnExit(); writeText("Time (ms),Engine Speed (rpm)\n0,2000\n50,2000\n") }
        val r = MafAssist.analyze(listOf(LogReader.read(f)), table, volts)
        assertTrue(r.missing.any { it.startsWith("Mass Airflow") })
    }

    @Test
    fun guardsZeroLambdaAgainstNaNAndSupportsSubudsAliasesAndCelsiusCoolant() {
        val f = File.createTempFile("maf_subuds", ".csv").apply { deleteOnExit() }
        f.bufferedWriter().use { w ->
            w.write(
                "Time (ms),Airflow (g/s),Fuel Correction (%),Long-Term Fuel Trim (Learned Cell) (%)," +
                    "A/F Sensor Lambda (lambda),Closed Loop Target (Lambda) (lambda),Throttle Position (%),Engine Speed (rpm),Coolant Temp (C)\n",
            )
            // First 10 rows: sensor glitch 0.0 / 0.0 lambda -> must be skipped, NOT poison sums with NaN.
            for (i in 0 until 10) {
                w.write("${i * 50},20.0,0.0,0.0,0.0,0.0,100.0,4000,90.0\n")
            }
            // Next 100 rows: warm engine in Celsius (90 C = 194 F >= 170 F), steady cruise with +6% total trim.
            for (i in 10 until 110) {
                w.write("${i * 50},20.0,4.0,2.0,1.0,1.0,20.0,2500,90.0\n")
            }
        }
        val r = MafAssist.analyze(listOf(LogReader.read(f)), table, volts)
        assertTrue("Expected finite average error ~6%, got ${r.averagePct}", r.averagePct != null && r.averagePct!!.isFinite())
        assertEquals(6.0, r.averagePct!!, 0.5)
        assertTrue("Expected zero-lambda glitch rows skipped", (r.skipped["Implausible correction (sensor fault?)"] ?: 0) >= 8)
        assertEquals(null, r.skipped["Engine not warm yet"])
    }
}
