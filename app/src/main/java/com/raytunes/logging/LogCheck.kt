package com.raytunes.logging

import java.util.Locale

/**
 * Log check: looks through a log for the things to worry about after a tune change.
 *   - knock (feedback knock correction pulling timing), fine knock learn, DAM dropping
 *   - lean air/fuel under load
 *   - boost overshooting its target (or very high boost when no target was logged)
 *   - fuel trims far from zero (MAF scaling or a leak), hot coolant / intake air
 *
 * Works on RayTuned logs and RomRaider-style logs: columns are found by name, so a check
 * whose values weren't logged is listed as skipped instead of silently passing.
 * The limits below are RayTuned's warning levels for a street FA20DIT, not factory numbers.
 */
object LogCheck {

    enum class Level { Ok, Note, Warning, Danger }

    class Finding(
        val level: Level,
        val title: String,
        val detail: String,
        /** Time of the worst sample (ms from the start of the log), to look it up on the chart. */
        val atMs: Double? = null,
    )

    class Report(
        val durationS: Double,
        val samples: Int,
        val pulls: Int,
        val summary: List<String>,
        val findings: List<Finding>,
        /** Checks that couldn't run because their values weren't in the log. */
        val skipped: List<String>,
    ) {
        val worst: Level get() = findings.maxOfOrNull { it.level } ?: Level.Ok
    }

    // Limits
    const val KNOCK_DANGER_DEG = -2.8
    const val FLKC_WARN_DEG = -2.1
    const val DAM_WARN = 1.0
    const val LEAN_WARN_AFR = 11.8
    const val LEAN_DANGER_AFR = 12.5
    const val LOAD_THROTTLE = 80.0
    const val LOAD_BOOST_PSI = 5.0
    const val OVERSHOOT_WARN_PSI = 2.0
    const val OVERSHOOT_DANGER_PSI = 4.0
    const val BOOST_HIGH_PSI = 22.0
    const val TRIM_WARN = 10.0
    const val COOLANT_WARN_F = 225.0
    const val IAT_WARN_F = 140.0

    private fun LogData.col(
        vararg names: String,
        exclude: List<String> = emptyList(),
        predicate: (LogColumn) -> Boolean = { true },
    ): LogColumn? {
        for (n in names) {
            columns.firstOrNull { c ->
                c.name.equals(n, true) && exclude.none { c.name.contains(it, true) } && predicate(c)
            }?.let { return it }
        }
        for (n in names) {
            columns.firstOrNull { c ->
                c.name.contains(n, true) && exclude.none { c.name.contains(it, true) } && predicate(c)
            }?.let { return it }
        }
        return null
    }

    private fun isCelsius(unit: String): Boolean {
        val u = unit.trim().lowercase(Locale.US)
        return u == "c" || u == "°c" || u == "deg c" || u == "degc" || u == "celsius"
    }

    private fun pressureScaleToPsi(unit: String, defaultKpa: Boolean): Double {
        val u = unit.trim().lowercase(Locale.US)
        return when {
            u == "psi" || u == "psia" || u == "psig" -> 1.0
            u == "kpa" || u.startsWith("kpa") -> 0.1450377
            u == "bar" || u == "bara" || u == "barg" -> 14.50377
            u == "inhg" -> 0.491154
            u.isEmpty() && defaultKpa -> 0.1450377
            else -> 1.0
        }
    }

    private fun toGaugeBoostPsi(col: LogColumn, rows: Int): LogColumn {
        val u = col.unit.trim().lowercase(Locale.US)
        val scale = pressureScaleToPsi(u, defaultKpa = false)
        val absOffset = when {
            u == "psia" || u == "kpa abs" || u == "bara" -> 14.696
            else -> 0.0
        }
        if (scale == 1.0 && absOffset == 0.0) return col
        return LogColumn(
            "${col.name} (psi)",
            DoubleArray(rows) { col.values[it] * scale - absOffset },
        )
    }

    private fun f(v: Double, d: Int = 1) = String.format(Locale.US, "%.${d}f", v)
    private fun s(ms: Double) = String.format(Locale.US, "%.1f s", ms / 1000)

