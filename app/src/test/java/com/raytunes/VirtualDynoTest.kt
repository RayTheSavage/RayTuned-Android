package com.raytunes

import com.raytunes.perf.DynoConfig
import com.raytunes.perf.DynoPresets
import com.raytunes.perf.DynoSample
import com.raytunes.perf.LivePullDetector
import com.raytunes.perf.VirtualDyno
import com.raytunes.vehicle.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.abs

class VirtualDynoTest {

    /**
     * Integrates a synthetic single-gear pull at [hz] Hz under a known wheel torque curve [wtqAtRpm],
     * using exact Newton's 2nd law with 4% drivetrain inertia, aerodynamic drag, and rolling resistance.
     */
    private fun simulatePull(
        config: DynoConfig,
        startRpm: Double,
        endRpm: Double,
        hz: Double = 100.0,
        tOffsetMs: Double = 0.0,
        throttlePct: Double? = 100.0,
        boostPsi: Double? = 18.5,
        wtqAtRpm: (Double) -> Double,
    ): List<DynoSample> {
        val preset = config.preset
        val gearRatio = config.gearRatio
        val mpsPerRpm = VirtualDyno.rpmToMph(1.0, gearRatio, preset.finalDrive, preset.tireDiameterIn) * 0.44704
        val massKg = config.totalWeightLbs * 0.45359237
        val mEff = massKg * 1.04
        val tempK = (config.ambientTempF - 32.0) * 5.0 / 9.0 + 273.15
        val rho = (config.baroInHg * 3386.389) / (287.058 * tempK)
        val aeroK = 0.5 * rho * preset.dragCoeff * (preset.frontalAreaSqFt * 0.09290304)
        val fRoll = 0.015 * massKg * 9.80665
        val cf = if (config.saeCorrection) VirtualDyno.saeFactor(config.ambientTempF, config.baroInHg) else 1.0

        fun accelAtSpeed(v: Double): Double {
            val rpm = v / mpsPerRpm
            val wtq = wtqAtRpm(rpm)
            val whpRaw = (wtq * rpm / 5252.0) / cf
            val fWheel = (whpRaw * 745.7) / v
            val fNet = fWheel - aeroK * v * v - fRoll
            return fNet / mEff
        }

        val dt = 1.0 / hz
        val out = ArrayList<DynoSample>()
        var t = 0.0
        var v = startRpm * mpsPerRpm
        while (v / mpsPerRpm <= endRpm && t < 30.0) {
            val rpm = v / mpsPerRpm
            out += DynoSample(
                tMs = tOffsetMs + t * 1000.0,
                rpm = rpm,
                throttlePct = throttlePct,
                boostPsi = boostPsi,
            )
            // RK4 step for exact ODE integration.
            val k1 = accelAtSpeed(v)
            val k2 = accelAtSpeed(v + 0.5 * dt * k1)
            val k3 = accelAtSpeed(v + 0.5 * dt * k2)
            val k4 = accelAtSpeed(v + dt * k3)
            v += (dt / 6.0) * (k1 + 2.0 * k2 + 2.0 * k3 + k4)
            t += dt
        }
        return out
    }

