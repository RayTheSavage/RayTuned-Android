package com.raytunes

import com.raytunes.params.ParamSource
import com.raytunes.protocol.FlexFuel
import com.raytunes.protocol.FlexFuelParams
import com.raytunes.protocol.LaunchRpmMaps
import com.raytunes.protocol.SubUds
import com.raytunes.protocol.SubUdsPeriodicPlan
import com.raytunes.sim.LaunchControlMode
import com.raytunes.sim.SimulatedEcu
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [FlexFuel], [FlexFuelParams], 100 Hz [SubUdsPeriodicPlan] slot priority,
 * and coexistence with Kind B [LaunchRpmMaps] against all Section 9 emulator cases.
 */
class FlexFuelTest {

    @Test
    fun `all FF returns null from detect and adds no channels`() = runBlocking {
        val ecu = SimulatedEcu(flexFuelSupported = false)
        assertNull(FlexFuel.detect(engineRunning = true) { ecu.handle(it) })
        assertNull(FlexFuel.detect(engineRunning = false) { ecu.handle(it) })
        val raw = FlexFuel.read { ecu.handle(it) }
        assertNotNull(raw)
        assertTrue(raw!!.allFf)
        assertEquals("FF FF FF FF FF FF", raw.rawHex())
    }

    @Test
    fun `matches every Section 9 emulator truth-table row`() = runBlocking {
        val ecu = SimulatedEcu(flexFuelSupported = true)

        suspend fun load(vararg bytes: Int): FlexFuel.Reading {
            for (i in 0..5) ecu.flexFuelBytes[i] = bytes[i]
            val r = FlexFuel.detect(engineRunning = true) { ecu.handle(it) }
            assertNotNull("Expected supported reading", r)
            return r!!
        }

        // CAN box set up, nothing heard yet: 0A 00 00 00 64 00 -> 10%, waiting (not live).
        val waiting = load(0x0A, 0x00, 0x00, 0x00, 0x64, 0x00)
        assertEquals(10, waiting.ethanolPct)
        assertEquals(0, waiting.status)
        assertFalse("Status 0 must never be shown as live", waiting.isLiveContent)
        assertEquals("Waiting for the sensor", waiting.statusLabel())
        assertNull(waiting.warningMessage())

        // 2.50 V for 0.2 s: 0A 00 00 80 64 00 -> 10%, waiting, 2.50 V.
        val waitVolts = load(0x0A, 0x00, 0x00, 0x80, 0x64, 0x00)
        assertFalse(waitVolts.isLiveContent)
        assertEquals(2.50, waitVolts.volts, 0.01)

        // 0% ethanol: 00 01 00 19 60 00 -> 0%, good, your map, 0.49 V, fuel -4%.
        val e0 = load(0x00, 0x01, 0x00, 0x19, 0x60, 0x00)
        assertEquals(0, e0.ethanolPct)
        assertTrue(e0.isLiveContent)
        assertEquals("Your map", e0.mapLabel())
        assertEquals(0.49, e0.volts, 0.01)
        assertEquals(-4, e0.fuelCorrectionPct)

        // 20%: 14 01 31 42 68 00 -> 20%, good, 49% mix, 1.29 V, fuel +4%.
        val e20 = load(0x14, 0x01, 0x31, 0x42, 0x68, 0x00)
        assertEquals(20, e20.ethanolPct)
        assertTrue(e20.isLiveContent)
        assertEquals("Mixing in the ethanol map, 49%", e20.mapLabel())
        assertEquals(1.29, e20.volts, 0.01)
        assertEquals(4, e20.fuelCorrectionPct)

        // 26%: 1A 01 4E 4E 6B 00 -> 26%, good, 78% mix, 1.52 V, fuel +7%.
        val e26 = load(0x1A, 0x01, 0x4E, 0x4E, 0x6B, 0x00)
        assertEquals(26, e26.ethanolPct)
        assertEquals("Mixing in the ethanol map, 78%", e26.mapLabel())
        assertEquals(1.52, e26.volts, 0.02)
        assertEquals(7, e26.fuelCorrectionPct)

        // 30%: 1E 01 63 57 6D 00 -> 30%, good, ethanol map (99% rounding), 1.70 V, fuel +9%.
        val e30 = load(0x1E, 0x01, 0x63, 0x57, 0x6D, 0x00)
        assertEquals(30, e30.ethanolPct)
        assertEquals("Ethanol map", e30.mapLabel())
        assertEquals(1.70, e30.volts, 0.01)
        assertEquals(9, e30.fuelCorrectionPct)

        // 50% over 35% limit: 32 03 00 80 76 00 -> 50%, over limit, your map, 2.50 V, fuel +18%.
        val over = load(0x32, 0x03, 0x00, 0x80, 0x76, 0x00)
        assertEquals(50, over.ethanolPct)
        assertTrue(over.isLiveContent)
        assertEquals("Your map", over.mapLabel())
        assertEquals(18, over.fuelCorrectionPct)
        assertTrue(over.warningMessage()!!.contains("More ethanol than this tune allows"))

        // Wire breaks at 30%: 1E 02 00 FE 6D 00 -> 30%, lost (not live!), 4.96 V, fuel +9%.
        val lost = load(0x1E, 0x02, 0x00, 0xFE, 0x6D, 0x00)
        assertEquals(30, lost.ethanolPct)
        assertFalse("Status 2 must never be shown as live", lost.isLiveContent)
        assertEquals(4.96, lost.volts, 0.01)
        assertTrue(lost.warningMessage()!!.contains("Ethanol sensor lost"))

        // CAN box 28%: 1C 01 59 00 6C 03 -> 28%, good, 89% mix, 0 V, fuel +8%, slot 3.
        val canGood = load(0x1C, 0x01, 0x59, 0x00, 0x6C, 0x03)
        assertEquals(28, canGood.ethanolPct)
        assertEquals("Mixing in the ethanol map, 89%", canGood.mapLabel())
        assertEquals(0.0, canGood.volts, 1e-6)
        assertEquals(8, canGood.fuelCorrectionPct)
        assertEquals(3, canGood.canSlot)

        // CAN box fault ramping down: 1C 02 2C 00 6C 03 -> 28%, lost, 44% mix, fuel +8%, slot 3.
        val canFault = load(0x1C, 0x02, 0x2C, 0x00, 0x6C, 0x03)
        assertFalse(canFault.isLiveContent)
        assertEquals("Mixing in the ethanol map, 44%", canFault.mapLabel())
        assertEquals(3, canFault.canSlot)
    }