    fun check(log: LogData): Report {
        val rpm = log.col("Engine Speed", "RPM")
        val throttle = log.col("Throttle Position", "Throttle", "Accelerator Pedal", exclude = listOf("target", "learn"))
        var boost = log.col("Boost", "Manifold Relative Pressure", exclude = listOf("target", "error", "limit", "duty"))
            ?.let { toGaugeBoostPsi(it, log.rows) }
        val target = log.col("Target Boost", "Boost Target")
            ?.let { toGaugeBoostPsi(it, log.rows) }
        val fbkc = log.col("Feedback Knock Correction", "Knock Correction", "FBKC", exclude = listOf("fine", "learn", "advance", "total"))
        val flkc = log.col("Fine Knock Learn", "FLKC", "Fine Learning Knock Correction")
        val dam = log.col("Dynamic Advance Multiplier", "DAM", "IAM")
        val afrCol = log.col(
            "Air/Fuel Ratio", "AFR", "A/F Sensor", "Wideband",
            exclude = listOf("target", "error", "vs", "lambda", "command"),
            predicate = { !it.unit.equals("lambda", ignoreCase = true) },
        )
        val lambda = if (afrCol == null) {
            log.col(
                "Lambda (Wideband)", "A/F Sensor Lambda", "Closed Loop Lambda", "Lambda",
                exclude = listOf("command", "target", "error", "vs"),
            ) ?: log.columns.firstOrNull { c ->
                c.unit.equals("lambda", ignoreCase = true) &&
                    listOf("command", "target", "error", "vs").none { c.name.contains(it, true) }
            }
        } else {
            null
        }
        val stft = log.col("Short Term Fuel Trim", "Fuel Correction", "A/F Correction")
        val ltft = log.col("Long Term Fuel Trim", "Long-Term Fuel Trim", "A/F Learning")
        val coolant = log.col("Coolant Temp", "Coolant")
        val iat = log.col("Intake Air Temp", "Intake Air Temperature", "IAT", exclude = listOf("2"))
        val load = log.col("Engine Load", "Calculated Load", "Load")
        if (boost == null) {
            // Boost from MAP and baro (inspecting each column's unit) or 2022+ VB WRX "Manifold Pressure" (psia).
            val baro = log.col("Barometric Pressure")
            val map = log.col("Manifold Absolute Pressure")
            if (map != null && baro != null) {
                val mapScale = pressureScaleToPsi(map.unit, defaultKpa = true)
                val baroScale = pressureScaleToPsi(baro.unit, defaultKpa = true)
                boost = LogColumn(
                    "Boost (psi)",
                    DoubleArray(log.rows) { map.values[it] * mapScale - baro.values[it] * baroScale },
                )
            } else {
                val mp = log.col("Manifold Pressure", exclude = listOf("relative", "absolute", "target", "error", "limit"))
                if (mp != null) {
                    val u = mp.unit.trim().lowercase(Locale.US)
                    val isAbsolute = u == "psia" || u == "kpa abs" || u == "bara"
                    val mpScale = pressureScaleToPsi(u, defaultKpa = false)
                    val baroScale = baro?.let { pressureScaleToPsi(it.unit, defaultKpa = true) } ?: 1.0
                    boost = if (isAbsolute) {
                        LogColumn(
                            "Boost (psi)",
                            DoubleArray(log.rows) { i ->
                                val baroPsi = baro?.values?.getOrNull(i)?.takeIf { !it.isNaN() }?.let { it * baroScale } ?: 14.696
                                mp.values[i] * mpScale - baroPsi
                            },
                        )
                    } else {
                        LogColumn("Boost (psi)", DoubleArray(log.rows) { mp.values[it] * mpScale })
                    }
                }
            }
        }

        fun v(c: LogColumn?, i: Int) = c?.values?.getOrNull(i)?.takeIf { !it.isNaN() }
        fun tempF(c: LogColumn, i: Int): Double? = v(c, i)?.let { if (isCelsius(c.unit)) it * 9.0 / 5.0 + 32.0 else it }
        fun underLoad(i: Int): Boolean {
            val t = v(throttle, i)
            val b = v(boost, i)
            val r = v(rpm, i) ?: return false
            return r >= 2500 && ((t != null && t >= LOAD_THROTTLE) || (b != null && b >= LOAD_BOOST_PSI))
        }
        /**
         * Real load for the air/fuel and heat checks: under boost when boost was logged (a throttle
         * tip-in before the turbo spools isn't load), otherwise high throttle above 2500 rpm.
         */
        fun boosted(i: Int): Boolean {
            if (boost == null) return underLoad(i)
            val b = v(boost, i) ?: return false
            return b >= LOAD_BOOST_PSI && (v(rpm, i) ?: 0.0) >= 2500
        }
        fun where(i: Int): String = listOfNotNull(
            v(rpm, i)?.let { "${f(it, 0)} rpm" },
            v(boost, i)?.let { "${f(it)} psi" },
            v(throttle, i)?.let { "${f(it, 0)}% throttle" },
            v(load, i)?.let { "${f(it, 2)} ${load!!.unit}".trim() },
        ).joinToString(", ")

        val findings = mutableListOf<Finding>()
        val skipped = mutableListOf<String>()

        /** Runs of consecutive samples where [hit] is true: (first, last) index pairs. */
        fun runs(hit: (Int) -> Boolean): List<IntRange> {
            val out = mutableListOf<IntRange>()
            var start = -1
            for (i in 0 until log.rows) {
                if (hit(i)) { if (start < 0) start = i } else if (start >= 0) { out += start until i; start = -1 }
            }
            if (start >= 0) out += start until log.rows
            return out
        }

        // Pulls: throttle >= 90 % for at least a second.
        val pulls = if (throttle == null) 0 else runs { (v(throttle, it) ?: 0.0) >= 90 }
            .count { log.timeMs[it.last] - log.timeMs[it.first] >= 1000 }

        // --- Knock ---
        if (fbkc == null) {
            skipped += "Knock (log Feedback Knock Correction)"
        } else {
            val events = runs { (v(fbkc, it) ?: 0.0) < -0.05 }
            if (events.isEmpty()) {
                findings += Finding(Level.Ok, "No knock", "Feedback knock correction stayed at 0 for the whole log.")
            } else {
                val worstIdx = events.flatMap { it.toList() }.minBy { v(fbkc, it) ?: 0.0 }
                val worst = v(fbkc, worstIdx)!!
                val loaded = events.count { r -> r.any(::underLoad) }
                val level = when {
                    worst <= KNOCK_DANGER_DEG -> Level.Danger
                    loaded > 0 -> Level.Warning
                    else -> Level.Note
                }
                val hasLoadSignal = throttle != null || boost != null
                val detail = "Worst at ${s(log.timeMs[worstIdx])}: ${where(worstIdx)}. " + when {
                    level == Level.Danger && loaded > 0 ->
                        "$loaded under load. This much timing pulled under load means the engine is knocking: back off timing or boost, or check fuel, before driving it hard again."
                    level == Level.Danger && !hasLoadSignal ->
                        "Load wasn't logged (add Throttle or Boost). A timing pull this large may be real knock: check fuel and timing before driving it hard again."
                    level == Level.Danger ->
                        "Only at light load (none under boost/WOT). A timing pull this large at light load can be false knock (rattle, clutch, AC) or lugging/fueling: check if it repeats or appears under load."
                    loaded > 0 ->
                        "$loaded under load. Watch it: if it repeats in the same place on more pulls, take timing out there."
                    else ->
                        "Only at light load (often noise). Small corrections at light load are common and usually harmless."
                }
                findings += Finding(
                    level,
                    "Knock: ${events.size} event${if (events.size == 1) "" else "s"}, worst ${f(worst, 2)}°",
                    detail,
                    log.timeMs[worstIdx],
                )
            }
        }
        if (flkc != null) {
            val worstIdx = (0 until log.rows).minByOrNull { v(flkc, it) ?: 0.0 }
            val worst = worstIdx?.let { v(flkc, it) } ?: 0.0
            if (worst < -0.05) {
                findings += Finding(
                    if (worst <= FLKC_WARN_DEG) Level.Warning else Level.Note,
                    "Fine knock learn down to ${f(worst, 2)}°",
                    "The ECU has learned to pull timing at ${where(worstIdx!!)}. Repeated knock there, not a one-off.",
                    log.timeMs[worstIdx],
                )
            }
        }
        if (dam != null) {
            val lowIdx = (0 until log.rows).minByOrNull { v(dam, it) ?: 1.0 }
            val low = lowIdx?.let { v(dam, it) } ?: 1.0
            val label = if (dam.name.contains("iam", ignoreCase = true) || dam.name.contains("ignition advance multiplier", ignoreCase = true)) "IAM" else "DAM"
            if (low < DAM_WARN - 0.001) {
                findings += Finding(
                    Level.Danger,
                    "$label dropped to ${f(low, 3)}",
                    "The ECU lost confidence in this tune/fuel and is pulling timing everywhere. Find the knock source before driving hard. " +
                        "(First seen at ${s(log.timeMs[lowIdx!!])}.)",
                    log.timeMs[lowIdx],
                )
            }
        }

        // --- Air/fuel under load ---
        val afr: ((Int) -> Double?)? = when {
            afrCol != null -> { i -> v(afrCol, i) }
            lambda != null -> { i -> v(lambda, i)?.let { it * 14.7 } }
            else -> null
        }
        if (afr == null) {
            skipped += "Air/fuel under load (log Air/Fuel Ratio or Lambda)"
        } else if (throttle == null && boost == null) {
            skipped += "Air/fuel under load (log Throttle or Boost, to know when it's under load)"
        } else {
            val leanRuns = runs { boosted(it) && (afr(it) ?: 0.0) > LEAN_WARN_AFR }
                .filter { log.timeMs[it.last] - log.timeMs[it.first] >= 200 || it.count() >= 3 }
            if (leanRuns.isEmpty()) {
                val loadSamples = (0 until log.rows).count(::boosted)
                findings += if (loadSamples == 0) Finding(Level.Note, "No time under load", "No samples under boost, so air/fuel under load couldn't be checked.")
                else Finding(Level.Ok, "Air/fuel under load OK", "Stayed at or richer than ${f(LEAN_WARN_AFR)}:1 under boost ($loadSamples samples).")
            } else {
                val worstIdx = leanRuns.flatMap { it.toList() }.maxBy { afr(it) ?: 0.0 }
                val worst = afr(worstIdx)!!
                findings += Finding(
                    if (worst >= LEAN_DANGER_AFR) Level.Danger else Level.Warning,
                    "Lean under load: up to ${f(worst)}:1",
                    "${leanRuns.size} time${if (leanRuns.size == 1) "" else "s"} leaner than ${f(LEAN_WARN_AFR)}:1 under load. Worst at ${s(log.timeMs[worstIdx])}: ${where(worstIdx)}. " +
                        "Lean at full load can melt pistons: check fuel pressure, injector scaling and MAF scaling before another pull.",
                    log.timeMs[worstIdx],
                )
            }
        }

        // --- Boost ---
        if (boost == null) {
            skipped += "Boost (log Boost, or Manifold Absolute + Barometric Pressure)"
        } else {
            val peakIdx = (0 until log.rows).maxByOrNull { v(boost, it) ?: -99.0 }
            if (target != null) {
                val overIdx = (0 until log.rows)
                    .filter { i ->
                        val b = v(boost, i); val t = v(target, i)
                        b != null && t != null && t >= 2.0
                    }
                    .maxByOrNull { i -> v(boost, i)!! - v(target, i)!! }
                val over = overIdx?.let { i -> v(boost, i)!! - v(target, i)!! } ?: 0.0
                val peakPsi = peakIdx?.let { v(boost, it) } ?: 0.0
                findings += when {
                    over >= OVERSHOOT_DANGER_PSI -> Finding(Level.Danger, "Boost overshoot: ${f(over)} psi over target",
                        "At ${s(log.timeMs[overIdx!!])}: ${f(v(boost, overIdx)!!)} psi vs target ${f(v(target, overIdx)!!)} psi (${where(overIdx)}). Lower wastegate duty where it spikes.", log.timeMs[overIdx])
                    over >= OVERSHOOT_WARN_PSI -> Finding(Level.Warning, "Boost overshoot: ${f(over)} psi over target",
                        "At ${s(log.timeMs[overIdx!!])}: ${f(v(boost, overIdx)!!)} psi vs target ${f(v(target, overIdx)!!)} psi. A little spike on spool is common; more needs less duty there.", log.timeMs[overIdx])
                    else -> Finding(Level.Ok, "Boost follows target", "Never more than ${f(OVERSHOOT_WARN_PSI)} psi over target. Peak ${f(peakPsi)} psi.")
                }
            } else {
                val peak = peakIdx?.let { v(boost, it) } ?: 0.0
                findings += if (peak >= BOOST_HIGH_PSI) Finding(Level.Warning, "High boost: ${f(peak)} psi",
                    "Peak at ${s(log.timeMs[peakIdx!!])}: ${where(peakIdx)}. Target boost wasn't logged, so overshoot couldn't be checked; log it next time.", log.timeMs[peakIdx])
                else Finding(Level.Note, "Peak boost ${f(peak)} psi", "Target boost wasn't logged, so overshoot couldn't be checked. Log Target Boost (Subaru) next time.")
            }
        }

        // --- Fuel trims (cruise) ---
        if (stft != null || ltft != null) {
            val total = { i: Int -> (v(stft, i) ?: 0.0) + (v(ltft, i) ?: 0.0) }
            val cruise = (0 until log.rows).filter { i -> !underLoad(i) && (v(rpm, i) ?: 0.0) > 1200 && (v(throttle, i) ?: 10.0) > 2 }
            if (cruise.size >= 20) {
                val avg = cruise.sumOf(total) / cruise.size
                val far = cruise.count { kotlin.math.abs(total(it)) > TRIM_WARN }
                if (kotlin.math.abs(avg) > TRIM_WARN || far > cruise.size / 4) {
                    findings += Finding(Level.Warning, "Fuel trims off: average ${f(avg)}%",
                        "Trims this far from 0 mean the ECU is correcting the fuel a lot: usually MAF scaling (intake) or an air leak. " +
                            (if (avg > 0) "Positive = it's adding fuel (running lean before correction)." else "Negative = it's taking fuel away (running rich before correction)."))
                } else {
                    findings += Finding(Level.Ok, "Fuel trims OK", "Average ${f(avg)}% at cruise.")
                }
            }
        }

        // --- Temperatures ---
        coolant?.let { c ->
            val i = (0 until log.rows).maxByOrNull { tempF(c, it) ?: -99.0 }
            val hot = i?.let { tempF(c, it) } ?: 0.0
            if (hot >= COOLANT_WARN_F) findings += Finding(Level.Warning, "Coolant hot: ${f(hot, 0)} °F", "At ${s(log.timeMs[i!!])}. The ECU pulls timing when it's this hot; let it cool before pulls.", log.timeMs[i])
        }
        iat?.let { c ->
            val loaded = (0 until log.rows).filter(::boosted)
            val i = loaded.maxByOrNull { tempF(c, it) ?: -99.0 }
            val hot = i?.let { tempF(c, it) } ?: 0.0
            if (hot >= IAT_WARN_F) findings += Finding(Level.Warning, "Intake air hot under load: ${f(hot, 0)} °F", "Heat soak raises knock risk; expect timing to be pulled. Back-to-back pulls make it worse.", log.timeMs[i!!])
        }

        val summary = listOfNotNull(
            "${f(log.durationMs / 1000)} s, ${log.rows} samples",
            if (throttle != null) "$pulls full-throttle pull${if (pulls == 1) "" else "s"}" else null,
            rpm?.let { "Max ${f(it.max, 0)} rpm" },
            boost?.let { "Peak boost ${f(it.max)} psi" },
        )
        val order = listOf(Level.Danger, Level.Warning, Level.Note, Level.Ok)
        return Report(log.durationMs / 1000, log.rows, pulls, summary, findings.sortedBy { order.indexOf(it.level) }, skipped)
    }
}