    @Test
    fun syntheticWrxThirdGearPullRecoversTorqueHpAnd5252Crossing() {
        val config = DynoConfig(
            presetId = "wrx_va",
            gear = 3,
            driverWeightLbs = 180.0,
            saeCorrection = true,
            ambientTempF = 77.0,
            baroInHg = 29.235,
            smoothing = 3,
        )
        assertEquals(3477.0, config.totalWeightLbs, 1e-6)

        val targetWtq = 300.0
        val expectedPeakWhp = targetWtq * 6500.0 / 5252.0 // ~371.29 whp
        val samples = simulatePull(config, startRpm = 2500.0, endRpm = 6500.0, hz = 100.0) { targetWtq }

        val result = VirtualDyno.compute(samples, config)
        assertNotNull("Expected valid dyno result", result)
        result!!

        // Verify peak WTQ within ±3% of 300 lb-ft.
        assertEquals("peakWtq=${result.peakWtq}", targetWtq, result.peakWtq, targetWtq * 0.03)
        // Verify peak WHP within ±3% of 300 * 6500 / 5252 (~371.3 whp).
        assertEquals("peakWhp=${result.peakWhp}", expectedPeakWhp, result.peakWhp, expectedPeakWhp * 0.03)

        // Verify WHP == WTQ at 5252 RPM (interpolated between 5200 and 5300 RPM grid points).
        val p5200 = result.points.firstOrNull { abs(it.rpm - 5200.0) < 1e-3 }
        val p5300 = result.points.firstOrNull { abs(it.rpm - 5300.0) < 1e-3 }
        assertNotNull("Grid should include 5200 RPM", p5200)
        assertNotNull("Grid should include 5300 RPM", p5300)
        val frac = (5252.0 - 5200.0) / 100.0
        val whpAt5252 = p5200!!.whp + (p5300!!.whp - p5200.whp) * frac
        val wtqAt5252 = p5200.wtq + (p5300.wtq - p5200.wtq) * frac
        assertEquals("WHP and WTQ must cross at 5252 RPM", wtqAt5252, whpAt5252, 0.5)

        // Every point satisfies WHP = WTQ * RPM / 5252.
        for (p in result.points) {
            assertEquals(p.wtq * p.rpm / 5252.0, p.whp, 1e-6)
        }
        assertEquals(3, result.gear)
        assertEquals("2015–2021 WRX (6MT)", result.vehicleLabel)
        assertEquals(18.5, result.peakBoostPsi ?: 0.0, 0.01)
    }

    @Test
    fun syntheticPullWithQuantizationNoiseRemainsAccurate() {
        val config = DynoConfig(presetId = "wrx_va", gear = 3, driverWeightLbs = 180.0, smoothing = 3)
        val clean = simulatePull(config, startRpm = 2500.0, endRpm = 6500.0, hz = 100.0) { 300.0 }
        // Add deterministic +/- 12 RPM sensor quantization noise.
        val noisy = clean.mapIndexed { idx, s ->
            val jitter = ((idx * 37) % 25 - 12).toDouble()
            s.copy(rpm = s.rpm + jitter)
        }
        val result = VirtualDyno.compute(noisy, config)
        assertNotNull(result)
        assertEquals(300.0, result!!.peakWtq, 300.0 * 0.03)
        val expectedPeakWhp = 300.0 * 6500.0 / 5252.0
        assertEquals(expectedPeakWhp, result.peakWhp, expectedPeakWhp * 0.03)
    }

    @Test
    fun saeCorrectionBehavesPhysically() {
        // Standard SAE J1349 dry conditions: 77°F (25°C) and 29.235 inHg -> ~1.000.
        val std = VirtualDyno.saeFactor(tempF = 77.0, baroInHg = 29.235)
        assertEquals(1.0, std, 0.001)

        // Hot / high-altitude air (less dense -> engine makes less raw power -> CF > 1.0).
        val hotHighAlt = VirtualDyno.saeFactor(tempF = 98.0, baroInHg = 26.5)
        assertTrue("Expected hot/low-baro SAE factor > 1.0, got $hotHighAlt", hotHighAlt > 1.08)

        // Cold / high-pressure sea-level air -> CF < 1.0.
        val coldDense = VirtualDyno.saeFactor(tempF = 40.0, baroInHg = 30.2)
        assertTrue("Expected cold/high-baro SAE factor < 1.0, got $coldDense", coldDense < 0.96)

        // Extreme values are clamped to safety bounds 0.85..1.20.
        assertEquals(1.20, VirtualDyno.saeFactor(tempF = 160.0, baroInHg = 20.0), 1e-6)
        assertEquals(0.85, VirtualDyno.saeFactor(tempF = -40.0, baroInHg = 35.0), 1e-6)
    }

