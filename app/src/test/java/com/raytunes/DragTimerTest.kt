package com.raytunes

import com.raytunes.perf.DragTimer
import com.raytunes.perf.RunResult
import com.raytunes.perf.SpeedSample
import com.raytunes.sim.SimulatedEcu
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp
import kotlin.math.sqrt

class DragTimerTest {
    private val mph = 0.44704
    private val ft = 0.3048

    /** Feeds [speed] (m/s at seconds after launch) to a timer: 3 s stopped, then the run, then stopped. */
    private fun run(timer: DragTimer, hz: Double, offsetS: Double, lengthS: Double, speed: (Double) -> Double): RunResult {
        val dt = 1.0 / hz
        var t = -3.0 + offsetS
        val launchAt = 100_000.0
        while (t < lengthS) {
            timer.add(SpeedSample(launchAt + t * 1000, if (t <= 0) 0.0 else speed(t)))
            t += dt
        }
        // Brake to a stop.
        timer.add(SpeedSample(launchAt + t * 1000, 0.5))
        return timer.result!!
    }

    private fun split(r: RunResult, label: String) =
        r.speedSplits.firstOrNull { it.target.label == label }?.seconds ?: r.distanceSplits.first { it.target.label == label }.seconds

    @Test
    fun simulatorGivesARunEveryLoop() {
        // The simulator stops, launches and stops again every 20 s, so the Timer tab saves a run with it.
        var now = 0L
        val ecu = SimulatedEcu(clock = { now })
        val timer = DragTimer()
        var finished: RunResult? = null
        while (now <= 45_000L && finished == null) {
            val before = timer.phase
            timer.add(SpeedSample(now.toDouble(), ecu.snapshot().speedKmh / 3.6))
            if (before == DragTimer.Phase.Running && timer.phase == DragTimer.Phase.Done) finished = timer.result
            now += 66 // about 15 readings a second, like logging over the cable
        }
        assertNotNull("the simulator should produce a finished run", finished)
        val r = finished!!
        assertTrue("peak ${r.peakMph}", r.peakMph in 100.0..110.0)
        assertNotNull("0-60 time", r.speedSplits.firstOrNull { it.target.label == "0-60 mph" })
        assertTrue("worth saving (30 mph or 60 ft)", r.peakMph >= 30 || r.distanceFt >= 60)
    }

    @Test
    fun constantAccelerationIsExactEvenAtOneReadingPerSecond() {
        val a = 4.0 // m/s^2
        for (offset in listOf(0.0, 0.37, 0.81)) {
            val r = run(DragTimer(), hz = 1.0, offsetS = offset, lengthS = 20.0) { it * a }
            assertEquals("0-60 offset $offset", 60 * mph / a, split(r, "0-60 mph"), 1e-6)
            assertEquals("1/4 offset $offset", sqrt(2 * 1320 * ft / a), split(r, "1/4 mile"), 1e-6)
            assertEquals("60-130", 70 * mph / a, split(r, "60-130 mph"), 1e-6)
            val trap = r.distanceSplits.first { it.target.label == "1/4 mile" }.mph
            assertEquals(sqrt(2 * a * 1320 * ft) / mph, trap, 1e-6)
        }
    }

    @Test
    fun rolloutStartsTheClockAfterOneFoot() {
        val a = 4.0
        val r = run(DragTimer(rollout = true), hz = 10.0, offsetS = 0.03, lengthS = 20.0) { it * a }
        val rolloutS = sqrt(2 * ft / a)
        assertEquals(60 * mph / a - rolloutS, split(r, "0-60 mph"), 1e-6)
        // The 1/4 mile is measured from the 1 ft point, like a drag strip.
        assertEquals(sqrt(2 * (1320 + 1) * ft / a) - rolloutS, split(r, "1/4 mile"), 1e-6)
    }

