package com.raytunes

import com.raytunes.params.DisplayUnit
import com.raytunes.params.ParamSource
import com.raytunes.params.Parameter
import com.raytunes.params.Quantity
import com.raytunes.params.StandardParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayUnitTest {
    private fun param(unit: String, decimals: Int = 1) = Parameter("x", "X", unit, ParamSource.SubUds(0, 1), decimals = decimals)

    private fun shown(unit: String, decimals: Int, value: Double, to: DisplayUnit): String {
        val p = param(unit, decimals)
        val units = mapOf(to.quantity to to)
        return "${p.shown(value, units)} ${p.shownUnit(units)}"
    }

    @Test
    fun valuesAreConverted() {
        assertEquals("0 C", shown("F", 0, 32.0, DisplayUnit.C))
        assertEquals("107 C", shown("F", 0, 225.0, DisplayUnit.C)) // the coolant warning
        assertEquals("212 F", shown("degC", 0, 100.0, DisplayUnit.F))
        assertEquals("1.31 bar", shown("psi", 1, 19.0, DisplayUnit.BAR))
        assertEquals("1.31 x100 kPa", shown("psi", 1, 19.0, DisplayUnit.KPA_100))
        assertEquals("131 kPa", shown("psi", 1, 19.0, DisplayUnit.KPA))
        assertEquals("-0.83 bar", shown("psi", 1, -12.0, DisplayUnit.BAR))
        assertEquals("100 km/h", shown("mph", 0, 62.137, DisplayUnit.KMH))
        assertEquals("350 Nm", shown("ft-lb", 0, 258.15, DisplayUnit.NM))
        assertEquals("161 km", shown("mi", 0, 100.0, DisplayUnit.KM))
    }

    @Test
    fun absolutePressureStaysAbsolute() {
        assertEquals("1.01 bar abs", shown("psia", 1, 14.7, DisplayUnit.BAR))
        assertEquals("14.7 psi abs", shown("kPa abs", 0, 101.325, DisplayUnit.PSI))
    }

    @Test
    fun aMultipleOfAUnitIsConverted() {
        assertEquals("150 bar", shown("MPa", 1, 15.0, DisplayUnit.BAR))
        assertEquals("101 kPa", shown("inHg", 1, 29.92, DisplayUnit.KPA))
    }

    @Test
    fun nothingChangesUntilAUnitIsChosen() {
        assertEquals(emptyMap<Quantity, DisplayUnit>(), UiState().defaultUnits)
        assertEquals(emptyMap<Quantity, DisplayUnit>(), UiState().units)
        for (p in StandardParams.all) {
            assertEquals(p.unit, p.shownUnit(emptyMap()))
            assertEquals(p.format(12.345), p.shown(12.345, emptyMap()))
        }
    }

    @Test
    fun aUnitWithoutAnAlternativeIsNeverConverted() {
        val all = DisplayUnit.entries.associateBy { it.quantity }
        for (unit in listOf("rpm", "%", "raw", "lambda", "g/s", "deg", "V", "")) {
            assertNull(param(unit).sourceUnit)
            assertEquals(unit, param(unit).shownUnit(all))
            assertEquals("12.3", param(unit).shown(12.34, all))
        }
    }

    @Test
    fun tappingChangesOneQuantityAndComesBackRound() {
        val boost = param("psi")
        val speed = param("mph")
        var units = boost.nextUnits(emptyMap())
        assertEquals("bar", boost.shownUnit(units))
        assertEquals("mph", speed.shownUnit(units))
        units = boost.nextUnits(speed.nextUnits(units))
        assertEquals("x100 kPa", boost.shownUnit(units))
        assertEquals("km/h", speed.shownUnit(units))
        units = boost.nextUnits(units)
        assertEquals("kPa", boost.shownUnit(units))
        units = boost.nextUnits(units)
        assertEquals("psi", boost.shownUnit(units))
        assertEquals("km/h", speed.shownUnit(units))
        // A value decoded in metric starts from its own unit, and one without an alternative does nothing.
        assertEquals("F", param("degC").let { it.shownUnit(it.nextUnits(emptyMap())) })
        assertEquals(units, param("rpm").nextUnits(units))
    }
}