    @Test
    fun livePullDetectorTransitionsCleanlyAndIgnoresCruise() {
        val detector = LivePullDetector()
        assertEquals(LivePullDetector.Phase.Idle, detector.phase)

        detector.arm()
        assertEquals(LivePullDetector.Phase.Armed, detector.phase)

        // 2 seconds of light cruise at 2600 RPM, 30% throttle -> stays Armed.
        var t = 0.0
        repeat(40) {
            val phase = detector.add(DynoSample(tMs = t, rpm = 2600.0 + it * 2.0, throttlePct = 30.0))
            assertEquals("Cruise should stay Armed", LivePullDetector.Phase.Armed, phase)
            t += 50.0
        }

        // Go WOT (95% throttle) -> immediately enters Pulling with pre-roll preserved.
        var phase = detector.add(DynoSample(tMs = t, rpm = 2700.0, throttlePct = 95.0))
        assertEquals(LivePullDetector.Phase.Pulling, phase)
        assertTrue("Pre-roll should be kept", detector.pullSamples.size > 1)
        t += 50.0

        // Pull from 2700 to 6300 RPM over 3 seconds at 100% throttle.
        for (i in 1..60) {
            phase = detector.add(DynoSample(tMs = t, rpm = 2700.0 + i * 60.0, throttlePct = 100.0))
            assertEquals(LivePullDetector.Phase.Pulling, phase)
            t += 50.0
        }

        // Lift off throttle (< 60%) -> Done.
        phase = detector.add(DynoSample(tMs = t, rpm = 6250.0, throttlePct = 15.0))
        assertEquals(LivePullDetector.Phase.Done, phase)
        assertTrue("Captured pull should end near peak RPM", detector.pullSamples.last().rpm >= 6200.0)

        // Test shift-based end (RPM drops >= 250 RPM while throttle stays high).
        detector.arm()
        detector.add(DynoSample(tMs = 10_000.0, rpm = 3000.0, throttlePct = 100.0))
        assertEquals(LivePullDetector.Phase.Pulling, detector.phase)
        detector.add(DynoSample(tMs = 10_500.0, rpm = 5000.0, throttlePct = 100.0))
        detector.add(DynoSample(tMs = 11_000.0, rpm = 6400.0, throttlePct = 100.0))
        phase = detector.add(DynoSample(tMs = 11_100.0, rpm = 6000.0, throttlePct = 95.0))
        assertEquals("Shift drop >= 250 RPM should end pull", LivePullDetector.Phase.Done, phase)
        assertEquals(6400.0, detector.pullSamples.last().rpm, 1e-6)
    }

    @Test
    fun livePullDetectorWorksWithoutThrottleChannel() {
        val detector = LivePullDetector()
        detector.arm()
        // Steady cruise at 2400 RPM (no throttle channel).
        var t = 0.0
        repeat(20) {
            assertEquals(LivePullDetector.Phase.Armed, detector.add(DynoSample(tMs = t, rpm = 2400.0)))
            t += 50.0
        }
        // Accelerate strongly from 2400 -> 5000 RPM without throttle channel.
        var enteredPulling = false
        for (i in 1..60) {
            val phase = detector.add(DynoSample(tMs = t, rpm = 2400.0 + i * 50.0))
            if (phase == LivePullDetector.Phase.Pulling) enteredPulling = true
            t += 50.0
        }
        assertTrue("Should auto-trigger without throttle when RPM climbs >=150 RPM in 0.4 s", enteredPulling)
        assertEquals(LivePullDetector.Phase.Done, detector.add(DynoSample(tMs = t, rpm = 4800.0)))
    }

