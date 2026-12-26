package com.raytunes.perf

import android.content.Context
import com.raytunes.vehicle.Platform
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

/** A completed virtual dyno pull persisted in app storage. */
data class SavedDynoPull(
    val file: File,
    val whenText: String,
    val label: String,
    val source: String,
    val result: DynoResult,
)

data class DynoState(
    val config: DynoConfig = DynoConfig(),
    val armed: Boolean = false,
    val phase: LivePullDetector.Phase = LivePullDetector.Phase.Idle,
    val liveRpm: Double? = null,
    val liveThrottlePct: Double? = null,
    val liveBoostPsi: Double? = null,
    val rateHz: Double = 0.0,
    val current: DynoResult? = null,
    val currentLabel: String? = null,
    val compareId: String? = null,
    val history: List<SavedDynoPull> = emptyList(),
    val message: String? = null,
) {
    /** Convenience lookup for the currently overlaid comparison pull, if any. */
    val comparePull: SavedDynoPull?
        get() = compareId?.let { id -> history.firstOrNull { it.file.name == id } }
}

/**
 * Manages Virtual Dyno configuration, live WOT pull arming/capture, CSV log import,
 * and saved-pull JSON history in app storage (`filesDir/dyno_pulls`).
 */
class DynoSession(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "dyno_pulls")
    private val detector = LivePullDetector()
    private val rateTimes = ArrayDeque<Double>()

    private val _state = MutableStateFlow(DynoState(config = loadConfig()))
    val state: StateFlow<DynoState> = _state.asStateFlow()

    /** True while armed and waiting for or recording a live pull from the ECU poll loop. */
    val wantsLiveSamples: Boolean get() = _state.value.armed

    init {
        _state.update { it.copy(history = loadHistory()) }
    }

    /** Arms live pull detection; samples arriving via [onSample] will auto-trigger on WOT. */
    @Synchronized
    fun arm() {
        detector.arm()
        rateTimes.clear()
        _state.update {
            it.copy(
                armed = true,
                phase = detector.phase,
                liveRpm = null,
                liveThrottlePct = null,
                liveBoostPsi = null,
                rateHz = 0.0,
                message = null,
            )
        }
    }

    /** Cancels live pull arming / capture. */
    @Synchronized
    fun disarm() {
        detector.disarm()
        rateTimes.clear()
        _state.update {
            it.copy(
                armed = false,
                phase = detector.phase,
                liveRpm = null,
                liveThrottlePct = null,
                liveBoostPsi = null,
                rateHz = 0.0,
            )
        }
    }

    /** Feeds one live telemetry sample from the ECU poll loop while armed. */
    @Synchronized
    fun onSample(sample: DynoSample) {
        val currentState = _state.value
        if (!currentState.armed) return

        rateTimes.addLast(sample.tMs)
        while (rateTimes.size > 2 && sample.tMs - rateTimes.first() > 3000.0) {
            rateTimes.removeFirst()
        }
        val rate = if (rateTimes.size >= 2) {
            (rateTimes.size - 1) * 1000.0 / (rateTimes.last() - rateTimes.first())
        } else {
            0.0
        }

        val before = detector.phase
        val after = detector.add(sample)
        val finished = before == LivePullDetector.Phase.Pulling && after == LivePullDetector.Phase.Done

        if (finished) {
            val captured = detector.pullSamples
            val detectedGear = VirtualDyno.detectGear(captured, currentState.config.preset)
            val effectiveConfig = if (detectedGear != null) currentState.config.copy(gear = detectedGear) else currentState.config
            val result = VirtualDyno.compute(captured, effectiveConfig)
            if (result != null) {
                val gearTag = if (detectedGear != null) "Gear ${result.gear} (auto)" else "Gear ${result.gear}"
                val label = "Live Pull · $gearTag"
                val saved = savePull(result = result, label = label, source = "Live Pull")
                val history = loadHistory()
                _state.update {
                    it.copy(
                        armed = false,
                        phase = LivePullDetector.Phase.Done,
                        liveRpm = sample.rpm,
                        liveThrottlePct = sample.throttlePct,
                        liveBoostPsi = sample.boostPsi,
                        rateHz = rate,
                        current = result,
                        currentLabel = saved.label,
                        history = history,
                        message = String.format(
                            Locale.US,
                            "Pull complete: %.0f whp / %.0f wtq (%s)",
                            result.peakWhp,
                            result.peakWtq,
                            gearTag,
                        ),
                    )
                }
            } else {
                // Short throttle blip or noisy trace: re-arm automatically so the driver is ready.
                detector.arm()
                _state.update {
                    it.copy(
                        armed = true,
                        phase = detector.phase,
                        liveRpm = sample.rpm,
                        liveThrottlePct = sample.throttlePct,
                        liveBoostPsi = sample.boostPsi,
                        rateHz = rate,
                        message = "Pull was too short (need ≥ 1.5 s and ≥ 1200 RPM span). Still armed.",
                    )
                }
            }
            return
        }

        _state.update {
            it.copy(
                phase = after,
                liveRpm = sample.rpm,
                liveThrottlePct = sample.throttlePct,
                liveBoostPsi = sample.boostPsi,
                rateHz = rate,
            )
        }
    }

    /**
     * Extracts the best WOT pull from a saved RayTuned / RomRaider CSV log file,
     * computes the virtual dyno curve using the current [DynoConfig], and saves it to history.
     */
    fun importFromCsvFile(file: File): Boolean {
        return try {
            val samples = file.bufferedReader().use { VirtualDyno.extractPullFromCsv(it) }
            if (samples.isEmpty()) {
                val detail = runCatching { file.bufferedReader().use { VirtualDyno.diagnoseCsv(it) } }
                    .getOrElse { "could not inspect file" }
                _state.update {
                    it.copy(
                        message = "No valid pull found in ${file.name}: $detail",
                    )
                }
                return false
            }
            val baseConfig = _state.value.config
            val detectedGear = VirtualDyno.detectGear(samples, baseConfig.preset)
            val effectiveConfig = if (detectedGear != null) baseConfig.copy(gear = detectedGear) else baseConfig
            val result = VirtualDyno.compute(samples, effectiveConfig)
            if (result == null) {
                val detail = runCatching { file.bufferedReader().use { VirtualDyno.diagnoseCsv(it) } }
                    .getOrElse { "pull too short" }
                _state.update {
                    it.copy(
                        message = "Pull in ${file.name} couldn't be computed: $detail",
                    )
                }
                return false
            }
            val label = file.nameWithoutExtension.ifBlank { "CSV Pull" }
            val saved = savePull(result = result, label = label, source = "CSV: ${file.name}")
            val history = loadHistory()
            val rpmPerSec = if (result.durationS > 0.0) (result.maxRpm - result.minRpm) / result.durationS else 0.0
            val gearHint = when {
                detectedGear == 1 -> " · 1st gear detected — 3rd gear is recommended for accurate numbers."
                detectedGear == null && effectiveConfig.gear >= 3 && rpmPerSec > 1050.0 ->
                    " · Fast climb (%.0f RPM/s) — log Vehicle Speed or switch Gear to 2nd in Setup.".format(Locale.US, rpmPerSec)
                else -> ""
            }
            val gearTag = if (detectedGear != null) "${effectiveConfig.gear} gear (auto)" else "${effectiveConfig.gear} gear"
            _state.update {
                it.copy(
                    current = result,
                    currentLabel = saved.label,
                    history = history,
                    message = String.format(
                        Locale.US,
                        "Imported %s: %.0f whp / %.0f wtq (%s, %.1fs)%s",
                        file.name,
                        result.peakWhp,
                        result.peakWtq,
                        gearTag,
                        result.durationS,
                        gearHint,
                    ),
                )
            }
            true
        } catch (t: Throwable) {
            _state.update {
                it.copy(message = "Couldn't load ${file.name}: ${t.message ?: t.javaClass.simpleName}")
            }
            false
        }
    }

    /** Updates and persists [DynoConfig]. Marks preset as customized if the user changes [DynoConfig.presetId]. */
    fun updateConfig(transform: (DynoConfig) -> DynoConfig) {
        val old = _state.value.config
        val raw = transform(old)
        val preset = DynoPresets.byId(raw.presetId)
        val gear = if (raw.gear in preset.gearRatios) raw.gear else preset.defaultGear
        val next = raw.copy(
            presetId = preset.id,
            gear = gear,
            driverWeightLbs = raw.driverWeightLbs.coerceIn(0.0, 1500.0),
            ambientTempF = raw.ambientTempF.coerceIn(-40.0, 150.0),
            baroInHg = raw.baroInHg.coerceIn(18.0, 32.0),
            smoothing = raw.smoothing.coerceIn(1, 5),
        )
        val presetChanged = next.presetId != old.presetId
        saveConfig(next, markCustomized = presetChanged)
        _state.update { it.copy(config = next) }
    }

    /**
     * Auto-selects the matching vehicle preset for a detected [Platform], unless the user has
     * already manually picked a preset.
     */
    fun applyVehiclePlatform(platform: Platform) {
        if (prefs.getBoolean(KEY_PRESET_CUSTOMIZED, false)) return
        val preset = DynoPresets.forPlatform(platform)
        val old = _state.value.config
        if (old.presetId == preset.id) return
        val next = old.copy(
            presetId = preset.id,
            gear = if (old.gear in preset.gearRatios) old.gear else preset.defaultGear,
        )
        saveConfig(next, markCustomized = false)
        _state.update { it.copy(config = next) }
    }

    fun selectPull(pull: SavedDynoPull) {
        _state.update { it.copy(current = pull.result, currentLabel = pull.label) }
    }

    fun toggleCompare(pull: SavedDynoPull) {
        val id = pull.file.name
        _state.update { s ->
            s.copy(compareId = if (s.compareId == id) null else id)
        }
    }

    fun renamePull(pull: SavedDynoPull, newLabel: String) {
        val trimmed = newLabel.trim()
        if (trimmed.isEmpty()) return
        runCatching {
            val json = JSONObject(pull.file.readText())
            json.put("label", trimmed)
            pull.file.writeText(json.toString(2))
        }
        val history = loadHistory()
        _state.update { s ->
            val updateCurrentLabel = s.current == pull.result && s.currentLabel == pull.label
            s.copy(
                history = history,
                currentLabel = if (updateCurrentLabel) trimmed else s.currentLabel,
            )
        }
    }

    fun deletePull(pull: SavedDynoPull) {
        pull.file.delete()
        val deletedId = pull.file.name
        val history = loadHistory()
        _state.update { s ->
            val clearCurrent = s.current == pull.result && s.currentLabel == pull.label
            s.copy(
                history = history,
                compareId = if (s.compareId == deletedId) null else s.compareId,
                current = if (clearCurrent) null else s.current,
                currentLabel = if (clearCurrent) null else s.currentLabel,
            )
        }
    }

    fun clearMessage() {
        _state.update { it.copy(message = null) }
    }

    private fun loadConfig(): DynoConfig {
        val presetId = prefs.getString(KEY_PRESET_ID, "wrx_va") ?: "wrx_va"
        val preset = DynoPresets.byId(presetId)
        val gear = prefs.getInt(KEY_GEAR, preset.defaultGear)
        val driverWeight = prefs.getFloat(KEY_DRIVER_WEIGHT, 180.0f).toDouble()
        val sae = prefs.getBoolean(KEY_SAE_CORRECTION, true)
        val tempF = prefs.getFloat(KEY_AMBIENT_TEMP_F, 77.0f).toDouble()
        val baro = prefs.getFloat(KEY_BARO_INHG, 29.23f).toDouble()
        val smoothing = prefs.getInt(KEY_SMOOTHING, 3).coerceIn(1, 5)
        return DynoConfig(
            presetId = preset.id,
            gear = if (gear in preset.gearRatios) gear else preset.defaultGear,
            driverWeightLbs = driverWeight,
            saeCorrection = sae,
            ambientTempF = tempF,
            baroInHg = baro,
            smoothing = smoothing,
        )
    }

    private fun saveConfig(config: DynoConfig, markCustomized: Boolean) {
        prefs.edit().apply {
            putString(KEY_PRESET_ID, config.presetId)
            putInt(KEY_GEAR, config.gear)
            putFloat(KEY_DRIVER_WEIGHT, config.driverWeightLbs.toFloat())
            putBoolean(KEY_SAE_CORRECTION, config.saeCorrection)
            putFloat(KEY_AMBIENT_TEMP_F, config.ambientTempF.toFloat())
            putFloat(KEY_BARO_INHG, config.baroInHg.toFloat())
            putInt(KEY_SMOOTHING, config.smoothing)
            if (markCustomized) putBoolean(KEY_PRESET_CUSTOMIZED, true)
            apply()
        }
    }

    private fun savePull(result: DynoResult, label: String, source: String): SavedDynoPull {
        dir.mkdirs()
        val now = LocalDateTime.now()
        val stamp = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
        var file = File(dir, "pull_$stamp.json")
        var suffix = 1
        while (file.exists()) {
            file = File(dir, "pull_${stamp}_$suffix.json")
            suffix++
        }

        val pointsJson = JSONArray()
        for (p in result.points) {
            val o = JSONObject()
                .put("rpm", p.rpm)
                .put("whp", p.whp)
                .put("wtq", p.wtq)
            if (p.boostPsi != null) o.put("boostPsi", p.boostPsi)
            pointsJson.put(o)
        }

        val json = JSONObject()
            .put("format", "raytuned-dyno")
            .put("version", 1)
            .put("when", now.toString())
            .put("label", label)
            .put("source", source)
            .put("peakWhp", result.peakWhp)
            .put("peakWhpRpm", result.peakWhpRpm)
            .put("peakWtq", result.peakWtq)
            .put("peakWtqRpm", result.peakWtqRpm)
            .put("peakBoostPsi", result.peakBoostPsi ?: JSONObject.NULL)
            .put("minRpm", result.minRpm)
            .put("maxRpm", result.maxRpm)
            .put("durationS", result.durationS)
            .put("avgRateHz", result.avgRateHz)
            .put("saeFactor", result.saeFactor)
            .put("gear", result.gear)
            .put("vehicleLabel", result.vehicleLabel)
            .put("totalWeightLbs", result.totalWeightLbs)
            .put("points", pointsJson)

        file.writeText(json.toString(2))
        val whenText = now.toString().take(16).replace('T', ' ')
        return SavedDynoPull(file = file, whenText = whenText, label = label, source = source, result = result)
    }

    private fun loadHistory(): List<SavedDynoPull> =
        (dir.listFiles { f -> f.extension == "json" } ?: emptyArray())
            .sortedByDescending { it.name }
            .mapNotNull { f ->
                runCatching {
                    val j = JSONObject(f.readText())
                    val ptsArr = j.getJSONArray("points")
                    val points = (0 until ptsArr.length()).map { i ->
                        val o = ptsArr.getJSONObject(i)
                        DynoPoint(
                            rpm = o.getDouble("rpm"),
                            whp = o.getDouble("whp"),
                            wtq = o.getDouble("wtq"),
                            boostPsi = if (o.has("boostPsi") && !o.isNull("boostPsi")) o.getDouble("boostPsi") else null,
                        )
                    }
                    val result = DynoResult(
                        points = points,
                        peakWhp = j.getDouble("peakWhp"),
                        peakWhpRpm = j.getDouble("peakWhpRpm"),
                        peakWtq = j.getDouble("peakWtq"),
                        peakWtqRpm = j.getDouble("peakWtqRpm"),
                        peakBoostPsi = if (j.has("peakBoostPsi") && !j.isNull("peakBoostPsi")) j.getDouble("peakBoostPsi") else null,
                        minRpm = j.getDouble("minRpm"),
                        maxRpm = j.getDouble("maxRpm"),
                        durationS = j.getDouble("durationS"),
                        avgRateHz = j.getDouble("avgRateHz"),
                        saeFactor = j.getDouble("saeFactor"),
                        gear = j.getInt("gear"),
                        vehicleLabel = j.getString("vehicleLabel"),
                        totalWeightLbs = j.getDouble("totalWeightLbs"),
                    )
                    val whenText = j.getString("when").take(16).replace('T', ' ')
                    val label = j.optString("label", f.nameWithoutExtension)
                    val source = j.optString("source", "Saved Pull")
                    SavedDynoPull(file = f, whenText = whenText, label = label, source = source, result = result)
                }.getOrNull()
            }

    companion object {
        private const val PREFS_NAME = "raytunes_dyno"
        private const val KEY_PRESET_ID = "presetId"
        private const val KEY_GEAR = "gear"
        private const val KEY_DRIVER_WEIGHT = "driverWeightLbs"
        private const val KEY_SAE_CORRECTION = "saeCorrection"
        private const val KEY_AMBIENT_TEMP_F = "ambientTempF"
        private const val KEY_BARO_INHG = "baroInHg"
        private const val KEY_SMOOTHING = "smoothing"
        private const val KEY_PRESET_CUSTOMIZED = "presetCustomized"
    }
}
