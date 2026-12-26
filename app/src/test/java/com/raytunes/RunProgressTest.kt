package com.raytunes

import com.raytunes.perf.DistanceSplit
import com.raytunes.perf.DistanceTarget
import com.raytunes.perf.RunProgress
import com.raytunes.perf.RunResult
import com.raytunes.perf.SavedRun
import com.raytunes.perf.SpeedSplit
import com.raytunes.perf.SpeedTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class RunProgressTest {
    private fun run(stamp: String, source: String, rollout: Boolean, zeroSixty: Double?, quarter: Double?) = SavedRun(
        File("run_$stamp.json"), stamp, source,
        RunResult(
            speedSplits = listOfNotNull(zeroSixty?.let { SpeedSplit(SpeedTarget("0-60 mph", 0.0, 60.0), it) }),
            distanceSplits = listOfNotNull(quarter?.let { DistanceSplit(DistanceTarget("1/4 mile", 1320.0, true), it, 100.0 + it) }),
            peakMph = 110.0, distanceFt = 1400.0, elapsedS = 14.0, avgIntervalMs = 100.0, maxGapMs = 100.0, rollout = rollout,
        ),
    )

    private val gps = "Phone GPS"
    // Newest first, like the saved-runs list.
    private val history = listOf(
        run("2026-11-20_10-00-00", gps, false, 5.6, 14.1),
        run("2026-11-18_10-00-00", "Car speed (OBD)", false, 5.0, 13.5), // not comparable with GPS
        run("2026-11-15_10-00-00", gps, true, 5.1, 13.9), // rollout on: not comparable either
        run("2026-11-14_10-00-00", gps, false, 5.4, null),
        run("2026-11-13_10-00-00", gps, false, 6.0, 14.6),
    )

    @Test
    fun comparesOnlyRunsTimedTheSameWay() {
        val p = RunProgress.of(history, "0-60 mph", gps, rollout = false)!!
        assertEquals(listOf(6.0, 5.4, 5.6), p.points.map { it.seconds }) // oldest first
        assertEquals(5.4, p.best.seconds, 0.0)
        assertEquals(0.6, p.gainedVsFirst, 1e-9)
        assertEquals(-0.2, p.lastChange!!, 1e-9) // the latest run was 0.2 s slower than the one before
    }

    @Test
    fun skipsRunsWithoutTheMetric() {
        val q = RunProgress.of(history, "1/4 mile", gps, rollout = false)!!
        assertEquals(listOf(14.6, 14.1), q.points.map { it.seconds })
        assertEquals(114.1, q.latest.trapMph!!, 1e-9)
        assertEquals(listOf("0-60 mph", "1/4 mile"), RunProgress.available(history, gps, false))
        assertNull(RunProgress.of(history, "1/2 mile", gps, false))
        assertNull(RunProgress.of(listOf(history[3]), "0-60 mph", gps, false)!!.lastChange)
    }
}