    @Test
    fun extractPullFromCsvIsolatesCleanThirdGearPullFromMultiGearLog() {
        val config2nd = DynoConfig(presetId = "wrx_va", gear = 2, driverWeightLbs = 180.0, baroInHg = 29.235)
        val config3rd = DynoConfig(presetId = "wrx_va", gear = 3, driverWeightLbs = 180.0, baroInHg = 29.235)

        val rows = ArrayList<String>()
        rows += "Time (msec),Engine Speed (rpm),Throttle Position (%),Manifold Relative Pressure (psi),Barometric Pressure (kPa),Intake Air Temperature (C)"

        var tMs = 0.0
        fun addRow(rpm: Double, tps: Double, boost: Double) {
            rows += String.format(Locale.US, "%.0f,%.1f,%.1f,%.2f,99.0,25.0", tMs, rpm, tps, boost)
            tMs += 20.0 // 50 Hz
        }

        // 1. Light cruise (2 s at 2500 RPM, 25% throttle).
        repeat(100) { addRow(2500.0, 25.0, -6.0) }

        // 2. Short 2nd-gear pull (3000 -> 5800 RPM, 2800 RPM span, 100% throttle).
        val pull2 = simulatePull(config2nd, startRpm = 3000.0, endRpm = 5800.0, hz = 50.0, tOffsetMs = tMs) { 290.0 }
        for (s in pull2) {
            tMs = s.tMs
            rows += String.format(Locale.US, "%.0f,%.1f,100.0,17.0,99.0,25.0", s.tMs, s.rpm)
        }
        tMs += 20.0

        // 3. Shift to 3rd gear (throttle drops, RPM falls 5800 -> 2600) + brief cruise.
        for (r in listOf(5400.0, 4800.0, 4100.0, 3500.0, 3000.0, 2600.0)) {
            addRow(r, 10.0, -8.0)
        }
        repeat(30) { addRow(2600.0, 25.0, -5.0) }

        // 4. Clean 3rd-gear WOT pull (2600 -> 6500 RPM, 3900 RPM span, 300 lb-ft).
        val pull3StartMs = tMs
        val pull3 = simulatePull(config3rd, startRpm = 2600.0, endRpm = 6500.0, hz = 50.0, tOffsetMs = tMs) { 300.0 }
        for (s in pull3) {
            tMs = s.tMs
            rows += String.format(Locale.US, "%.0f,%.1f,100.0,19.2,99.0,25.0", s.tMs, s.rpm)
        }
        tMs += 20.0

        // 5. Lift & coast down after pull.
        for (r in listOf(6200.0, 5600.0, 4900.0, 4200.0)) {
            addRow(r, 5.0, -9.0)
        }

        val csv = rows.joinToString("\n")
        val extracted = VirtualDyno.extractPullFromCsv(csv)
        assertTrue("Expected extracted pull samples", extracted.size >= 50)

        // Must have extracted the 3rd-gear pull (starting at pull3StartMs), not the 2nd gear or shift!
        assertTrue(
            "Extracted pull should start at 3rd gear pull (${extracted.first().tMs} >= ${pull3StartMs - 1.0})",
            extracted.first().tMs >= pull3StartMs - 1.0,
        )
        assertTrue("Extracted start RPM near 2600", extracted.first().rpm in 2550.0..2700.0)
        assertTrue("Extracted end RPM near 6500", extracted.last().rpm in 6400.0..6550.0)
        // Verify unit conversions from C -> F and kPa -> inHg.
        assertEquals(77.0, extracted.first().iatF ?: 0.0, 0.1)
        assertEquals(99.0 * 0.2952998, extracted.first().baroInHg ?: 0.0, 0.05)

        // Running VirtualDyno.compute on the extracted pull recovers ~300 wtq cleanly.
        val result = VirtualDyno.compute(extracted, config3rd)
        assertNotNull(result)
        assertEquals(300.0, result!!.peakWtq, 300.0 * 0.03)
        assertEquals(19.2, result.peakBoostPsi ?: 0.0, 0.05)
    }