    @Test
    fun realisticPullIsCloseAtGpsRates() {
        // Speed rises quickly then tapers (v = V(1 - e^(-t/T))), like a real car.
        val v = 75.0; val tau = 12.0
        fun speed(t: Double) = v * (1 - exp(-t / tau))
        fun dist(t: Double) = v * (t - tau * (1 - exp(-t / tau)))
        val exact060 = -tau * kotlin.math.ln(1 - 60 * mph / v)
        // 1/4 mile by bisection on the exact distance.
        var lo = 0.0; var hi = 60.0
        repeat(100) { val m = (lo + hi) / 2; if (dist(m) < 1320 * ft) lo = m else hi = m }
        val exactQuarter = lo
        for ((hz, tol) in listOf(10.0 to 0.02, 1.0 to 0.15)) {
            val r = run(DragTimer(), hz = hz, offsetS = 0.45, lengthS = 40.0, speed = ::speed)
            assertEquals("0-60 at $hz Hz", exact060, split(r, "0-60 mph"), tol)
            assertEquals("1/4 at $hz Hz", exactQuarter, split(r, "1/4 mile"), tol)
            assertTrue(r.maxGapMs <= 1000.0 / hz + 1)
        }
    }

    @Test
    fun waitsForAStopBeforeTiming() {
        val t = DragTimer()
        // Already moving when the timer starts: no run until the car stops.
        t.add(SpeedSample(0.0, 20.0)); t.add(SpeedSample(100.0, 21.0))
        assertEquals(DragTimer.Phase.WaitingForStop, t.phase)
        assertNull(t.result)
        t.add(SpeedSample(200.0, 0.0))
        assertEquals(DragTimer.Phase.Ready, t.phase)
        t.add(SpeedSample(300.0, 2.0)); t.add(SpeedSample(400.0, 3.0))
        assertEquals(DragTimer.Phase.Running, t.phase)
        t.add(SpeedSample(500.0, 0.2))
        assertEquals(DragTimer.Phase.Done, t.phase)
        assertNotNull(t.result)
        // Stopping again re-arms for the next run; the last result stays until then.
        t.add(SpeedSample(600.0, 0.0))
        assertEquals(DragTimer.Phase.Ready, t.phase)
        assertNotNull(t.result)
    }

    @Test
    fun lostSignalEndsTheRun() {
        val t = DragTimer()
        t.add(SpeedSample(0.0, 0.0)); t.add(SpeedSample(1000.0, 5.0)); t.add(SpeedSample(2000.0, 10.0))
        t.add(SpeedSample(9000.0, 30.0)) // 7 s gap
        assertEquals(DragTimer.Phase.Done, t.phase)
        // The post-gap 30 m/s reading must NOT have been appended or used to corrupt peakMph.
        assertEquals(10.0 / mph, t.result!!.peakMph, 1e-6)
    }

    @Test
    fun resetClearsLastMsAndCreepAndInvalidSamplesAreRejected() {
        val t = DragTimer()
        // Non-finite and negative speeds are ignored and do not advance lastMs.
        assertEquals(false, t.add(SpeedSample(1000.0, Double.NaN)))
        assertEquals(false, t.add(SpeedSample(1000.0, -5.0)))
        assertEquals(false, t.add(SpeedSample(Double.POSITIVE_INFINITY, 0.0)))
        t.add(SpeedSample(500.0, 0.0))
        assertEquals(DragTimer.Phase.Ready, t.phase)
        // Creep sample followed by reset().
        t.add(SpeedSample(600.0, 0.5))
        t.reset()
        assertEquals(DragTimer.Phase.WaitingForStop, t.phase)
        // After reset, timestamps starting back at 0.0 must be accepted cleanly.
        t.add(SpeedSample(0.0, 0.0))
        assertEquals(DragTimer.Phase.Ready, t.phase)
        t.add(SpeedSample(100.0, 5.0))
        assertEquals(DragTimer.Phase.Running, t.phase)
        assertEquals(1, t.trace().size) // no stale creep samples leaked from before reset
    }
}
