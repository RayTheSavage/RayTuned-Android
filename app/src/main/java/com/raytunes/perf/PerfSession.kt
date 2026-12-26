package com.raytunes.perf

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class PerfSource(val label: String) {
    Gps("Phone GPS"),
    Car("Car speed (OBD)"),
}

/** A finished run, as saved in the history. */
data class SavedRun(
    val file: File,
    val whenText: String,
    val source: String,
    val result: RunResult,
)

data class PerfState(
    val active: Boolean = false,
    val source: PerfSource = PerfSource.Gps,
    val rollout: Boolean = false,
    val phase: DragTimer.Phase = DragTimer.Phase.WaitingForStop,
    val speedMph: Double? = null,
    /** Readings per second from the speed source. */
    val rateHz: Double = 0.0,
    val gpsSpeedAccuracyMph: Double? = null,
    val satellites: Int? = null,
    val current: RunResult? = null,
    val history: List<SavedRun> = emptyList(),
    val message: String? = null,
)

/**
 * The Timer tab: runs a [DragTimer] on speed readings from the phone's GPS or the car, and keeps
 * a history of finished runs (files in app storage: one JSON summary and one CSV speed trace each).
 */
class PerfSession(private val context: Context) {
    private val _state = MutableStateFlow(PerfState())
    val state: StateFlow<PerfState> = _state.asStateFlow()

    private val gps = GpsSpeedSource(context)
    private var timer = DragTimer()
    private val dir = File(context.filesDir, "runs")
    private val rateTimes = ArrayDeque<Double>()

    init {
        _state.update { it.copy(history = loadHistory()) }
    }

    /** Starts listening to the chosen source. GPS needs the location permission first. */
    @Synchronized
    fun start() {
        val s = _state.value
        timer = DragTimer(rollout = s.rollout)
        rateTimes.clear()
        if (s.source == PerfSource.Gps) {
            if (!gps.isGpsOn()) {
                _state.update { it.copy(message = "Location is turned off on the phone. Turn it on to time runs with GPS.") }
                return
            }
            val started = gps.start { r -> onReading(r.sample, r.speedAccuracyMps?.let { it / 0.44704 }, r.satellites) }
            if (!started) {
                _state.update {
                    it.copy(
                        active = false,
                        message = "Location permission or GPS is unavailable. Check location permission and try again.",
                    )
                }
                return
            }
        }
        _state.update {
            it.copy(
                active = true, phase = timer.phase, current = null, speedMph = null, rateHz = 0.0,
                message = if (s.source == PerfSource.Car) "Connect to the car on the Connect tab; car speed is read while connected." else null,
            )
        }
    }

    @Synchronized
    fun stop() {
        gps.stop()
        _state.update { it.copy(active = false, speedMph = null, rateHz = 0.0, message = null) }
    }

    /** Stops the session and releases GPS resources (call from ViewModel.onCleared). */
    @Synchronized
    fun close() {
        stop()
        gps.close()
    }

    fun setSource(source: PerfSource) {
        val wasActive = _state.value.active
        if (wasActive) stop()
        _state.update { it.copy(source = source) }
        if (wasActive) start()
    }

    fun setRollout(on: Boolean) {
        _state.update { it.copy(rollout = on) }
        if (_state.value.active) start() // a new timer with the new setting
    }

    /** Car speed from the poll loop (only used while the source is the car). */
    fun onCarSpeed(tMs: Double, mph: Double) {
        val s = _state.value
        if (s.active && s.source == PerfSource.Car) onReading(SpeedSample(tMs, mph * 0.44704), null, null)
    }

    val wantsCarSpeed: Boolean get() = _state.value.active && _state.value.source == PerfSource.Car

    fun deleteRun(run: SavedRun) {
        run.file.delete()
        File(run.file.parentFile, run.file.nameWithoutExtension + ".csv").delete()
        _state.update { it.copy(history = loadHistory()) }
    }

    fun messageShown() = _state.update { it.copy(message = null) }

