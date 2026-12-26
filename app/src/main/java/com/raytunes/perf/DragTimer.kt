package com.raytunes.perf

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** One speed reading: [tMs] is a steady clock in milliseconds, [mps] the speed in metres per second. */
data class SpeedSample(val tMs: Double, val mps: Double)

/** A speed run like 0-60 mph or 60-130 mph. [fromMph] = 0 means from a standstill. */
data class SpeedTarget(val label: String, val fromMph: Double, val toMph: Double) {
    val fromMps get() = fromMph * MPH
    val toMps get() = toMph * MPH
}

/** A distance from a standstill, like the 1/4 mile. */
data class DistanceTarget(val label: String, val feet: Double, val showSpeed: Boolean) {
    val metres get() = feet * FT
}

data class SpeedSplit(val target: SpeedTarget, val seconds: Double)
data class DistanceSplit(val target: DistanceTarget, val seconds: Double, val mph: Double)

data class RunResult(
    val speedSplits: List<SpeedSplit>,
    val distanceSplits: List<DistanceSplit>,
    val peakMph: Double,
    val distanceFt: Double,
    val elapsedS: Double,
    /** Average time between speed readings, ms (GPS is usually 100-1000). */
    val avgIntervalMs: Double,
    /** Longest gap between readings, ms. Over ~1.5 s the times aren't trustworthy. */
    val maxGapMs: Double,
    val rollout: Boolean,
)

private const val MPH = 0.44704
private const val FT = 0.3048

/**
 * RayTuned's performance timer. Feed it speed readings; it waits for the car to stop, starts on
 * launch, and works out 0-60, 1/4 mile etc. from the speed trace.
 *
 *  - Launch time: extrapolated back to zero speed from the first two moving readings
 *    (constant acceleration), so a slow update rate doesn't add the time before the first reading.
 *  - Distance: speed integrated with straight lines between readings; crossing times are solved
 *    inside the reading interval, not rounded to a reading.
 *  - 1-ft rollout (drag strip style): every from-a-stop time starts when the car has moved 1 ft.
 */
