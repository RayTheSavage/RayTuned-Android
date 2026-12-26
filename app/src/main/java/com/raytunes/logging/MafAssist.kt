package com.raytunes.logging

import java.util.Locale
import kotlin.math.abs

/**
 * MAF scaling assistant: works out how far off each point of the ROM's MAF Sensor Scaling table
 * is, from logs driven on that ROM.
 *
 * How much fuel the ECU needs to add or take away tells you how wrong the airflow reading is:
 *  - closed loop (cruise, idle): error % = short term + long term fuel trim.
 *  - open loop (enrichment, full throttle): error % = (measured lambda / commanded lambda - 1) + long term trim.
 * Positive = the engine was leaner than the ECU expected = the MAF under-reads there = raise those
 * table values by that %. Negative = lower them.
 *
 * Each sample's airflow (g/s) is placed on the table between the two points it falls between and
 * shared between them by distance, so every voltage point gets the corrections from the airflow it covers.
 * Samples that would mislead are skipped: engine not warm, fast throttle/airflow changes, decel fuel cut.
 */
object MafAssist {

    const val WARM_F = 170.0
    const val MIN_WEIGHT = 8.0
    const val MAX_STEP_PCT = 10.0

    class Point(
        val volts: String,
        /** Table value now (g/s). */
        val gps: Double,
        /** Samples that landed on this point (weighted). */
        val weight: Double,
        /** Average airflow error at this point, %, or null when there's too little data. */
        val errorPct: Double?,
    ) {
        /** The change to make, capped at ±[MAX_STEP_PCT] per round (log again after). */
        val suggestedPct: Double? get() = errorPct?.coerceIn(-MAX_STEP_PCT, MAX_STEP_PCT)
        val suggestedGps: Double? get() = suggestedPct?.let { gps * (1 + it / 100) }
    }

    class Result(
        val points: List<Point>,
        /** Airflow-weighted average error where there was data, %. */
        val averagePct: Double?,
        val usedClosed: Int,
        val usedOpen: Int,
        /** Why samples were left out, and how many. */
        val skipped: Map<String, Int>,
        /** Values that weren't in the logs (so part of the check couldn't run). */
        val missing: List<String>,
    )

    private fun LogData.col(vararg names: String, exclude: List<String> = emptyList()): LogColumn? {
        for (n in names) columns.firstOrNull { it.name.equals(n, true) }?.let { return it }
        for (n in names) columns.firstOrNull { c -> c.name.contains(n, true) && exclude.none { c.name.contains(it, true) } }?.let { return it }
        return null
    }