    @Test
    fun extractPullFromCsvSplitsFlatFootShiftAndSupportsThrottlelessLogs() {
        // Flat-foot shift: TPS stays 100% across shift from 6200 -> 3800 RPM, then pulls to 6500 RPM.
        val rows = ArrayList<String>()
        rows += "Time (sec),Engine Speed (rpm),Throttle Position (%)"
        var tS = 0.0
        // 2nd gear: 4000 -> 6200 (span 2200)
        for (i in 0..80) {
            rows += String.format(Locale.US, "%.3f,%.1f,100.0", tS, 4000.0 + i * 27.5)
            tS += 0.025
        }
        // Shift while TPS remains 100%: 5600, 4800, 3800
        for (rpm in listOf(5600.0, 4800.0, 3800.0)) {
            rows += String.format(Locale.US, "%.3f,%.1f,100.0", tS, rpm)
            tS += 0.025
        }
        // 3rd gear: 3800 -> 6500 (span 2700)
        val seg3StartMs = tS * 1000.0
        for (i in 1..150) {
            rows += String.format(Locale.US, "%.3f,%.1f,100.0", tS, 3800.0 + i * 18.0)
            tS += 0.025
        }
        val extracted = VirtualDyno.extractPullFromCsv(rows.joinToString("\n"))
        assertTrue(extracted.size >= 100)
        assertTrue("Should isolate post-shift pull cleanly", extracted.first().tMs >= seg3StartMs - 50.0)
        assertTrue("No falling shift RPM mixed in", extracted.first().rpm in 3750.0..3900.0)
        assertTrue("Reaches top of 3rd gear", extracted.last().rpm >= 6450.0)

        // Throttle-less CSV (Time + RPM only): cruise + rising pull + decel.
        val noTpsRows = ArrayList<String>()
        noTpsRows += "Time (msec),Engine Speed (rpm)"
        var ms = 0.0
        repeat(60) {
            noTpsRows += String.format(Locale.US, "%.0f,2500.0", ms)
            ms += 50.0
        }
        for (i in 1..100) {
            noTpsRows += String.format(Locale.US, "%.0f,%.1f", ms, 2500.0 + i * 40.0)
            ms += 50.0
        }
        for (rpm in listOf(6000.0, 5000.0, 4000.0)) {
            noTpsRows += String.format(Locale.US, "%.0f,%.1f", ms, rpm)
            ms += 50.0
        }
        val noTpsPull = VirtualDyno.extractPullFromCsv(noTpsRows.joinToString("\n"))
        assertTrue(noTpsPull.size >= 50)
        assertTrue("Pull span >= 3500 RPM", noTpsPull.last().rpm - noTpsPull.first().rpm >= 3500.0)
    }

    @Test
    fun invalidPullsReturnNullAndPlatformPresetsMapCorrectly() {
        val config = DynoConfig()

        // Too few samples.
        assertNull(VirtualDyno.compute(List(5) { DynoSample(it * 100.0, 2000.0 + it * 500.0) }, config))

        // Non-monotonic timestamps.
        val nonMono = List(30) { i ->
            val t = if (i == 15) 100.0 else i * 100.0
            DynoSample(t, 2000.0 + i * 150.0)
        }
        assertNull(VirtualDyno.compute(nonMono, config))

        // Too short duration (< 1.5 s).
        val shortDur = List(20) { i -> DynoSample(i * 50.0, 2000.0 + i * 200.0) }
        assertNull(VirtualDyno.compute(shortDur, config))

        // Too small RPM span (< 1200 RPM).
        val smallSpan = List(40) { i -> DynoSample(i * 100.0, 3000.0 + i * 20.0) }
        assertNull(VirtualDyno.compute(smallSpan, config))

        // Platform preset mapping.
        assertEquals("wrx_va", DynoPresets.forPlatform(Platform.WRX_VA).id)
        assertEquals("wrx_va", DynoPresets.forPlatform(Platform.WRX_VA_LATE).id)
        assertEquals("wrx_vb", DynoPresets.forPlatform(Platform.WRX_VB).id)
        assertEquals("sti_va", DynoPresets.forPlatform(Platform.WRX_STI_VA).id)
        assertEquals("wrx_va", DynoPresets.forPlatform(Platform.OTHER).id)
        assertEquals("wrx_va", DynoPresets.forPlatform(null).id)
        assertEquals("forester_xt_sj", DynoPresets.forPlatform(Platform.FORESTER_XT_SJ).id)
        assertEquals(6, DynoPresets.ALL.size)
    }