    @Test
    fun `flex fuel channels never steal 100 Hz 0x2A slots from RPM, boost, or knock`() {
        val fastNeeds = listOf(
            SubUds.Need("subuds_J01", 0xFFF80100L, 2), // RPM
            SubUds.Need("subuds_J08", 0xFFF80200L, 2), // Boost
            SubUds.Need("subuds_L04", 0xFFF80300L, 2), // FBKC
            SubUds.Need("subuds_J04", 0xFFF80400L, 2), // Timing
            SubUds.Need("subuds_J15", 0xFFF80500L, 2), // Throttle
        )
        val flexNeeds = FlexFuelParams.all.map { p ->
            val src = p.source as ParamSource.SubUds
            SubUds.Need(p.id, src.address, src.length)
        }

        val plan = SubUdsPeriodicPlan.build(fastNeeds + flexNeeds, maxPdids = SubUdsPeriodicPlan.MAX_PDIDS)
        val fastKeys = plan.keysByPdid.flatten().toSet()
        val overflowKeys = plan.overflowNeeds.map { it.key }.toSet()

        assertTrue("RPM must keep 100 Hz slot", "subuds_J01" in fastKeys)
        assertTrue("Boost must keep 100 Hz slot", "subuds_J08" in fastKeys)
        assertTrue("FBKC must keep 100 Hz slot", "subuds_L04" in fastKeys)
        assertTrue("Timing must keep 100 Hz slot", "subuds_J04" in fastKeys)
        assertTrue("Throttle must keep 100 Hz slot", "subuds_J15" in fastKeys)
        for (p in FlexFuelParams.all) {
            assertFalse("${p.id} must NOT contain 'Fuel Correction' (conflicts with STFT in LogCheck/MafAssist)", p.name.contains("Fuel Correction", ignoreCase = true))
            assertFalse("${p.id} must NOT take a 100 Hz slot", p.id in fastKeys)
            assertTrue("${p.id} must be in F300 overflow plan", p.id in overflowKeys)
        }
    }