class DragTimer(
    val rollout: Boolean = false,
    val speedTargets: List<SpeedTarget> = DEFAULT_SPEEDS,
    val distanceTargets: List<DistanceTarget> = DEFAULT_DISTANCES,
) {
    enum class Phase { WaitingForStop, Ready, Running, Done }

    var phase = Phase.WaitingForStop
        private set

    /** Readings of the current run, starting with the last stopped reading. */
    private val run = ArrayList<SpeedSample>()
    /** Readings between "stopped" and "launched" (rolling under 2 mph). */
    private val creep = ArrayList<SpeedSample>()
    private var lastStopped: SpeedSample? = null
    private var lastMs: Double? = null

    var result: RunResult? = null
        private set

    /** Adds a reading. Returns true when the result changed. */
    fun add(s: SpeedSample): Boolean {
        if (!s.tMs.isFinite() || !s.mps.isFinite() || s.mps < 0.0) return false
        if (lastMs != null && s.tMs <= lastMs!!) return false // out of order / duplicate
        lastMs = s.tMs
        when (phase) {
            Phase.WaitingForStop, Phase.Ready -> {
                if (s.mps <= STOP_MPS) {
                    lastStopped = s
                    creep.clear()
                    phase = Phase.Ready
                } else if (phase == Phase.Ready && s.mps >= START_MPS) {
                    run.clear()
                    run += lastStopped!!
                    run += creep
                    run += s
                    creep.clear()
                    phase = Phase.Running
                    result = compute()
                    return true
                } else if (phase == Phase.Ready) {
                    // Rolling slowly: keep the readings in case this is the launch, but a long
                    // crawl isn't a standing start.
                    creep += s
                    if (s.tMs - lastStopped!!.tMs > MAX_CREEP_MS) {
                        creep.clear()
                        phase = Phase.WaitingForStop
                    }
                }
                return false
            }
            Phase.Running -> {
                if (s.tMs - run.last().tMs > MAX_GAP_MS) {
                    phase = Phase.Done
                    if (s.mps <= STOP_MPS) lastStopped = s
                    return true
                }
                run += s
                val peak = run.maxOf { it.mps }
                val stopped = s.mps <= STOP_MPS || (s.mps <= END_MPS && peak >= 2 * END_MPS)
                result = compute()
                if (stopped || run.size > MAX_SAMPLES) {
                    phase = Phase.Done
                    if (stopped) lastStopped = s
                }
                return true
            }
            Phase.Done -> {
                // The finished result stays until the next launch; stopping again re-arms.
                if (s.mps <= STOP_MPS) {
                    lastStopped = s
                    creep.clear()
                    phase = Phase.Ready
                }
                return false
            }
        }
    }

    /** Ready for another run (the car still has to be stopped first). */
    fun reset() {
        run.clear()
        creep.clear()
        result = null
        lastStopped = null
        lastMs = null
        phase = Phase.WaitingForStop
    }

    /** The current run's readings, for saving (time from launch in ms, speed in mph). */
    fun trace(): List<Pair<Double, Double>> {
        val t0 = launchMs() ?: return emptyList()
        return run.drop(1).map { (it.tMs - t0) to it.mps / MPH }
    }

    private fun launchMs(): Double? {
        if (run.size < 2) return null
        val stop = run[0]
        val a1 = run[1]
        // Acceleration from the first two moving readings; if they aren't climbing, assume it built
        // up evenly since the car was last seen stopped.
        val acc = if (run.size >= 3 && run[2].mps > a1.mps) (run[2].mps - a1.mps) / (run[2].tMs - a1.tMs)
        else (a1.mps - stop.mps) / (a1.tMs - stop.tMs)
        if (acc <= 0) return stop.tMs
        // The "stopped" reading may show a crawl (under 0.5 mph), so launch can be just before it.
        return (a1.tMs - a1.mps / acc).coerceIn(stop.tMs - stop.mps / acc, a1.tMs)
    }

    private fun compute(): RunResult {
        val t0 = launchMs()!!
        // Speed trace from launch: (time ms, speed m/s), straight lines between points.
        val pts = ArrayList<SpeedSample>(run.size)
        pts += SpeedSample(t0, 0.0)
        for (i in 1 until run.size) pts += run[i]

        // Time when the distance first reaches [m] metres, or null.
        val distAt = DoubleArray(pts.size)
        for (i in 1 until pts.size) {
            val dt = (pts[i].tMs - pts[i - 1].tMs) / 1000.0
            distAt[i] = distAt[i - 1] + (pts[i].mps + pts[i - 1].mps) / 2 * dt
        }
        fun timeAtDistance(m: Double): Pair<Double, Double>? {
            for (i in 1 until pts.size) {
                if (distAt[i] < m) continue
                val p = pts[i - 1]; val q = pts[i]
                val dt = (q.tMs - p.tMs) / 1000.0
                val a = (q.mps - p.mps) / dt
                val need = m - distAt[i - 1]
                // need = v*t + a/2*t^2
                val tau = if (kotlin.math.abs(a) < 1e-9) need / max(p.mps, 1e-9)
                else (-p.mps + sqrt(max(0.0, p.mps * p.mps + 2 * a * need))) / a
                val t = min(max(tau, 0.0), dt)
                return (p.tMs + t * 1000) to (p.mps + a * t)
            }
            return null
        }
        fun timeAtSpeed(v: Double, fromIndex: Int = 1): Double? {
            for (i in fromIndex until pts.size) {
                val p = pts[i - 1]; val q = pts[i]
                if (p.mps < v && q.mps >= v) return p.tMs + (v - p.mps) / (q.mps - p.mps) * (q.tMs - p.tMs)
            }
            return null
        }

        val start = if (rollout) timeAtDistance(FT)?.first else t0
        val speeds = speedTargets.mapNotNull { tg ->
            val end = timeAtSpeed(tg.toMps) ?: return@mapNotNull null
            val begin = if (tg.fromMph <= 0.0) start ?: return@mapNotNull null else timeAtSpeed(tg.fromMps) ?: return@mapNotNull null
            if (end <= begin) null else SpeedSplit(tg, (end - begin) / 1000.0)
        }
        val dists = distanceTargets.mapNotNull { tg ->
            val s = start ?: return@mapNotNull null
            val (t, v) = timeAtDistance(tg.metres + if (rollout) FT else 0.0) ?: return@mapNotNull null
            DistanceSplit(tg, (t - s) / 1000.0, v / MPH)
        }
        val gaps = (1 until run.size).map { run[it].tMs - run[it - 1].tMs }
        val moving = gaps.drop(1) // the first gap is from the stopped reading
        return RunResult(
            speedSplits = speeds,
            distanceSplits = dists,
            peakMph = pts.maxOf { it.mps } / MPH,
            distanceFt = distAt.last() / FT,
            elapsedS = (pts.last().tMs - t0) / 1000.0,
            avgIntervalMs = if (moving.isEmpty()) 0.0 else moving.average(),
            maxGapMs = moving.maxOrNull() ?: 0.0,
            rollout = rollout,
        )
    }

    companion object {
        /** Counts as stopped below 0.5 mph (GPS jitters a little at a standstill). */
        const val STOP_MPS = 0.5 * MPH
        /** A run starts once moving faster than 2 mph. */
        const val START_MPS = 2.0 * MPH
        /** A run ends when the car is back under 3 mph. */
        const val END_MPS = 3.0 * MPH
        /** Readings more than 3 s apart end the run (signal lost). */
        const val MAX_GAP_MS = 3000.0
        const val MAX_SAMPLES = 20_000
        /** Rolling under 2 mph for longer than this isn't a standing start. */
        const val MAX_CREEP_MS = 5000.0

        val DEFAULT_SPEEDS = listOf(
            SpeedTarget("0-30 mph", 0.0, 30.0),
            SpeedTarget("0-60 mph", 0.0, 60.0),
            SpeedTarget("0-100 km/h", 0.0, 100.0 / 1.609344),
            SpeedTarget("0-100 mph", 0.0, 100.0),
            SpeedTarget("40-70 mph", 40.0, 70.0),
            SpeedTarget("60-130 mph", 60.0, 130.0),
        )
        val DEFAULT_DISTANCES = listOf(
            DistanceTarget("60 ft", 60.0, false),
            DistanceTarget("330 ft", 330.0, false),
            DistanceTarget("1/8 mile", 660.0, true),
            DistanceTarget("1000 ft", 1000.0, true),
            DistanceTarget("1/4 mile", 1320.0, true),
            DistanceTarget("1/2 mile", 2640.0, true),
        )
    }
}