    @Test
    fun extractPullFromCsvParsesTrailingUnitsWithoutBaroOrEmbeddedKpaMisdetection() {
        val rows = ArrayList<String>()
        rows += "Time (msec),Engine Speed (rpm),Throttle Position (%),Boost (MAP − baro) (psi),Barometric pressure (kPa) (psia)"
        var tMs = 0.0
        for (i in 0..120) {
            rows += String.format(Locale.US, "%.0f,%.1f,100.0,18.50,14.40", tMs, 2600.0 + i * 30.0)
            tMs += 25.0
        }
        val extracted = VirtualDyno.extractPullFromCsv(rows.joinToString("\n"))
        assertTrue("Expected extracted pull", extracted.size >= 100)
        // "Boost (MAP − baro) (psi)" must be parsed as psi (18.5), NOT bar (18.5 * 14.50377 = 268.3).
        assertEquals(18.50, extracted.first().boostPsi ?: 0.0, 0.05)
        // "Barometric pressure (kPa) (psia)" must be parsed as psia (14.40 * 2.036021 = 29.32 inHg), NOT kPa (4.25 inHg).
        assertEquals(14.40 * 2.036021, extracted.first().baroInHg ?: 0.0, 0.05)
    }

    @Test
    fun extractPullFromCsvHandlesVbManifoldPressureAmbiguousLongSecondsAndBlankThrottle() {
        // Ambiguous "Time" header starting at 1200.0 s (rawTimeMax > 1000, medianDt = 0.025 < 1.0 -> seconds),
        // 2022+ VB WRX "Manifold Pressure (psia)" with baro, and a single blank throttle cell mid-pull.
        val rows = ArrayList<String>()
        rows += "Time,Engine Speed (rpm),Throttle Position (%),Manifold Pressure (psia),Barometric pressure (kPa) (psia)"
        var tS = 1200.0
        for (i in 0..120) {
            val tpsCell = if (i == 60) "" else "100.0"
            rows += String.format(Locale.US, "%.3f,%.1f,%s,32.50,14.50", tS, 2500.0 + i * 32.0, tpsCell)
            tS += 0.025
        }
        val extracted = VirtualDyno.extractPullFromCsv(rows.joinToString("\n"))
        // Pull must NOT be split in half by the single blank throttle cell at i == 60.
        assertTrue("Expected full unsplit pull (~121 samples), got ${extracted.size}", extracted.size >= 115)
        // Ambiguous seconds starting at 1200s must be scaled to ms (~3000 ms duration).
        assertEquals(3000.0, extracted.last().tMs - extracted.first().tMs, 50.0)
        // 32.50 psia - 14.50 psia = 18.0 psi gauge boost.
        assertEquals(18.0, extracted.first().boostPsi ?: 0.0, 0.05)
    }