    @Test
    fun `coexists with Kind B 3-map launch control and refuses writes to 330-335`() = runBlocking {
        // With flex fuel on a 2019-2021 WRX, map 4 becomes the ethanol map, so 337 reports 3 maps.
        val ecu = SimulatedEcu(
            launchMode = LaunchControlMode.PER_MAP,
            launchMapCount = 3,
            activeLaunchMap = 2,
            flexFuelSupported = true,
        )

        val lc = LaunchRpmMaps(request = { ecu.handle(it) }, pauseMs = {}).read()
        assertTrue(lc.supported)
        assertEquals(3, lc.maps)
        assertEquals(3, lc.each.size)
        assertEquals(2, lc.map)

        val ff = FlexFuel.detect(engineRunning = true) { ecu.handle(it) }
        assertNotNull(ff)
        assertEquals(20, ff!!.ethanolPct)

        // Any 0xB8 write attempt to flex addresses 330..335 is refused by the ECU.
        for (low in 0x30..0x35) {
            val resp = ecu.handle(byteArrayOf(0xB8.toByte(), 0x00, 0x03, low.toByte(), 0x10))
            assertEquals(0x7F, resp[0].toInt() and 0xFF)
            assertEquals(0xB8, resp[1].toInt() and 0xFF)
        }
    }

    @Test
    fun `BRZ flex fuel decodes example 63 1A 01 50 4E 6B 00 and simulator without it returns null`() = runBlocking {
        val ecuWith = SimulatedEcu(
            launchMode = LaunchControlMode.BRZ_NONE,
            brzFlexFuelSupported = true,
        )
        // Example from spec: 63 1A 01 50 4E 6B 00 -> 26%, good, 80% mix, 1.52 V, +7% fuel, no CAN box
        intArrayOf(0x1A, 0x01, 0x50, 0x4E, 0x6B, 0x00).copyInto(ecuWith.flexFuelBytes)
        val r = FlexFuel.detectForPlatform(
            platform = com.raytunes.vehicle.Platform.BRZ_GEN1,
            calId = "ZA1JV00C",
            engineRunning = true,
        ) { ecuWith.handle(it) }
        assertNotNull(r)
        assertEquals(26, r!!.ethanolPct)
        assertEquals(FlexFuel.STATUS_GOOD, r.status)
        assertEquals(80, r.mixPct)
        assertEquals(1.5234375, r.volts, 0.01)
        assertEquals(7, r.fuelCorrectionPct)
        assertEquals(0, r.canSlot)

        // Without flex fuel (7F 23 33) -> null
        val ecuWithout = SimulatedEcu(
            launchMode = LaunchControlMode.BRZ_NONE,
            brzFlexFuelSupported = false,
        )
        assertNull(
            FlexFuel.detectForPlatform(
                platform = com.raytunes.vehicle.Platform.BRZ_GEN1,
                calId = "ZA1JV00C",
                engineRunning = true,
            ) { ecuWithout.handle(it) },
        )
    }