    /**
     * [table]: the MAF Sensor Scaling values (g/s, rising with voltage); [volts]: its axis labels.
     */
    fun analyze(logs: List<LogData>, table: DoubleArray, volts: List<String>): Result {
        require(table.size >= 2 && table.size == volts.size) { "MAF table and its axis don't match" }
        val sum = DoubleArray(table.size)
        val weight = DoubleArray(table.size)
        val skipped = linkedMapOf<String, Int>()
        val missing = linkedSetOf<String>()
        var closed = 0
        var open = 0
        fun skip(why: String) { skipped[why] = (skipped[why] ?: 0) + 1 }

        for (log in logs) {
            val maf = log.col("Mass Airflow", "MAF", "Airflow", exclude = listOf("volt", "correction", "scaling"))
            if (maf == null) { missing += "Mass Airflow (g/s)"; continue }
            val stft = log.col("Short Term Fuel Trim", "Fuel Correction", "A/F Correction")
            val ltft = log.col("Long Term Fuel Trim", "Long-Term Fuel Trim", "A/F Learning")
            val lambda = log.col("Lambda (Wideband)", "A/F Sensor Lambda", "Closed Loop Lambda", "Lambda", exclude = listOf("command", "target"))
            val cmdLambda = log.col("Commanded Lambda", "Target Lambda", "Closed Loop Target (Lambda)")
                ?: log.col("Closed Loop Target")?.takeIf { it.unit.equals("lambda", ignoreCase = true) }
            val afr = log.col("Air/Fuel Ratio", "A/F Sensor", exclude = listOf("command", "target", "vs", "lambda"))
                ?.takeUnless { it.unit.equals("lambda", ignoreCase = true) }
            val cmdAfr = log.col("Commanded AFR", "Target AFR", "Final Fueling Base")
            val throttle = log.col("Throttle Position", "Throttle", "Accelerator Pedal", exclude = listOf("target", "learn"))
            val rpm = log.col("Engine Speed", "RPM")
            val coolant = log.col("Coolant Temp", "Coolant")
            val coolantIsC = coolant != null && coolant.unit.trim().lowercase(Locale.US).let {
                it == "c" || it == "°c" || it == "deg c" || it == "degc" || it == "celsius"
            }
            if (stft == null && ltft == null) missing += "Fuel trims (Short and Long Term Fuel Trim)"
            if ((lambda == null || cmdLambda == null) && (afr == null || cmdAfr == null)) {
                missing += "Wideband and commanded air/fuel (for full-throttle corrections)"
            }

            fun v(c: LogColumn?, i: Int) = c?.values?.getOrNull(i)?.takeIf { !it.isNaN() }
            fun measured(i: Int): Double? = v(lambda, i) ?: v(afr, i)?.div(14.7)
            fun commanded(i: Int): Double? = v(cmdLambda, i) ?: v(cmdAfr, i)?.div(14.7)

            for (i in 0 until log.rows) {
                val g = v(maf, i) ?: continue
                val c = v(coolant, i)?.let { if (coolantIsC) it * 9.0 / 5.0 + 32.0 else it }
                if (c != null && c < WARM_F) { skip("Engine not warm yet"); continue }
                val t = v(throttle, i)
                val r = v(rpm, i)
                if (t != null && t < 1.0 && r != null && r > 1500) { skip("Decel fuel cut"); continue }
                // Steady samples only: compare with the one before and the one after.
                val steady = listOf(i - 1, i + 1).all { j ->
                    val gj = v(maf, j) ?: return@all true
                    val tj = v(throttle, j)
                    abs(gj - g) <= 0.15 * maxOf(g, 5.0) && (t == null || tj == null || abs(tj - t) <= 5.0)
                }
                if (!steady) { skip("Throttle or airflow changing fast"); continue }

                val cmd = commanded(i)
                if (cmd != null && cmd < 0.5) { skip("Implausible correction (sensor fault?)"); continue }
                val enriching = cmd != null && cmd in 0.5..0.97
                val error: Double = if (enriching) {
                    val m = measured(i) ?: run { skip("Full throttle without a wideband reading"); null } ?: continue
                    if (m <= 0.5) { skip("Implausible correction (sensor fault?)"); continue }
                    (m / cmd!! - 1) * 100 + (v(ltft, i) ?: 0.0)
                } else {
                    if (stft == null && ltft == null) { skip("No fuel trims"); continue }
                    if (cmd == null) {
                        // No commanded value: only trust trims when the engine is clearly cruising.
                        val m = measured(i)
                        if (m != null && abs(m - 1.0) > 0.05) { skip("Not in closed loop"); continue }
                    }
                    (v(stft, i) ?: 0.0) + (v(ltft, i) ?: 0.0)
                }
                if (!error.isFinite() || abs(error) > 35) { skip("Implausible correction (sensor fault?)"); continue }

                // Place the airflow on the table: between points k and k+1.
                val k = (0 until table.size - 1).firstOrNull { g >= table[it] && g <= table[it + 1] && table[it + 1] > table[it] }
                if (k == null) { skip(if (g > table.last()) "Above the end of the table" else "Below the table's working range"); continue }
                val f = (g - table[k]) / (table[k + 1] - table[k])
                sum[k] += error * (1 - f); weight[k] += 1 - f
                sum[k + 1] += error * f; weight[k + 1] += f
                if (enriching) open++ else closed++
            }
        }

        val points = table.indices.map { i ->
            Point(volts[i], table[i], weight[i], if (weight[i] >= MIN_WEIGHT) sum[i] / weight[i] else null)
        }
        val withData = points.filter { it.errorPct != null }
        val avg = if (withData.isEmpty()) null else withData.sumOf { it.errorPct!! * it.weight } / withData.sumOf { it.weight }
        return Result(points, avg, closed, open, skipped, missing.toList())
    }
}