    @Test
    fun extractsWrxDbwPullUsingAcceleratorPedalAndToleratesThrottlePlateDip() {
        // Real Subaru WRX behavior: Throttle Position (DBW plate) caps at ~76% and dips to 65%
        // mid-pull while Accelerator Pedal is 100%.
        val rows = ArrayList<String>()
        rows += "Time (msec),Engine Speed (rpm),Throttle Position (%),Accelerator Pedal (%),Manifold Relative Pressure (psi)"
        var tMs = 1000.0
        for (i in 0..140) {
            val tps = if (i in 50..54) 65.0 else 76.0
            rows += String.format(Locale.US, "%.0f,%.1f,%.1f,100.0,17.5", tMs, 2500.0 + i * 28.0, tps)
            tMs += 25.0
        }
        val extracted = VirtualDyno.extractPullFromCsv(rows.joinToString("\n"))
        assertTrue("Expected full WRX DBW pull, got ${extracted.size}", extracted.size >= 130)
        val result = VirtualDyno.compute(extracted, DynoConfig())
        assertNotNull("Expected valid DynoResult from WRX DBW pull", result)

        // Even with ONLY Throttle Position (no Accelerator Pedal column), 74% with brief 65% dip works.
        val tpsOnly = ArrayList<String>()
        tpsOnly += "Time (msec),Engine Speed (rpm),Throttle Position (%)"
        tMs = 5000.0
        for (i in 0..140) {
            val tps = if (i in 60..64) 65.0 else 74.0
            tpsOnly += String.format(Locale.US, "%.0f,%.1f,%.1f", tMs, 2600.0 + i * 28.0, tps)
            tMs += 25.0
        }
        val extractedTpsOnly = VirtualDyno.extractPullFromCsv(tpsOnly.joinToString("\n"))
        assertTrue("Expected full pull from 74% DBW throttle plate, got ${extractedTpsOnly.size}", extractedTpsOnly.size >= 130)
        assertNotNull(VirtualDyno.compute(extractedTpsOnly, DynoConfig()))
    }

    @Test
    fun bluetoothCoalescedTimestampsAndEcuStaircaseProduceConsistentPower() {
        val config = DynoConfig(
            presetId = "wrx_va",
            gear = 3,
            driverWeightLbs = 180.0,
            saeCorrection = true,
            ambientTempF = 77.0,
            baroInHg = 29.235,
            smoothing = 3,
        )
        val targetWtq = 300.0
        val expectedPeakWhp = targetWtq * 6500.0 / 5252.0 // ~371.3 whp
        val clean = simulatePull(config, startRpm = 2500.0, endRpm = 6500.0, hz = 100.0) { targetWtq }

        // Simulate real Bluetooth + Subaru 0x2A behavior:
        // - ECU RAM only refreshes RPM every 40 ms (4-frame staircase).
        // - Bluetooth delivers 4-frame bursts clustered within 6 ms (2 ms apart), then a 34 ms gap.
        val btStaircase = clean.mapIndexed { idx, s ->
            val group = idx / 4
            val offsetInGroup = idx % 4
            val stairRpm = clean[group * 4].rpm
            val coalescedMs = group * 40.0 + offsetInGroup * 2.0
            s.copy(tMs = coalescedMs, rpm = stairRpm)
        }

        val result = VirtualDyno.compute(btStaircase, config)
        assertNotNull("Expected valid DynoResult from BT-coalesced staircase pull", result)
        result!!
        assertEquals("peakWtq=${result.peakWtq}", targetWtq, result.peakWtq, targetWtq * 0.05)
        assertEquals("peakWhp=${result.peakWhp}", expectedPeakWhp, result.peakWhp, expectedPeakWhp * 0.05)
    }