    @Synchronized
    private fun onReading(sample: SpeedSample, accMph: Double?, sats: Int?) {
        if (!_state.value.active) return
        if (!sample.tMs.isFinite() || !sample.mps.isFinite() || sample.mps < 0.0) return
        rateTimes.addLast(sample.tMs)
        while (rateTimes.size > 2 && sample.tMs - rateTimes.first() > 3000) rateTimes.removeFirst()
        val span = if (rateTimes.size >= 2) rateTimes.last() - rateTimes.first() else 0.0
        val rate = if (span > 0.0) (rateTimes.size - 1) * 1000.0 / span else 0.0
        val before = timer.phase
        timer.add(sample)
        val finished = before == DragTimer.Phase.Running && timer.phase == DragTimer.Phase.Done
        var history = _state.value.history
        if (finished) timer.result?.let { r -> if (worthSaving(r)) { save(r, timer.trace()); history = loadHistory() } }
        _state.update {
            it.copy(
                phase = timer.phase, speedMph = sample.mps / 0.44704, rateHz = rate,
                gpsSpeedAccuracyMph = accMph, satellites = sats, current = timer.result, history = history,
            )
        }
    }

    /** Skips parking-lot shuffles: keep runs that reached 30 mph or 60 ft. */
    private fun worthSaving(r: RunResult) = r.peakMph >= 30 || r.distanceFt >= 60

    private fun save(r: RunResult, trace: List<Pair<Double, Double>>) {
        dir.mkdirs()
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
        val json = JSONObject()
            .put("format", "raytuned-run").put("version", 1)
            .put("when", LocalDateTime.now().toString())
            .put("source", _state.value.source.label)
            .put("rollout", r.rollout)
            .put("peakMph", r.peakMph).put("distanceFt", r.distanceFt).put("elapsedS", r.elapsedS)
            .put("avgIntervalMs", r.avgIntervalMs).put("maxGapMs", r.maxGapMs)
            .put("speedSplits", JSONArray(r.speedSplits.map {
                JSONObject().put("label", it.target.label).put("from", it.target.fromMph).put("to", it.target.toMph).put("s", it.seconds)
            }))
            .put("distanceSplits", JSONArray(r.distanceSplits.map {
                JSONObject().put("label", it.target.label).put("ft", it.target.feet).put("trap", it.target.showSpeed)
                    .put("s", it.seconds).put("mph", it.mph)
            }))
        File(dir, "run_$stamp.json").writeText(json.toString(2))
        File(dir, "run_$stamp.csv").writeText(
            "Time (msec),Vehicle Speed (mph)\n" +
                trace.joinToString("\n") { (t, v) -> String.format(Locale.US, "%.0f,%.2f", t, v) } + "\n",
        )
    }

    private fun loadHistory(): List<SavedRun> =
        (dir.listFiles { f -> f.extension == "json" } ?: emptyArray()).sortedByDescending { it.name }.mapNotNull { f ->
            runCatching {
                val j = JSONObject(f.readText())
                val speeds = j.getJSONArray("speedSplits").let { a ->
                    (0 until a.length()).map { i ->
                        val o = a.getJSONObject(i)
                        SpeedSplit(SpeedTarget(o.getString("label"), o.getDouble("from"), o.getDouble("to")), o.getDouble("s"))
                    }
                }
                val dists = j.getJSONArray("distanceSplits").let { a ->
                    (0 until a.length()).map { i ->
                        val o = a.getJSONObject(i)
                        DistanceSplit(DistanceTarget(o.getString("label"), o.getDouble("ft"), o.getBoolean("trap")), o.getDouble("s"), o.getDouble("mph"))
                    }
                }
                val r = RunResult(
                    speeds, dists, j.getDouble("peakMph"), j.getDouble("distanceFt"), j.getDouble("elapsedS"),
                    j.getDouble("avgIntervalMs"), j.getDouble("maxGapMs"), j.getBoolean("rollout"),
                )
                val whenText = j.getString("when").take(16).replace('T', ' ')
                SavedRun(f, whenText, j.getString("source"), r)
            }.getOrNull()
        }
}
