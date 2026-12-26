package com.raytunes.perf

/** One saved run's time for a metric (e.g. "0-60 mph"), for the progress chart. */
data class ProgressPoint(val whenText: String, val seconds: Double, val trapMph: Double?)

/**
 * How one metric has changed across saved runs. Only runs timed the same way are compared:
 * same speed source (GPS vs car speed) and same rollout setting.
 */
data class MetricProgress(
    val label: String,
    /** Oldest first. */
    val points: List<ProgressPoint>,
) {
    val best: ProgressPoint get() = points.minBy { it.seconds }
    val first: ProgressPoint get() = points.first()
    val latest: ProgressPoint get() = points.last()
    /** Seconds gained from the first run to the best run (positive = quicker). */
    val gainedVsFirst: Double get() = first.seconds - best.seconds
    /** Latest run compared with the one before it (positive = quicker), or null with one run. */
    val lastChange: Double? get() = if (points.size < 2) null else points[points.size - 2].seconds - latest.seconds
}

object RunProgress {
    /** Metrics worth following, in display order. */
    val METRICS = listOf("0-60 mph", "0-100 km/h", "60-130 mph", "1/8 mile", "1/4 mile", "1/2 mile", "0-100 mph", "60 ft")

    private fun matches(run: SavedRun, source: String, rollout: Boolean) = run.source == source && run.result.rollout == rollout

    private fun point(run: SavedRun, label: String): ProgressPoint? {
        run.result.speedSplits.firstOrNull { it.target.label == label }?.let { return ProgressPoint(run.whenText, it.seconds, null) }
        run.result.distanceSplits.firstOrNull { it.target.label == label }?.let {
            return ProgressPoint(run.whenText, it.seconds, if (it.target.showSpeed) it.mph else null)
        }
        return null
    }

    /** Metrics that have at least one time among the comparable runs. */
    fun available(history: List<SavedRun>, source: String, rollout: Boolean): List<String> {
        val runs = history.filter { matches(it, source, rollout) }
        return METRICS.filter { m -> runs.any { point(it, m) != null } }
    }

    /** Progress for [label] across comparable runs, oldest first; null if no run has it. */
    fun of(history: List<SavedRun>, label: String, source: String, rollout: Boolean): MetricProgress? {
        val pts = history.filter { matches(it, source, rollout) }
            .sortedBy { it.file.name } // run_yyyy-MM-dd_HH-mm-ss.json sorts oldest first
            .mapNotNull { point(it, label) }
        return if (pts.isEmpty()) null else MetricProgress(label, pts)
    }
}