    @Test
    fun extractPullFromCsvPrefersLongerHigherGearPullAndRejectsNeutralRev() {
        val config2nd = DynoConfig(presetId = "wrx_va", gear = 2, driverWeightLbs = 180.0, baroInHg = 29.235)
        val config3rd = DynoConfig(presetId = "wrx_va", gear = 3, driverWeightLbs = 180.0, baroInHg = 29.235)

        val rows = ArrayList<String>()
        rows += "Time (msec),Engine Speed (rpm),Throttle Position (%)"
        var tMs = 0.0

        // 1. Neutral / 1st-gear blast: 2000 -> 6400 RPM in 2.0 s (2200 RPM/s > MAX_DYNO_RPM_PER_SEC).
        for (i in 0..80) {
            rows += String.format(Locale.US, "%.0f,%.1f,100.0", tMs, 2000.0 + i * 55.0)
            tMs += 25.0
        }
        repeat(20) { rows += String.format(Locale.US, "%.0f,2500.0,10.0", tMs); tMs += 25.0 }

        // 2. 2nd-gear pull with WIDER RPM span (2300 -> 6600 = 4300 RPM span) but shorter duration (~3.3 s).
        val pull2 = simulatePull(config2nd, startRpm = 2300.0, endRpm = 6600.0, hz = 50.0, tOffsetMs = tMs) { 295.0 }
        for (s in pull2) {
            tMs = s.tMs
            rows += String.format(Locale.US, "%.0f,%.1f,100.0", s.tMs, s.rpm)
        }
        tMs += 20.0
        repeat(20) { rows += String.format(Locale.US, "%.0f,2800.0,15.0", tMs); tMs += 25.0 }

        // 3. 3rd-gear pull with slightly NARROWER RPM span (2800 -> 6400 = 3600 RPM) but LONGER duration (~5.6 s).
        val pull3StartMs = tMs
        val pull3 = simulatePull(config3rd, startRpm = 2800.0, endRpm = 6400.0, hz = 50.0, tOffsetMs = tMs) { 300.0 }
        for (s in pull3) {
            tMs = s.tMs
            rows += String.format(Locale.US, "%.0f,%.1f,100.0", s.tMs, s.rpm)
        }

        val csv = rows.joinToString("\n")
        val extracted = VirtualDyno.extractPullFromCsv(csv)
        assertTrue("Expected extracted pull", extracted.size >= 100)
        assertTrue(
            "Should pick longer 3rd-gear pull (${extracted.first().tMs} >= ${pull3StartMs - 1.0}) over wider-span 2nd-gear pull",
            extracted.first().tMs >= pull3StartMs - 1.0,
        )

        // Streaming Reader overload must produce identical results.
        val streamed = VirtualDyno.extractPullFromCsv(java.io.StringReader(csv))
        assertEquals(extracted.size, streamed.size)
        assertEquals(extracted.first().tMs, streamed.first().tMs, 1e-6)
        assertEquals(extracted.last().rpm, streamed.last().rpm, 1e-6)
        assertEquals(VirtualDyno.diagnoseCsv(csv), VirtualDyno.diagnoseCsv(java.io.StringReader(csv)))
    }

    @Test
    fun detectGearIdentifiesSecondGearPullFromVehicleSpeedAndPrevents500HpMismatch() {
        val preset = DynoPresets.WRX_VA
        val config2nd = DynoConfig(presetId = "wrx_va", gear = 2, driverWeightLbs = 180.0, baroInHg = 29.235)
        val config3rd = DynoConfig(presetId = "wrx_va", gear = 3, driverWeightLbs = 180.0, baroInHg = 29.235)
        val targetWtq = 260.0

        // Simulate a real 2nd-gear pull and write it to CSV with Vehicle Speed (km/h) just like SUBUDS J13.
        val pull2 = simulatePull(config2nd, startRpm = 2500.0, endRpm = 6500.0, hz = 50.0) { targetWtq }
        val rows = ArrayList<String>()
        rows += "Time (msec),Engine Speed (rpm),Throttle Position (%),Vehicle Speed (km/h)"
        for (s in pull2) {
            val mph = VirtualDyno.rpmToMph(s.rpm, config2nd.gearRatio, preset.finalDrive, preset.tireDiameterIn)
            val kph = mph / 0.62137119
            rows += String.format(Locale.US, "%.0f,%.1f,100.0,%.2f", s.tMs, s.rpm, kph)
        }

        val extracted = VirtualDyno.extractPullFromCsv(rows.joinToString("\n"))
        assertTrue(extracted.size >= 50)
        // Auto-detect must identify 2nd gear (not default 3rd gear!).
        val detected = VirtualDyno.detectGear(extracted, preset)
        assertEquals(2, detected)

        // With auto-detected 2nd gear, WTQ stays right at ~260 lb-ft instead of 3.39x (~880 lb-ft).
        val result = VirtualDyno.compute(extracted, config3rd.copy(gear = detected!!))
        assertNotNull(result)
        assertEquals(targetWtq, result!!.peakWtq, targetWtq * 0.04)
    }
}
