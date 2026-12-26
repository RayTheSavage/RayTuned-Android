package com.raytunes.flash

import java.util.Locale

/**
 * The tune features RayTuned offers for the 2015–2021 WRX, and the settings the user can adjust.
 * On a real car nothing is written yet (flashing stays locked); the simulator uses all of this.
 * See FEATURES_DESIGN.md.
 */
enum class FeatureKind(
    val title: String,
    val blurb: String,
    /** Usable now (in the simulator). False = shown greyed out, can't be picked. */
    val ready: Boolean,
    /** Why it isn't ready, shown on greyed-out features. */
    val notReady: String? = null,
) {
    Preset(
        "Presets",
        "Change maps that are already in the stock ROM.",
        ready = true,
    ),
    Patch(
        "ROM patches",
        "Add new behaviour to the ECU, like launch control.",
        ready = false,
        notReady = "Not ready yet: the stock ECU has no code for this, so it has to be added to the ROM first.",
    ),
    Tool(
        "Tuning tools",
        "Help you build or check a tune from your own logs.",
        ready = false,
        notReady = "Not ready yet: not built.",
    ),
}

/** One adjustable setting of a feature. */
sealed interface FeatureSetting {
    val key: String
    val label: String
    val default: String

    /** Pick one of a few choices. */
    class Choice(override val key: String, override val label: String, val options: List<String>, val help: String? = null) :
        FeatureSetting {
        override val default get() = options.first()
    }

    /** A number with a safe range. */
    class Number(
        override val key: String,
        override val label: String,
        val unit: String,
        val min: Double,
        val max: Double,
        val step: Double,
        val defaultValue: Double,
        val help: String? = null,
    ) : FeatureSetting {
        override val default get() = format(defaultValue)
        val decimals get() = if (step < 1) 1 else 0
        fun format(v: Double) = String.format(Locale.US, "%.${decimals}f", v)
        fun clamp(v: Double) = (Math.round((v.coerceIn(min, max) - min) / step) * step + min).coerceIn(min, max)
    }

    /** Another tune file the user picks (e.g. map 2 for map switching). */
    class FileSlot(override val key: String, override val label: String, val help: String) : FeatureSetting {
        override val default get() = ""
    }
}

class TuneFeature(
    val id: String,
    val name: String,
    val kind: FeatureKind,
    val description: String,
    val settings: List<FeatureSetting> = emptyList(),
    /** Parts that must be installed on the car first. */
    val hardware: String? = null,
    /** Overrides the kind's readiness for one feature (e.g. a finished tool). */
    private val readyOverride: Boolean? = null,
    /** Shown under the feature: anything the user should know before using it. */
    val note: String? = null,
) {
    val ready: Boolean get() = readyOverride ?: kind.ready

    /** Default value for every setting. */
    fun defaults(): Map<String, String> = settings.associate { it.key to it.default }

    /** "rpm=4000;mph=3" -> readable "4000 rpm, 3 mph". */
    fun describe(values: Map<String, String>): String = settings.mapNotNull { s ->
        val v = values[s.key]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        when (s) {
            is FeatureSetting.Number -> "$v ${s.unit}".trim()
            is FeatureSetting.Choice -> v
            is FeatureSetting.FileSlot -> "${s.label}: $v"
        }
    }.joinToString(", ")
}

