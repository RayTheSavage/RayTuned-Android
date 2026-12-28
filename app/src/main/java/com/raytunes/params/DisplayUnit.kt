package com.raytunes.params

import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt

/** What a unit measures. Tapping a Live card changes the unit of every value of the same quantity. */
enum class Quantity(val label: String) {
    TEMPERATURE("Temperature"),
    PRESSURE("Pressure"),
    SPEED("Speed"),
    TORQUE("Torque"),
    DISTANCE("Distance");

    val units: List<DisplayUnit> get() = DisplayUnit.entries.filter { it.quantity == this }
}

/** A unit the Live screen can show. x of it is x * [scale] + [offset] of the quantity's first unit here. */
enum class DisplayUnit(val label: String, val quantity: Quantity, val scale: Double = 1.0, val offset: Double = 0.0) {
    F("F", Quantity.TEMPERATURE),
    C("C", Quantity.TEMPERATURE, 1.8, 32.0),
    PSI("psi", Quantity.PRESSURE),
    BAR("bar", Quantity.PRESSURE, 14.503774),
    KPA_100("x100 kPa", Quantity.PRESSURE, 14.503774), // as Subaru's own boost gauge reads
    KPA("kPa", Quantity.PRESSURE, 0.14503774),
    MPH("mph", Quantity.SPEED),
    KMH("km/h", Quantity.SPEED, 0.62137119),
    FT_LB("ft-lb", Quantity.TORQUE),
    NM("Nm", Quantity.TORQUE, 0.73756215),
    MI("mi", Quantity.DISTANCE),
    KM("km", Quantity.DISTANCE, 0.62137119);

    /** The next unit of the same quantity, back to the first after the last. */
    fun next(): DisplayUnit = quantity.units.let { it[(it.indexOf(this) + 1) % it.size] }
}

/** The unit a value is decoded in: [factor] of [unit], such as 1 MPa = 1000 kPa. */
class SourceUnit private constructor(val unit: DisplayUnit, private val factor: Double, private val absolute: Boolean) {
    fun convert(value: Double, to: DisplayUnit): Double = (value * factor * unit.scale + unit.offset - to.offset) / to.scale

    /** Digits that keep about the resolution the value has in its own unit. */
    fun decimals(own: Int, to: DisplayUnit): Int = (own + log10(to.scale / (factor * unit.scale)).roundToInt()).coerceAtLeast(0)

    fun label(to: DisplayUnit): String = if (absolute) "${to.label} abs" else to.label

    companion object {
        /** Null for a unit that has no alternative, such as rpm. */
        fun of(unit: String): SourceUnit? {
            val u = unit.trim().lowercase(Locale.US)
            val absolute = u == "psia" || u.endsWith(" abs")
            return when (u.removeSuffix(" abs")) {
                "f" -> DisplayUnit.F to 1.0
                "c", "degc" -> DisplayUnit.C to 1.0
                "psi", "psia" -> DisplayUnit.PSI to 1.0
                "bar" -> DisplayUnit.BAR to 1.0
                "kpa" -> DisplayUnit.KPA to 1.0
                "mpa" -> DisplayUnit.KPA to 1000.0
                "inhg" -> DisplayUnit.KPA to 3.386389
                "mph" -> DisplayUnit.MPH to 1.0
                "km/h" -> DisplayUnit.KMH to 1.0
                "ft-lb" -> DisplayUnit.FT_LB to 1.0
                "nm" -> DisplayUnit.NM to 1.0
                "mi" -> DisplayUnit.MI to 1.0
                else -> null
            }?.let { (d, factor) -> SourceUnit(d, factor, absolute) }
        }
    }
}
