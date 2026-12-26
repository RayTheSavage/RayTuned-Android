package com.raytunes

import com.raytunes.definitions.RomTable
import com.raytunes.definitions.Scaling
import com.raytunes.definitions.TableDef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** EcuFlash "bloblist" (switch) scalings: stored bytes matched to named values. */
class SwitchTableTest {
    private val onOff = Scaling(
        "Switch b7 f00", null, null, null, null, null, null, "bloblist", null,
        blobs = listOf("off" to "00", "on" to "80"),
    )

    @Test
    fun aSwitchReadsAsItsName() {
        val rom = ByteArray(0x20).also { it[0x10] = 0x80.toByte() }
        assertEquals(listOf("on"), RomTable(TableDef("Pedal Limits Disable", type = "1D", address = 0x10, scaling = onOff.name), onOff).readNames(rom))
        rom[0x10] = 0
        assertEquals(listOf("off"), RomTable(TableDef("Pedal Limits Disable", type = "1D", address = 0x10, scaling = onOff.name), onOff).readNames(rom))
    }

    @Test
    fun bytesTheDefinitionDoesNotNameShowAsHex() {
        val rom = ByteArray(0x20).also { it[0x10] = 0x40 }
        assertEquals(listOf("0x40"), RomTable(TableDef("X", type = "1D", address = 0x10, scaling = onOff.name), onOff).readNames(rom))
    }

    @Test
    fun aSwitchCantBeChangedByValueOrReadAsANumber() {
        val t = RomTable(TableDef("X", type = "1D", address = 0x10, scaling = onOff.name), onOff)
        assertTrue(runCatching { t.read(ByteArray(0x20)) }.isFailure)
        assertTrue(runCatching { t.change(doubleArrayOf(1.0)) }.isFailure)
    }

    @Test
    fun anOrdinaryScalingWithoutAFormulaIsStillRefused() {
        val broken = Scaling("raw", null, null, null, null, null, null, "uint8", null)
        assertTrue(runCatching { RomTable(TableDef("X", type = "1D", address = 0, scaling = "raw"), broken) }.isFailure)
    }

    @Test
    fun changeByNameSetsTheSwitchsByte() {
        val t = RomTable(TableDef("Pedal Limits Disable", type = "1D", address = 0x10, scaling = onOff.name), onOff)
        val rom = ByteArray(0x20)
        val on = t.changeByName("on")
        assertEquals(0x10, on.address)
        on.bytes.copyInto(rom, on.address)
        assertEquals(listOf("on"), t.readNames(rom))
        val off = t.changeByName("off")
        off.bytes.copyInto(rom, off.address)
        assertEquals(listOf("off"), t.readNames(rom))
    }

    @Test
    fun changeByNameRefusesAnUnknownValueOrAMultiElementSwitch() {
        val t = RomTable(TableDef("X", type = "1D", address = 0x10, scaling = onOff.name), onOff)
        assertTrue(runCatching { t.changeByName("sideways") }.isFailure)
        val multi = RomTable(TableDef("X", type = "1D", address = 0x10, elements = 2, scaling = onOff.name), onOff)
        assertTrue(runCatching { multi.changeByName("on") }.isFailure)
    }

    // subaru-dit-defs' "DTC enabled bN ..." scalings: one byte packs several codes' bits, so the blob
    // list spans every combination of the OTHER codes too. These should collapse to a clean bit flip.
    private val dtcB0 = Scaling(
        "DTC enabled b0 m45 f00", null, null, null, null, null, null, "bloblist", null,
        blobs = listOf(
            "enabled [01]" to "01", "disabled [00]" to "00",
            "enabled [05]" to "05", "disabled [04]" to "04",
            "enabled [41]" to "41", "disabled [40]" to "40",
        ),
    )
    private val dtcB2 = Scaling(
        "DTC enabled b2 m45 f00", null, null, null, null, null, null, "bloblist", null,
        blobs = listOf("enabled [04]" to "04", "disabled [00]" to "00"),
    )

    @Test
    fun dtcBitIsReadFromTheScalingsName() {
        val b0 = RomTable(TableDef("(P0335) Crankshaft Position Sensor A", type = "1D", address = 0x45, scaling = dtcB0.name), dtcB0)
        val b2 = RomTable(TableDef("(P0336) Crankshaft Position Sensor A Range", type = "1D", address = 0x45, scaling = dtcB2.name), dtcB2)
        assertEquals(0, b0.dtcBit)
        assertEquals(2, b2.dtcBit)
        assertEquals(null, RomTable(TableDef("Pedal Limits Disable", type = "1D", address = 0x10, scaling = onOff.name), onOff).dtcBit)
    }

    @Test
    fun changeBitTouchesOnlyItsOwnBitInASharedByte() {
        val b0 = RomTable(TableDef("(P0335)", type = "1D", address = 0x45, scaling = dtcB0.name), dtcB0)
        val b2 = RomTable(TableDef("(P0336)", type = "1D", address = 0x45, scaling = dtcB2.name), dtcB2)
        val rom = ByteArray(0x50).also { it[0x45] = 0x04 } // bit 2 (another code) already enabled

        val enableB0 = b0.changeBit(rom, 0, true)
        enableB0.bytes.copyInto(rom, enableB0.address)
        assertEquals(0x05, rom[0x45].toInt() and 0xFF) // bit 0 set, bit 2 untouched
        assertEquals(listOf("enabled [05]"), b0.readNames(rom))
        assertEquals(listOf("0x05"), b2.readNames(rom)) // bit 2 still set; dtcB2's blob list just doesn't name this combo

        val disableB2 = b2.changeBit(rom, 2, false)
        disableB2.bytes.copyInto(rom, disableB2.address)
        assertEquals(0x01, rom[0x45].toInt() and 0xFF) // bit 2 cleared, bit 0 (a different code) untouched
    }
}