val FEATURE_CATALOG = listOf(
    TuneFeature(
        id = "intake",
        name = "Aftermarket intake",
        kind = FeatureKind.Preset,
        description = "Corrects MAF scaling so the ECU measures airflow right with your intake.",
        settings = listOf(
            FeatureSetting.Choice(
                "housing", "MAF housing",
                listOf("Stock size", "Larger than stock"),
                help = "Intakes that keep the stock-size MAF housing usually need little or no change.",
            ),
            FeatureSetting.Number(
                "maf", "MAF correction", "%", min = -10.0, max = 30.0, step = 1.0, defaultValue = 0.0,
                help = "Starting point only. Log fuel trims afterwards and adjust (MAF scaling assistant).",
            ),
        ),
        hardware = "The intake itself",
        note = "Intake makers don't publish MAF calibrations, so RayTuned starts from a correction you set and refines it from your logs.",
    ),
    TuneFeature(
        id = "ebcs",
        name = "3-port boost control solenoid",
        kind = FeatureKind.Preset,
        description = "Switches boost control to a 3-port solenoid: inverted wastegate duty and solenoid frequency, " +
            "starting from a conservative base.",
        hardware = "Any 3-port solenoid installed (Perrin, Grimmspeed, IAG...)",
        note = "Brands differ a little in plumbing and response, so start conservative and fine-tune duty from logs.",
    ),
    TuneFeature(
        id = "injectors",
        name = "Injector upgrade",
        kind = FeatureKind.Preset,
        description = "Injector scaling for higher-flow injectors.",
        settings = listOf(
            FeatureSetting.Number("flow", "Extra flow over stock", "%", min = 5.0, max = 60.0, step = 1.0, defaultValue = 15.0),
        ),
        hardware = "Upgraded injectors",
    ),
    TuneFeature(
        id = "revlimit",
        name = "Rev limit",
        kind = FeatureKind.Preset,
        description = "Moves the rev limiter, within safe limits.",
        settings = listOf(
            FeatureSetting.Number("rpm", "Rev limit", "rpm", min = 6000.0, max = 7000.0, step = 50.0, defaultValue = 6700.0),
        ),
    ),
    TuneFeature(
        id = "launch",
        name = "Launch control",
        kind = FeatureKind.Patch,
        description = "A separate rev limit while stopped with the clutch in, for consistent launches.",
        settings = listOf(
            FeatureSetting.Number("rpm", "Launch rpm", "rpm", min = 3000.0, max = 5500.0, step = 100.0, defaultValue = 4000.0),
            FeatureSetting.Number(
                "mph", "Works below", "mph", min = 0.0, max = 10.0, step = 1.0, defaultValue = 3.0,
                help = "Above this speed the normal rev limit applies.",
            ),
            FeatureSetting.Number(
                "timing", "Timing at the limiter", "deg", min = -10.0, max = 10.0, step = 1.0, defaultValue = 0.0,
                help = "Less timing builds boost on the line but makes more heat. 0 = no change.",
            ),
        ),
    ),
    TuneFeature(
        id = "ffs",
        name = "Flat-foot shifting",
        kind = FeatureKind.Patch,
        description = "Hold full throttle through shifts; the ECU holds rpm while the clutch is in.",
        settings = listOf(
            FeatureSetting.Number("rpm", "Works above", "rpm", min = 2500.0, max = 6000.0, step = 100.0, defaultValue = 3500.0),
            FeatureSetting.Number("throttle", "Throttle at least", "%", min = 50.0, max = 100.0, step = 5.0, defaultValue = 90.0),
            FeatureSetting.Number(
                "hold", "Hold rpm above the shift point", "rpm", min = 0.0, max = 500.0, step = 50.0, defaultValue = 200.0,
                help = "How far rpm may rise while the clutch is in.",
            ),
        ),
    ),
    TuneFeature(
        id = "mapswitch",
        name = "Map switching",
        kind = FeatureKind.Patch,
        description = "Switch between this tune and a second map from the cruise control buttons.",
        settings = listOf(
            FeatureSetting.FileSlot(
                "map2", "Second map",
                help = "Pick the tune file to use as map 2. How map 2 gets stored in the ECU is still being worked out.",
            ),
        ),
        note = "Map 1 is the tune you're building now.",
    ),
    TuneFeature(
        id = "mafassist",
        name = "MAF scaling assistant",
        kind = FeatureKind.Tool,
        description = "Suggests MAF scaling corrections from your logged fuel trims and wideband. Tune tab → MAF scaling assistant.",
        readyOverride = true,
    ),
    TuneFeature(
        id = "knockcheck",
        name = "Log check",
        kind = FeatureKind.Tool,
        description = "Flags knock, lean AFR and boost spikes in a log after a tune change. Logs tab → Check on any saved log.",
        readyOverride = true,
    ),
)

/** Features that change the ROM (presets and patches). */
val FLASHABLE_FEATURES = FEATURE_CATALOG.filter { it.kind != FeatureKind.Tool }

fun featureById(id: String) = FEATURE_CATALOG.firstOrNull { it.id == id }

/**
 * How a feature and its settings are stored in the RayTuned signature inside the ROM:
 * "launch:rpm=4000;mph=3;timing=0". Short, readable, and any phone can read it back.
 */
object FeatureCodec {
    fun encode(id: String, values: Map<String, String>): String =
        if (values.isEmpty()) id
        else id + ":" + values.entries.sortedBy { it.key }.joinToString(";") { (k, v) -> "$k=${v.replace(";", ",").take(60)}" }

    fun decode(text: String): Pair<String, Map<String, String>> {
        val id = text.substringBefore(':')
        val rest = text.substringAfter(':', "")
        val values = rest.split(';').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        return id to values
    }

    /** "launch:rpm=4000;mph=3" -> "Launch control (4000 rpm, 3 mph)". */
    fun readable(text: String): String {
        val (id, values) = decode(text)
        if (id == "map-edit") return "Map edits (web editor)"
        val f = featureById(id) ?: return text
        val d = f.describe(values)
        return if (d.isEmpty()) f.name else "${f.name} ($d)"
    }
}