    @Test
    fun `unlocked BRZ without flex fuel returning 63 FF FF FF FF hides flex fuel`() = runBlocking {
        val ecu = SimulatedEcu(
            launchMode = LaunchControlMode.BRZ_NONE,
            brzFlexFuelSupported = false,
            brzUnlockedWithoutOption = true,
        )
        assertNull(FlexFuel.detectBrz(engineRunning = true) { ecu.handle(it) })
    }

    @Test
    fun `turbo car never gets 0x23 and BRZ never gets 0xA8`() = runBlocking {
        val turboSids = mutableListOf<Int>()
        FlexFuel.detectForPlatform(
            platform = com.raytunes.vehicle.Platform.WRX_VA_LATE,
            calId = "LF9G002T",
            engineRunning = true,
        ) { req ->
            turboSids += req[0].toInt() and 0xFF
            byteArrayOf(0xE8.toByte(), 0xFF.toByte())
        }
        assertTrue(turboSids.isNotEmpty())
        assertTrue("Turbo car must only receive 0xA8, saw $turboSids", turboSids.all { it == 0xA8 })

        val brzSids = mutableListOf<Int>()
        FlexFuel.detectForPlatform(
            platform = com.raytunes.vehicle.Platform.BRZ_GEN1,
            calId = "ZA1JV00C",
            engineRunning = true,
        ) { req ->
            brzSids += req[0].toInt() and 0xFF
            byteArrayOf(0x7F, 0x23, 0x33)
        }
        assertTrue(brzSids.isNotEmpty())
        assertTrue("BRZ must only receive 0x23, saw $brzSids", brzSids.all { it == 0x23 })
    }

    @Test
    fun `BRZ magic retries once on lost answer and gives up after two`() = runBlocking {
        var calls = 0
        val r = FlexFuel.detectBrz(engineRunning = true) { req ->
            calls++
            if (calls == 1) throw RuntimeException("timeout")
            if (req[4].toInt() == 0xE0.toByte().toInt()) {
                byteArrayOf(0x63, 0x3C, 0xA5.toByte(), 0xC3.toByte(), 0x5A)
            } else {
                byteArrayOf(0x63, 0x1A, 0x01, 0x50, 0x4E, 0x6B, 0x00)
            }
        }
        assertNotNull("One lost answer should retry and succeed", r)
        assertEquals(26, r!!.ethanolPct)

        var fails = 0
        val r2 = FlexFuel.detectBrz(engineRunning = true) {
            fails++
            throw RuntimeException("timeout")
        }
        assertNull("Two lost answers must return null", r2)
        assertEquals(2, fails)
    }

    @Test
    fun `BRZ FlexFuelParams uses FFF8FFB6 base with same channel IDs and coexists with Kind C launch control`() = runBlocking {
        val turbo = FlexFuelParams.forPlatform(isBrz = false)
        val brz = FlexFuelParams.forPlatform(isBrz = true)
        assertEquals(turbo.map { it.id }, brz.map { it.id })
        assertEquals(0xFFF95048L, (turbo.first().source as ParamSource.SubUds).address)
        assertEquals(0xFFF8FFB6L, (brz.first().source as ParamSource.SubUds).address)
        assertEquals(0xFFF8FFBBL, (brz.last().source as ParamSource.SubUds).address)

        val ecu = SimulatedEcu(
            launchMode = LaunchControlMode.BRZ_PER_MAP,
            launchMapCount = 3,
            activeLaunchMap = 2,
            brzFlexFuelSupported = true,
        )
        val lc = com.raytunes.protocol.LaunchRpmBrz(request = { ecu.handle(it) }).read()
        assertNotNull("BRZ Kind C launch control must still work with flex fuel", lc)
        assertEquals(3, lc!!.state.maps)
        assertEquals(2, lc.state.map)

        val ff = FlexFuel.detectBrz(engineRunning = true) { ecu.handle(it) }
        assertNotNull("BRZ flex fuel must coexist with Kind C launch control", ff)
        assertEquals(20, ff!!.ethanolPct)
    }
}
