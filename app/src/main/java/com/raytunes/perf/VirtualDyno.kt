package com.raytunes.perf

import com.raytunes.vehicle.Platform
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Factory vehicle physical parameters used by [VirtualDyno]. */
data class DynoVehiclePreset(
    val id: String,
    val label: String,
    val curbWeightLbs: Double,
    val dragCoeff: Double,
    val frontalAreaSqFt: Double,
    val finalDrive: Double,
    val tireDiameterIn: Double,
    val gearRatios: Map<Int, Double>,
    val defaultGear: Int = 3,
    val allGearRatios: Map<Int, Double> = gearRatios,
)

/** Built-in Subaru / 86 vehicle presets for virtual dyno calculations. */
object DynoPresets {
    val WRX_VA = DynoVehiclePreset(
        id = "wrx_va",
        label = "2015–2021 WRX (6MT)",
        curbWeightLbs = 3297.0,
        dragCoeff = 0.33,
        frontalAreaSqFt = 23.5,
        finalDrive = 4.111,
        tireDiameterIn = 25.72, // 245/40R18
        gearRatios = mapOf(2 to 1.947, 3 to 1.296, 4 to 0.972),
        defaultGear = 3,
        allGearRatios = mapOf(1 to 3.454, 2 to 1.947, 3 to 1.296, 4 to 0.972, 5 to 0.780, 6 to 0.666),
    )

    val WRX_VB = DynoVehiclePreset(
        id = "wrx_vb",
        label = "2022+ WRX (6MT)",
        curbWeightLbs = 3329.0,
        dragCoeff = 0.34,
        frontalAreaSqFt = 24.1,
        finalDrive = 4.111,
        tireDiameterIn = 25.72, // 245/40R18
        gearRatios = mapOf(2 to 1.947, 3 to 1.296, 4 to 0.972),
        defaultGear = 3,
        allGearRatios = mapOf(1 to 3.454, 2 to 1.947, 3 to 1.296, 4 to 0.972, 5 to 0.780, 6 to 0.666),
    )

    val STI_VA = DynoVehiclePreset(
        id = "sti_va",
        label = "2015–2021 WRX STI (6MT)",
        curbWeightLbs = 3450.0,
        dragCoeff = 0.36,
        frontalAreaSqFt = 23.8,
        finalDrive = 3.900,
        tireDiameterIn = 25.75, // 245/35R19
        gearRatios = mapOf(2 to 2.375, 3 to 1.761, 4 to 1.346),
        defaultGear = 3,
        allGearRatios = mapOf(1 to 3.636, 2 to 2.375, 3 to 1.761, 4 to 1.346, 5 to 0.971, 6 to 0.756),
    )

    val BRZ_GEN1 = DynoVehiclePreset(
        id = "brz_gen1",
        label = "2013–2020 BRZ / 86 / FR-S (6MT)",
        curbWeightLbs = 2789.0,
        dragCoeff = 0.27,
        frontalAreaSqFt = 21.2,
        finalDrive = 4.100,
        tireDiameterIn = 24.62, // 215/45R17
        gearRatios = mapOf(2 to 2.160, 3 to 1.541, 4 to 1.213),
        defaultGear = 3,
        allGearRatios = mapOf(1 to 3.626, 2 to 2.160, 3 to 1.541, 4 to 1.213, 5 to 1.000, 6 to 0.767),
    )

    val BRZ_GEN2 = DynoVehiclePreset(
        id = "brz_gen2",
        label = "2022+ BRZ / GR86 (6MT)",
        curbWeightLbs = 2815.0,
        dragCoeff = 0.29,
        frontalAreaSqFt = 21.5,
        finalDrive = 4.100,
        tireDiameterIn = 24.77, // 215/40R18
        gearRatios = mapOf(2 to 2.160, 3 to 1.541, 4 to 1.213),
        defaultGear = 3,
        allGearRatios = mapOf(1 to 3.626, 2 to 2.160, 3 to 1.541, 4 to 1.213, 5 to 1.000, 6 to 0.767),
    )

    val FORESTER_XT_SJ = DynoVehiclePreset(
        id = "forester_xt_sj",
        label = "2014–2018 Forester XT (FA20DIT)",
        curbWeightLbs = 3651.0,
        dragCoeff = 0.35,
        frontalAreaSqFt = 26.8,
        finalDrive = 4.111,
        tireDiameterIn = 26.65, // 225/55R18
        gearRatios = mapOf(2 to 1.850, 3 to 1.320, 4 to 1.000),
        defaultGear = 3,
        allGearRatios = mapOf(1 to 3.100, 2 to 1.850, 3 to 1.320, 4 to 1.000, 5 to 0.790, 6 to 0.630),
    )

    val ALL: List<DynoVehiclePreset> = listOf(WRX_VA, WRX_VB, STI_VA, FORESTER_XT_SJ, BRZ_GEN1, BRZ_GEN2)

    private val byIdMap = ALL.associateBy { it.id }

    fun byId(id: String): DynoVehiclePreset = byIdMap[id] ?: WRX_VA

    fun forPlatform(platform: Platform?): DynoVehiclePreset = when (platform) {
        Platform.WRX_VA, Platform.WRX_VA_LATE, Platform.LEVORG_VM -> WRX_VA
        Platform.FORESTER_XT_SJ -> FORESTER_XT_SJ
        Platform.WRX_VB -> WRX_VB
        Platform.WRX_STI_VA -> STI_VA
        Platform.BRZ_GEN1 -> BRZ_GEN1
        Platform.BRZ_GEN2 -> BRZ_GEN2
        else -> WRX_VA
    }
}

/** Configuration for a virtual dyno pull calculation. */
data class DynoConfig(
    val presetId: String = "wrx_va",
    val gear: Int = 3,
    val driverWeightLbs: Double = 180.0,
    val saeCorrection: Boolean = true,
    val ambientTempF: Double = 77.0,
    val baroInHg: Double = 29.23,
    val smoothing: Int = 3,
) {
    val preset: DynoVehiclePreset get() = DynoPresets.byId(presetId)
    val totalWeightLbs: Double get() = preset.curbWeightLbs + driverWeightLbs
    val gearRatio: Double
        get() = preset.allGearRatios[gear]
            ?: preset.gearRatios[gear]
            ?: preset.gearRatios[preset.defaultGear]
            ?: preset.gearRatios.values.first()
}

/** Single time-stamped engine/telemetry reading fed to [VirtualDyno] or [LivePullDetector]. */
data class DynoSample(
    val tMs: Double,
    val rpm: Double,
    val throttlePct: Double? = null,
    val boostPsi: Double? = null,
    val iatF: Double? = null,
    val baroInHg: Double? = null,
    val speedMph: Double? = null,
)

/** One resampled point on the output dyno curve (100-RPM grid). */
data class DynoPoint(
    val rpm: Double,
    val whp: Double,
    val wtq: Double,
    val boostPsi: Double? = null,
)

/** Completed virtual dyno pull curve and peak summary. */
data class DynoResult(
    val points: List<DynoPoint>,
    val peakWhp: Double,
    val peakWhpRpm: Double,
    val peakWtq: Double,
    val peakWtqRpm: Double,
    val peakBoostPsi: Double?,
    val minRpm: Double,
    val maxRpm: Double,
    val durationS: Double,
    val avgRateHz: Double,
    val saeFactor: Double,
    val gear: Int,
    val vehicleLabel: String,
    val totalWeightLbs: Double,
)

/**
 * Pure-Kotlin physics engine for RayTuned's Virtual Dyno.
 *
 * Computes wheel horsepower (WHP) and wheel torque (WTQ) from RPM vs. time during a single-gear
 * wide-open-throttle (WOT) pull using vehicle mass, rotational inertia, aerodynamic drag, rolling
 * resistance, and SAE J1349 atmospheric correction.
 */
object VirtualDyno {
    private const val LBS_TO_KG = 0.45359237
    private const val MPH_TO_MPS = 0.44704
    private const val SQFT_TO_SQM = 0.09290304
    private const val GRAVITY = 9.80665
    private const val WATTS_PER_HP = 745.7
    private const val INHG_TO_PA = 3386.389
    private const val R_DRY_AIR = 287.058
    private const val ROTATIONAL_INERTIA_FACTOR = 1.04
    private const val ROLLING_RESISTANCE_COEFF = 0.015

    private const val MIN_SAMPLES = 10
    private const val MIN_DURATION_S = 1.5
    private const val MIN_RPM_SPAN = 1200.0
    private const val PREFERRED_RPM_SPAN = 1500.0
    private const val MAX_DYNO_RPM_PER_SEC = 1800.0

    /**
     * SAE J1349 dry atmospheric correction factor.
     * Standard conditions: 77°F (25°C) and 29.235 inHg dry barometric pressure -> 1.000.
     * Clamped to `0.85..1.20` to guard against bad sensor readings.
     */
    fun saeFactor(tempF: Double, baroInHg: Double): Double {
        val tempC = (tempF - 32.0) * 5.0 / 9.0
        val tempK = (tempC + 273.15).coerceAtLeast(180.0)
        val baro = baroInHg.coerceAtLeast(15.0)
        val cf = 1.176 * (29.235 / baro) * sqrt(tempK / 298.15) - 0.176
        return cf.coerceIn(0.85, 1.20)
    }

    /** Converts engine speed to vehicle speed (mph) for a given gear, final drive, and tire size. */
    fun rpmToMph(
        rpm: Double,
        gearRatio: Double,
        finalDrive: Double,
        tireDiameterIn: Double,
    ): Double {
        if (gearRatio <= 0.0 || finalDrive <= 0.0 || tireDiameterIn <= 0.0) return 0.0
        // Wheel rev/min * (PI * tireDiameterIn) in/rev * 60 min/hr / (12 * 5280) in/mi
        return rpm * PI * tireDiameterIn / (gearRatio * finalDrive * 1056.0)
    }

    /**
     * Auto-detects the transmission gear (1..6) directly from logged/live RPM + Vehicle Speed (mph).
     * Eliminates the massive (ratio1/ratio2)^3 HP errors (e.g. 2nd gear scored as 3rd = 3.39x = 600+ HP)
     * whenever Vehicle Speed is present in the log or live telemetry. Returns null if speed isn't
     * available or doesn't cleanly match any gear within ±12%.
     */
    fun detectGear(samples: List<DynoSample>, preset: DynoVehiclePreset): Int? {
        if (preset.finalDrive <= 0.0 || preset.tireDiameterIn <= 0.0) return null
        val ratios = ArrayList<Double>(samples.size)
        for (s in samples) {
            val mph = s.speedMph ?: continue
            if (!mph.isFinite() || !s.rpm.isFinite() || mph < 15.0 || s.rpm < 1500.0) continue
            val implied = (s.rpm * PI * preset.tireDiameterIn) / (mph * preset.finalDrive * 1056.0)
            if (implied.isFinite() && implied in 0.4..5.0) ratios += implied
        }
        if (ratios.size < 5) return null
        ratios.sort()
        val median = ratios[ratios.size / 2]
        var bestGear: Int? = null
        var bestErr = Double.POSITIVE_INFINITY
        for ((gear, expected) in preset.allGearRatios) {
            if (expected <= 0.0) continue
            val err = abs(median - expected) / expected
            if (err < bestErr) {
                bestErr = err
                bestGear = gear
            }
        }
        return if (bestErr <= 0.12) bestGear else null
    }

    /** Computes air density (kg/m^3) from ambient temperature (°F) and barometric pressure (inHg). */
    internal fun airDensityKgPerM3(tempF: Double, baroInHg: Double): Double {
        val tempK = ((tempF - 32.0) * 5.0 / 9.0 + 273.15).coerceAtLeast(180.0)
        val pressurePa = baroInHg.coerceAtLeast(15.0) * INHG_TO_PA
        return pressurePa / (R_DRY_AIR * tempK)
    }

    /**
     * Computes a [DynoResult] from a single-gear WOT pull, or `null` if the trace is not a valid pull.
     *
     * Requirements:
     * - Monotonic timestamps
     * - At least 10 valid samples
     * - Pull duration >= 1.5 s
     * - RPM span >= 1200 RPM
     */
    fun compute(samples: List<DynoSample>, config: DynoConfig): DynoResult? {
        if (samples.size < MIN_SAMPLES) return null

        // Verify monotonic timestamps and drop exact timestamp duplicates or non-finite readings.
        val clean = ArrayList<DynoSample>(samples.size)
        var prevT = Double.NEGATIVE_INFINITY
        for (s in samples) {
            if (!s.tMs.isFinite() || !s.rpm.isFinite() || s.rpm <= 0.0) continue
            if (s.tMs < prevT) return null
            if (s.tMs == prevT) continue
            prevT = s.tMs
            clean += s
        }
        if (clean.size < MIN_SAMPLES) return null

        // If throttle data is present and includes a pre-roll/tail below WOT, trim to the WOT core.
        val wotTrimmed = trimNonWotEdges(clean)
        if (wotTrimmed.size < MIN_SAMPLES) return null

        // Trim any trailing deceleration samples after peak RPM (e.g., lift-off right before pull end).
        var peakIdx = 0
        for (i in 1 until wotTrimmed.size) {
            if (wotTrimmed[i].rpm > wotTrimmed[peakIdx].rpm) peakIdx = i
        }
        val active = if (peakIdx >= MIN_SAMPLES - 1 && wotTrimmed.last().rpm < wotTrimmed[peakIdx].rpm - 50.0) {
            wotTrimmed.subList(0, peakIdx + 1)
        } else {
            wotTrimmed
        }
        if (active.size < MIN_SAMPLES) return null

        val tStartMs = active.first().tMs
        val tEndMs = active.last().tMs
        val durationS = (tEndMs - tStartMs) / 1000.0
        if (durationS < MIN_DURATION_S) return null

        val rawMinRpm = active.minOf { it.rpm }
        val rawMaxRpm = active.maxOf { it.rpm }
        if (rawMaxRpm - rawMinRpm < MIN_RPM_SPAN) return null
        if (active.last().rpm - active.first().rpm < MIN_RPM_SPAN * 0.75) return null

        val preset = config.preset
        val gearRatio = config.gearRatio
        val mpsPerRpm = rpmToMph(1.0, gearRatio, preset.finalDrive, preset.tireDiameterIn) * MPH_TO_MPS
        if (mpsPerRpm <= 0.0) return null

        val n = active.size
        val tS = DoubleArray(n) { (active[it].tMs - tStartMs) / 1000.0 }
        val vRaw = DoubleArray(n) { active[it].rpm * mpsPerRpm }

        // Time-based local linear Gaussian kernel smoothing (zero boundary bias for linear velocity).
        // Smoothing level 1..5 maps cleanly to sigma 0.20s..0.50s (default 3 -> 0.35s).
        // Uses the analytical local-linear slope dv/dt directly from the weighted regression so
        // Bluetooth packet-coalescing jitter (1-3 ms timestamp gaps) can never cause 500+ HP spikes.
        val smoothingLevel = config.smoothing.coerceIn(1, 5)
        val sigmaS = 0.20 + (smoothingLevel - 1) * 0.075
        val (vSmooth, accel) = gaussianLocalLinearSmoothAndDeriv(tS, vRaw, sigmaS)

        val totalWeightLbs = config.totalWeightLbs
        val massKg = totalWeightLbs * LBS_TO_KG
        val effectiveMassKg = massKg * ROTATIONAL_INERTIA_FACTOR
        val rho = airDensityKgPerM3(config.ambientTempF, config.baroInHg)
        val frontalAreaM2 = preset.frontalAreaSqFt * SQFT_TO_SQM
        val aeroK = 0.5 * rho * preset.dragCoeff * frontalAreaM2
        val fRoll = ROLLING_RESISTANCE_COEFF * massKg * GRAVITY
        val cf = if (config.saeCorrection) saeFactor(config.ambientTempF, config.baroInHg) else 1.0

        // Trim noisy edge artifacts (~0.10 s) when the pull is long enough.
        // Local linear Gaussian smoothing avoids boundary flattening, so a modest trim removes
        // tip-in/lift transients without clipping peak HP near redline.
        val edgeTrimS = when {
            durationS >= 3.5 -> 0.10
            durationS >= 2.2 -> 0.06
            else -> 0.0
        }

        data class RawPoint(val rpm: Double, val whp: Double, val wtq: Double, val boostPsi: Double?)

        val rawPoints = ArrayList<RawPoint>(n)
        var peakBoost: Double? = null
        for (i in 0 until n) {
            val t = tS[i]
            if (t < edgeTrimS || t > durationS - edgeTrimS) continue
            val v = vSmooth[i]
            val rpm = v / mpsPerRpm
            if (rpm < 500.0 || v <= 0.0) continue

            val fAccel = effectiveMassKg * accel[i]
            val fAero = aeroK * v * v
            val whp = ((fAccel + fAero + fRoll) * v / WATTS_PER_HP) * cf
            val wtq = whp * 5252.0 / rpm
            val boost = active[i].boostPsi?.takeIf { it.isFinite() }
            if (boost != null) {
                peakBoost = if (peakBoost == null) boost else max(peakBoost, boost)
            }
            if (whp.isFinite() && wtq.isFinite() && whp > 0.0 && wtq > 0.0) {
                rawPoints += RawPoint(rpm, whp, wtq, boost)
            }
        }
        if (rawPoints.size < 4) return null

        // Build strictly increasing RPM envelope for clean resampling onto a 100-RPM grid.
        val monotonic = ArrayList<RawPoint>(rawPoints.size)
        for (p in rawPoints) {
            if (monotonic.isEmpty() || p.rpm > monotonic.last().rpm) {
                monotonic += p
            }
        }
        if (monotonic.size < 3) return null

        val gridStart = ceil(monotonic.first().rpm / 100.0) * 100.0
        val gridEnd = floor(monotonic.last().rpm / 100.0) * 100.0
        if (gridEnd - gridStart < 200.0) return null

        val gridRpms = ArrayList<Double>()
        var r = gridStart
        while (r <= gridEnd + 1e-6) {
            gridRpms += r
            r += 100.0
        }
        if (gridRpms.size < 3) return null

        val rawGridWtq = DoubleArray(gridRpms.size)
        val gridBoost = arrayOfNulls<Double>(gridRpms.size)
        var cursor = 0
        for (gi in gridRpms.indices) {
            val targetRpm = gridRpms[gi]
            while (cursor < monotonic.size - 2 && monotonic[cursor + 1].rpm < targetRpm) {
                cursor++
            }
            val p0 = monotonic[cursor]
            val p1 = monotonic[cursor + 1]
            val span = p1.rpm - p0.rpm
            val frac = if (span > 1e-9) ((targetRpm - p0.rpm) / span).coerceIn(0.0, 1.0) else 0.0
            rawGridWtq[gi] = p0.wtq + (p1.wtq - p0.wtq) * frac
            gridBoost[gi] = when {
                p0.boostPsi != null && p1.boostPsi != null ->
                    p0.boostPsi + (p1.boostPsi - p0.boostPsi) * frac
                p0.boostPsi != null -> p0.boostPsi
                p1.boostPsi != null -> p1.boostPsi
                else -> null
            }
        }

        // Light 3-point binomial smoothing on gridded WTQ, then derive WHP = WTQ * RPM / 5252
        // so WHP and WTQ are mathematically consistent and always cross cleanly at 5252 RPM.
        val smoothWtq = DoubleArray(gridRpms.size)
        smoothWtq[0] = rawGridWtq[0]
        smoothWtq[gridRpms.size - 1] = rawGridWtq[gridRpms.size - 1]
        for (i in 1 until gridRpms.size - 1) {
            smoothWtq[i] = 0.25 * rawGridWtq[i - 1] + 0.50 * rawGridWtq[i] + 0.25 * rawGridWtq[i + 1]
        }

        val points = gridRpms.indices.map { i ->
            val rpm = gridRpms[i]
            val wtq = smoothWtq[i]
            val whp = wtq * rpm / 5252.0
            DynoPoint(rpm = rpm, whp = whp, wtq = wtq, boostPsi = gridBoost[i])
        }

        val peakWhpPt = points.maxByOrNull { it.whp } ?: return null
        val peakWtqPt = points.maxByOrNull { it.wtq } ?: return null
        val avgRateHz = (n - 1) / durationS

        return DynoResult(
            points = points,
            peakWhp = peakWhpPt.whp,
            peakWhpRpm = peakWhpPt.rpm,
            peakWtq = peakWtqPt.wtq,
            peakWtqRpm = peakWtqPt.rpm,
            peakBoostPsi = peakBoost,
            minRpm = points.first().rpm,
            maxRpm = points.last().rpm,
            durationS = durationS,
            avgRateHz = avgRateHz,
            saeFactor = cf,
            gear = config.gear,
            vehicleLabel = preset.label,
            totalWeightLbs = totalWeightLbs,
        )
    }

    /**
     * Parses a RayTuned or RomRaider CSV log and extracts the best single-gear WOT pull segment.
     * Returns an empty list if the CSV lacks required columns or contains no pull.
     */
    fun extractPullFromCsv(csvText: String): List<DynoSample> =
        extractPullFromCsv(csvText.reader())

    /**
     * Memory-safe streaming CSV pull extractor: reads line-by-line from [reader] without loading
     * multi-megabyte log files into memory all at once, preventing OOM crashes on long 100 Hz logs.
     */
    fun extractPullFromCsv(reader: java.io.Reader): List<DynoSample> {
        val br = if (reader is java.io.BufferedReader) reader else java.io.BufferedReader(reader)
        var cols: CsvColumns? = null
        val rawRows = ArrayList<DynoSample>(2048)

        while (true) {
            val rawLine = br.readLine() ?: break
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (cols == null) {
                val clean = line.removePrefix("\uFEFF")
                if (clean.startsWith("#") || !clean.contains(',')) continue
                cols = mapColumns(parseCsvRow(clean)) ?: return emptyList()
                continue
            }
            val fields = parseCsvRow(line)
            val tRaw = cols.timeCol.read(fields) ?: continue
            val rpm = cols.rpmCol.read(fields) ?: continue
            if (!tRaw.isFinite() || !rpm.isFinite() || rpm <= 0.0) continue

            val tMs = if (cols.timeIsSeconds) tRaw * 1000.0 else tRaw
            val throttle = cols.throttleCol?.read(fields)?.takeIf { it.isFinite() }
            val iat = cols.iatCol?.read(fields)?.takeIf { it.isFinite() }?.let { cols.iatToF(it) }
            val baro = cols.baroCol?.read(fields)?.takeIf { it.isFinite() }?.let { cols.baroToInHg(it) }
            val boostRawPsi = cols.boostCol?.read(fields)?.takeIf { it.isFinite() }?.let { cols.boostToPsi(it) }
            val boost = if (boostRawPsi != null && cols.boostIsAbsolute) {
                val baroPsi = baro?.let { it / 2.036021 } ?: 14.696
                boostRawPsi - baroPsi
            } else {
                boostRawPsi
            }
            val speedMph = cols.speedCol?.read(fields)?.takeIf { it.isFinite() && it >= 0.0 }?.let { cols.speedToMph(it) }
            rawRows += DynoSample(
                tMs = tMs,
                rpm = rpm,
                throttlePct = throttle,
                boostPsi = boost,
                iatF = iat,
                baroInHg = baro,
                speedMph = speedMph,
            )
        }
        val mappedCols = cols ?: return emptyList()
        if (rawRows.size < MIN_SAMPLES) return emptyList()

        // If time unit was ambiguous (no ms/sec hint in header), inspect median positive dt:
        // sub-second steps (< 1.0) indicate seconds rather than milliseconds.
        val samples = if (mappedCols.timeUnitAmbiguous) {
            val dts = ArrayList<Double>(rawRows.size)
            for (i in 1 until rawRows.size) {
                val dt = rawRows[i].tMs - rawRows[i - 1].tMs
                if (dt > 0.0 && dt.isFinite()) dts += dt
            }
            dts.sort()
            val medianDt = if (dts.isNotEmpty()) dts[dts.size / 2] else Double.NaN
            if (medianDt.isFinite() && medianDt < 1.0) {
                rawRows.map { it.copy(tMs = it.tMs * 1000.0) }
            } else {
                rawRows
            }
        } else {
            rawRows
        }

        // Keep strictly monotonic timestamp samples.
        val monotonic = ArrayList<DynoSample>(samples.size)
        var lastT = Double.NEGATIVE_INFINITY
        for (s in samples) {
            if (s.tMs > lastT) {
                monotonic += s
                lastT = s.tMs
            }
        }
        if (monotonic.size < MIN_SAMPLES) return emptyList()

        val hasThrottle = monotonic.any { it.throttlePct != null }
        val wotCandidates = if (hasThrottle) extractWotSegments(monotonic) else emptyList()
        val wotValid = wotCandidates.filter { seg ->
            seg.size >= MIN_SAMPLES &&
                (seg.last().tMs - seg.first().tMs) / 1000.0 >= MIN_DURATION_S &&
                rpmSpan(seg) >= MIN_RPM_SPAN
        }
        // If WOT-gated segments found no valid pull (e.g. DBW throttle plate capped below threshold),
        // fall back to rising-RPM pull detection so real pulls still import cleanly.
        val candidates = if (wotValid.isNotEmpty()) {
            wotValid
        } else {
            val rising = extractRisingRpmSegments(monotonic)
            val risingValid = rising.filter { seg ->
                seg.size >= MIN_SAMPLES &&
                    (seg.last().tMs - seg.first().tMs) / 1000.0 >= MIN_DURATION_S &&
                    rpmSpan(seg) >= MIN_RPM_SPAN
            }
            when {
                risingValid.isNotEmpty() -> risingValid
                wotCandidates.isNotEmpty() -> wotCandidates
                else -> rising
            }
        }
        if (candidates.isEmpty()) return emptyList()

        val valid = candidates.filter { seg ->
            val durS = (seg.last().tMs - seg.first().tMs) / 1000.0
            val span = rpmSpan(seg)
            // Reject neutral revs / 1st-gear blasts (> 1800 RPM/s sustained) which would compute
            // bogus 500+ HP numbers when evaluated against a 3rd-gear ratio.
            val rpmPerSec = if (durS > 0.0) span / durS else Double.POSITIVE_INFINITY
            seg.size >= MIN_SAMPLES &&
                durS >= MIN_DURATION_S &&
                span >= MIN_RPM_SPAN &&
                rpmPerSec <= MAX_DYNO_RPM_PER_SEC
        }
        val pool = when {
            valid.any { rpmSpan(it) >= PREFERRED_RPM_SPAN } -> valid.filter { rpmSpan(it) >= PREFERRED_RPM_SPAN }
            valid.isNotEmpty() -> valid
            else -> candidates.filter { it.size >= MIN_SAMPLES }
        }
        // When a log has multiple valid pulls (e.g. a 2nd-gear pull AND a 3rd-gear pull),
        // prefer the longer-duration pull (higher gear = cleaner, slower RPM climb, matches default 3rd gear).
        return pool.maxWithOrNull(
            compareBy<List<DynoSample>> { it.last().tMs - it.first().tMs }
                .thenBy { rpmSpan(it) }
        ) ?: emptyList()
    }

    /** Streaming diagnostic helper matching [extractPullFromCsv] without loading the whole file into memory. */
    fun diagnoseCsv(reader: java.io.Reader): String {
        val br = if (reader is java.io.BufferedReader) reader else java.io.BufferedReader(reader)
        var cols: CsvColumns? = null
        var rows = 0
        var maxRpm = 0.0
        var minRpm = Double.POSITIVE_INFINITY
        var maxThrottle: Double? = null
        while (true) {
            val rawLine = br.readLine() ?: break
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (cols == null) {
                val clean = line.removePrefix("\uFEFF")
                if (clean.startsWith("#") || !clean.contains(',')) continue
                cols = mapColumns(parseCsvRow(clean)) ?: return "Missing Time or Engine Speed (rpm) column."
                continue
            }
            val fields = parseCsvRow(line)
            val t = cols.timeCol.read(fields) ?: continue
            val rpm = cols.rpmCol.read(fields) ?: continue
            if (!t.isFinite() || !rpm.isFinite() || rpm <= 0.0) continue
            rows++
            if (rpm > maxRpm) maxRpm = rpm
            if (rpm < minRpm) minRpm = rpm
            val thr = cols.throttleCol?.read(fields)?.takeIf { it.isFinite() }
            if (thr != null && (maxThrottle == null || thr > maxThrottle)) maxThrottle = thr
        }
        if (cols == null) return "File has no CSV header/data rows."
        val thrStr = maxThrottle?.let { String.format(java.util.Locale.US, "max throttle %.0f%%", it) } ?: "no throttle column"
        return String.format(
            java.util.Locale.US,
            "%d rows · RPM %.0f–%.0f · %s (need ≥ 1.5 s continuous pull with ≥ 1200 RPM climb).",
            rows,
            if (minRpm.isFinite()) minRpm else 0.0,
            maxRpm,
            thrStr,
        )
    }

    fun diagnoseCsv(csvText: String): String = diagnoseCsv(csvText.reader())

    private fun trimNonWotEdges(samples: List<DynoSample>): List<DynoSample> {
        val withThrottle = samples.count { it.throttlePct != null }
        if (withThrottle < samples.size / 2) return samples
        val firstWot = samples.indexOfFirst { (it.throttlePct ?: 100.0) >= 65.0 }
        val lastWot = samples.indexOfLast { (it.throttlePct ?: 100.0) >= 65.0 }
        if (firstWot < 0 || lastWot - firstWot + 1 < MIN_SAMPLES) return samples
        return samples.subList(firstWot, lastWot + 1)
    }

    /**
     * Local linear Gaussian kernel smoother returning BOTH the smoothed value `v(t_i)` AND the
     * exact analytical local-linear derivative `dv/dt(t_i)`. Fits a weighted linear trend around
     * each timestamp so accelerating boundaries do not flatten and tiny Bluetooth timestamp
     * coalescing gaps (1-3 ms) cannot amplify into finite-difference acceleration spikes.
     */
    private fun gaussianLocalLinearSmoothAndDeriv(t: DoubleArray, y: DoubleArray, sigma: Double): Pair<DoubleArray, DoubleArray> {
        val n = t.size
        val valOut = DoubleArray(n)
        val derivOut = DoubleArray(n)
        val invTwoSigmaSq = 0.5 / (sigma * sigma)
        val cutoff = 3.5 * sigma
        var left = 0
        var right = 0

        for (i in 0 until n) {
            val ti = t[i]
            while (left < i && ti - t[left] > cutoff) left++
            if (right < i) right = i
            while (right + 1 < n && t[right + 1] - ti <= cutoff) right++

            var s0 = 0.0
            var s1 = 0.0
            var s2 = 0.0
            var t0 = 0.0
            var t1 = 0.0
            for (j in left..right) {
                val dx = t[j] - ti
                val w = exp(-dx * dx * invTwoSigmaSq)
                val yj = y[j]
                s0 += w
                s1 += w * dx
                s2 += w * dx * dx
                t0 += w * yj
                t1 += w * dx * yj
            }
            val det = s0 * s2 - s1 * s1
            if (det > 1e-12) {
                valOut[i] = (s2 * t0 - s1 * t1) / det
                derivOut[i] = (s0 * t1 - s1 * t0) / det
            } else if (s0 > 0.0) {
                valOut[i] = t0 / s0
                derivOut[i] = 0.0
            } else {
                valOut[i] = y[i]
                derivOut[i] = 0.0
            }
        }
        return valOut to derivOut
    }

    private fun extractWotSegments(samples: List<DynoSample>): List<List<DynoSample>> {
        val results = ArrayList<List<DynoSample>>()
        var current = ArrayList<DynoSample>()
        var segPeakRpm = 0.0
        var segStartRpm = 0.0
        var consecutiveNullThrottle = 0

        fun flushCurrent() {
            val trimmed = trimToRisingPull(current)
            if (trimmed.size >= 2) results += trimmed
            current = ArrayList()
            segPeakRpm = 0.0
            segStartRpm = 0.0
            consecutiveNullThrottle = 0
        }

        var prevT = Double.NEGATIVE_INFINITY
        var dipStartMs: Double? = null
        for (s in samples) {
            val gap = prevT != Double.NEGATIVE_INFINITY && (s.tMs - prevT) > 1500.0
            prevT = s.tMs

            // Subaru DBW throttle plates often sit at 75-85% at full pedal and can briefly dip for
            // boost/torque control: trigger WOT at >= 70% and tolerate brief <= 250 ms dips to >= 60%.
            val wot = when {
                s.throttlePct != null && s.throttlePct >= 70.0 -> {
                    consecutiveNullThrottle = 0
                    dipStartMs = null
                    true
                }
                s.throttlePct != null && s.throttlePct >= 60.0 && current.isNotEmpty() && !gap -> {
                    val ds = dipStartMs ?: s.tMs.also { dipStartMs = it }
                    (s.tMs - ds) <= 250.0
                }
                s.throttlePct != null -> {
                    consecutiveNullThrottle = 0
                    dipStartMs = null
                    false
                }
                current.isNotEmpty() && !gap && consecutiveNullThrottle == 0 -> {
                    consecutiveNullThrottle = 1
                    true
                }
                else -> {
                    consecutiveNullThrottle++
                    dipStartMs = null
                    false
                }
            }

            if (!wot || gap) {
                if (current.isNotEmpty()) flushCurrent()
                if (!wot) continue
            }

            if (current.isEmpty()) {
                current += s
                segPeakRpm = s.rpm
                segStartRpm = s.rpm
                continue
            }

            // Detect gear shift during WOT (RPM drops > 300 RPM from pull peak).
            if (segPeakRpm - s.rpm > 300.0) {
                flushCurrent()
                current += s
                segPeakRpm = s.rpm
                segStartRpm = s.rpm
                continue
            }

            // If still falling immediately after a shift before RPM begins climbing, slide start forward.
            if (segPeakRpm - segStartRpm < 150.0 && s.rpm < current.last().rpm) {
                current.clear()
                current += s
                segPeakRpm = s.rpm
                segStartRpm = s.rpm
                continue
            }

            current += s
            if (s.rpm > segPeakRpm) segPeakRpm = s.rpm
        }
        if (current.isNotEmpty()) flushCurrent()
        return results
    }

    private fun extractRisingRpmSegments(samples: List<DynoSample>): List<List<DynoSample>> {
        val results = ArrayList<List<DynoSample>>()
        var current = ArrayList<DynoSample>()
        var segPeakRpm = 0.0
        var segStartRpm = 0.0

        fun flushCurrent() {
            val trimmed = trimCruiseFromRisingSegment(trimToRisingPull(current))
            if (trimmed.size >= 2) results += trimmed
            current = ArrayList()
            segPeakRpm = 0.0
            segStartRpm = 0.0
        }

        var prevT = Double.NEGATIVE_INFINITY
        for (s in samples) {
            val gap = prevT != Double.NEGATIVE_INFINITY && (s.tMs - prevT) > 1500.0
            prevT = s.tMs
            if (gap && current.isNotEmpty()) flushCurrent()

            if (current.isEmpty()) {
                current += s
                segPeakRpm = s.rpm
                segStartRpm = s.rpm
                continue
            }

            // Split on gear shift / deceleration (> 250 RPM drop from peak).
            if (segPeakRpm - s.rpm > 250.0) {
                flushCurrent()
                current += s
                segPeakRpm = s.rpm
                segStartRpm = s.rpm
                continue
            }

            // Still falling before an acceleration begins: slide start forward.
            if (segPeakRpm - segStartRpm < 150.0 && s.rpm <= segStartRpm) {
                current.clear()
                current += s
                segPeakRpm = s.rpm
                segStartRpm = s.rpm
                continue
            }

            current += s
            if (s.rpm > segPeakRpm) segPeakRpm = s.rpm
        }
        if (current.isNotEmpty()) flushCurrent()
        return results
    }

    /** Trims any trailing samples after peak RPM and leading samples before minimum RPM. */
    private fun trimToRisingPull(seg: List<DynoSample>): List<DynoSample> {
        if (seg.size < 2) return seg
        var peakIdx = 0
        for (i in 1 until seg.size) {
            if (seg[i].rpm > seg[peakIdx].rpm) peakIdx = i
        }
        var minIdx = 0
        for (i in 1..peakIdx) {
            if (seg[i].rpm < seg[minIdx].rpm) minIdx = i
        }
        if (peakIdx <= minIdx) return emptyList()
        return seg.subList(minIdx, peakIdx + 1).toList()
    }

    /** Removes leading flat-cruise samples when no throttle column is available. */
    private fun trimCruiseFromRisingSegment(seg: List<DynoSample>): List<DynoSample> {
        if (seg.size < MIN_SAMPLES) return seg
        // Walk forward until RPM is climbing at least 150 RPM/s over a ~0.4 s lookahead.
        var startIdx = 0
        for (i in seg.indices) {
            val tTarget = seg[i].tMs + 400.0
            var j = i + 1
            while (j < seg.size - 1 && seg[j].tMs < tTarget) j++
            val dtS = (seg[j].tMs - seg[i].tMs) / 1000.0
            if (dtS > 0.05 && (seg[j].rpm - seg[i].rpm) / dtS >= 150.0) {
                startIdx = i
                break
            }
        }
        return if (seg.size - startIdx >= MIN_SAMPLES) seg.subList(startIdx, seg.size) else seg
    }

    private fun rpmSpan(seg: List<DynoSample>): Double =
        if (seg.size < 2) 0.0 else seg.last().rpm - seg.first().rpm

    private data class ColumnIndex(val index: Int) {
        fun read(fields: List<String>): Double? =
            fields.getOrNull(index)?.trim()?.toDoubleOrNull()
    }

    private data class CsvColumns(
        val timeCol: ColumnIndex,
        val timeIsSeconds: Boolean,
        val timeUnitAmbiguous: Boolean,
        val rpmCol: ColumnIndex,
        val throttleCol: ColumnIndex?,
        val boostCol: ColumnIndex?,
        val boostIsAbsolute: Boolean,
        val boostToPsi: (Double) -> Double,
        val iatCol: ColumnIndex?,
        val iatToF: (Double) -> Double,
        val baroCol: ColumnIndex?,
        val baroToInHg: (Double) -> Double,
        val speedCol: ColumnIndex?,
        val speedToMph: (Double) -> Double,
    )

    /** Extracts only the trailing unit inside the final parentheses, e.g. "Barometric pressure (kPa) (psia)" -> "psia". */
    private fun trailingUnit(header: String): String {
        val trimmed = header.trim()
        if (!trimmed.endsWith(")")) return ""
        return trimmed.substringAfterLast("(", "").substringBefore(")").trim().lowercase()
    }

    private fun mapColumns(headers: List<String>): CsvColumns? {
        val lower = headers.map { it.trim().lowercase() }

        fun findBest(scorer: (String) -> Int): Int? {
            var bestIdx = -1
            var bestScore = 0
            for (i in lower.indices) {
                val score = scorer(lower[i])
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            return if (bestIdx >= 0) bestIdx else null
        }

        val timeIdx = findBest { h ->
            when {
                h.contains("time") && (h.contains("msec") || h.contains("(ms)")) -> 100
                h.contains("time") && (h.contains("(sec)") || h.contains("(s)")) -> 95
                h == "time" || h.startsWith("time ") || h.startsWith("time(") -> 80
                h.contains("time") && !h.contains("run time") && !h.contains("timing") -> 50
                else -> 0
            }
        } ?: return null

        val timeHeader = lower[timeIdx]
        val timeIsMs = timeHeader.contains("msec") || timeHeader.contains("(ms)") || timeHeader.endsWith(" ms")
        val timeIsSec = !timeIsMs && (
            timeHeader.contains("(sec)") || timeHeader.contains("(s)") ||
                timeHeader.contains("second") || timeHeader.endsWith(" s")
            )
        val timeAmbiguous = !timeIsMs && !timeIsSec

        val rpmIdx = findBest { h ->
            when {
                h.contains("engine speed") && h.contains("rpm") -> 100
                h == "rpm" || h == "engine rpm" -> 95
                h.contains("engine speed") -> 90
                h.contains("rpm") && !h.contains("target") && !h.contains("idle") && !h.contains("delta") -> 75
                else -> 0
            }
        } ?: return null

        // Prefer Accelerator Pedal (true 99-100% driver WOT command) over Throttle Position
        // (DBW throttle plate, which often caps at 78-86% on Subaru FA20DIT/FA24DIT ECUs).
        val throttleIdx = findBest { h ->
            val isVoltage = h.contains("(v)") || h.contains("volt")
            when {
                isVoltage -> 0
                h.contains("accelerator pedal") -> 100
                h.contains("throttle position") -> 90
                h.contains("throttle opening") -> 85
                h.contains("relative throttle") -> 80
                h.contains("throttle") && !h.contains("commanded") && !h.contains("target") -> 70
                else -> 0
            }
        }

        val boostIdx = findBest { h ->
            val unit = trailingUnit(h)
            when {
                h.contains("target") || h.contains("error") || h.contains("duty") || h.contains("wastegate") -> 0
                h.contains("manifold relative pressure") -> 100
                h.contains("boost") && (unit == "psi" || unit == "psig") -> 95
                h.contains("boost") -> 85
                h.contains("manifold pressure") && !h.contains("absolute") -> 75
                h.contains("manifold absolute pressure") -> 65
                else -> 0
            }
        }
        val boostHeader = boostIdx?.let { lower[it] } ?: ""
        val boostUnit = boostIdx?.let { trailingUnit(lower[it]) } ?: ""
        val boostIsAbsolute = boostUnit == "psia" || boostUnit == "kpa abs" || boostUnit == "bara" ||
            (boostHeader.contains("manifold absolute pressure") && boostUnit != "psig" && boostUnit != "kpa rel")
        val boostToPsi: (Double) -> Double = when (boostUnit) {
            "kpa", "kpa rel", "kpa gauge", "kpa abs" -> { v -> v * 0.1450377 }
            "bar", "barg", "bara" -> { v -> v * 14.50377 }
            "inhg" -> { v -> v * 0.491154 }
            "psi", "psia", "psig" -> { v -> v }
            else -> { v -> v }
        }

        val iatIdx = findBest { h ->
            when {
                h.contains("intake air temp") -> 100
                h == "iat" || h.startsWith("iat ") || h.startsWith("iat(") -> 90
                else -> 0
            }
        }
        val iatUnit = iatIdx?.let { trailingUnit(lower[it]) } ?: ""
        val iatToF: (Double) -> Double = when (iatUnit) {
            "c", "°c", "deg c", "degc", "celsius" -> { c -> c * 9.0 / 5.0 + 32.0 }
            else -> { f -> f }
        }

        val baroIdx = findBest { h ->
            when {
                h.contains("barometric pressure") -> 100
                h.contains("baro") && !h.contains("boost") && !h.contains("map") -> 85
                else -> 0
            }
        }
        val baroUnit = baroIdx?.let { trailingUnit(lower[it]) } ?: ""
        val baroToInHg: (Double) -> Double = when (baroUnit) {
            "kpa", "kpa abs" -> { kpa -> kpa * 0.2952998 }
            "psi", "psia" -> { psi -> psi * 2.036021 }
            "bar", "bara" -> { bar -> bar * 29.52998 }
            "inhg" -> { inHg -> inHg }
            else -> { inHg -> inHg }
        }

        val speedIdx = findBest { h ->
            when {
                h.contains("vehicle speed") -> 100
                h == "speed" || h.startsWith("speed ") || h.startsWith("speed(") -> 90
                h.contains("vss") -> 80
                else -> 0
            }
        }
        val speedUnit = speedIdx?.let { trailingUnit(lower[it]) } ?: ""
        val speedToMph: (Double) -> Double = when {
            speedUnit == "km/h" || speedUnit == "kph" || speedUnit == "kmh" || speedUnit == "km/hr" -> { kph -> kph * 0.62137119 }
            else -> { mph -> mph }
        }

        return CsvColumns(
            timeCol = ColumnIndex(timeIdx),
            timeIsSeconds = timeIsSec,
            timeUnitAmbiguous = timeAmbiguous,
            rpmCol = ColumnIndex(rpmIdx),
            throttleCol = throttleIdx?.let(::ColumnIndex),
            boostCol = boostIdx?.let(::ColumnIndex),
            boostIsAbsolute = boostIsAbsolute,
            boostToPsi = boostToPsi,
            iatCol = iatIdx?.let(::ColumnIndex),
            iatToF = iatToF,
            baroCol = baroIdx?.let(::ColumnIndex),
            baroToInHg = baroToInHg,
            speedCol = speedIdx?.let(::ColumnIndex),
            speedToMph = speedToMph,
        )
    }

    private fun parseCsvRow(line: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    sb.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ',' -> {
                        out += sb.toString()
                        sb.setLength(0)
                    }
                    else -> sb.append(c)
                }
            }
            i++
        }
        out += sb.toString()
        return out
    }
}

/**
 * Live WOT pull arming & capture state machine.
 *
 * Keeps a 0.5 s pre-roll buffer while [Phase.Armed], automatically starts recording in
 * [Phase.Pulling] when WOT acceleration is detected, and transitions to [Phase.Done] when the
 * driver lifts, shifts, or telemetry drops out.
 */
class LivePullDetector {
    enum class Phase { Idle, Armed, Pulling, Done }

    var phase: Phase = Phase.Idle
        private set

    private val preRoll = ArrayDeque<DynoSample>()
    private val pull = ArrayList<DynoSample>()
    private var lastMs: Double? = null
    private var pullStartMs: Double = 0.0
    private var peakRpm: Double = 0.0

    /** Snapshot of the captured pull samples. */
    val pullSamples: List<DynoSample> get() = pull.toList()

    /** Arms the detector to wait for the next WOT pull. */
    fun arm() {
        preRoll.clear()
        pull.clear()
        lastMs = null
        pullStartMs = 0.0
        peakRpm = 0.0
        phase = Phase.Armed
    }

    /** Disarms the detector and clears any in-progress capture. */
    fun disarm() {
        preRoll.clear()
        pull.clear()
        lastMs = null
        pullStartMs = 0.0
        peakRpm = 0.0
        phase = Phase.Idle
    }

    /** Feeds one live telemetry sample and returns the updated [Phase]. */
    fun add(sample: DynoSample): Phase {
        if (!sample.tMs.isFinite() || !sample.rpm.isFinite() || sample.rpm <= 0.0) return phase
        val prevMs = lastMs
        if (prevMs != null && sample.tMs <= prevMs) return phase
        lastMs = sample.tMs

        when (phase) {
            Phase.Idle, Phase.Done -> return phase

            Phase.Armed -> {
                preRoll.addLast(sample)
                while (preRoll.size > 1 && sample.tMs - preRoll.first().tMs > PRE_ROLL_MS) {
                    preRoll.removeFirst()
                }
                if (shouldStartPull(sample)) {
                    pull.clear()
                    pull.addAll(preRoll)
                    preRoll.clear()
                    pullStartMs = sample.tMs
                    peakRpm = sample.rpm
                    phase = Phase.Pulling
                }
                return phase
            }

            Phase.Pulling -> {
                val gap = prevMs != null && (sample.tMs - prevMs) > MAX_GAP_MS
                if (gap) {
                    trimPullToPeak()
                    phase = Phase.Done
                    return phase
                }

                val elapsedPullMs = sample.tMs - pullStartMs
                val throttleLift = sample.throttlePct != null &&
                    sample.throttlePct < END_THROTTLE_PCT &&
                    elapsedPullMs >= MIN_PULL_MS_BEFORE_THROTTLE_END
                val rpmDrop = peakRpm - sample.rpm >= RPM_DROP_END

                if (throttleLift || rpmDrop) {
                    trimPullToPeak()
                    phase = Phase.Done
                    return phase
                }

                pull += sample
                if (sample.rpm > peakRpm) peakRpm = sample.rpm
                if (pull.size >= MAX_SAMPLES) {
                    trimPullToPeak()
                    phase = Phase.Done
                }
                return phase
            }
        }
    }

    private fun shouldStartPull(sample: DynoSample): Boolean {
        if (sample.rpm < MIN_START_RPM) return false
        val tps = sample.throttlePct
        if (tps != null) {
            return tps >= START_THROTTLE_PCT
        }
        // Fallback when no throttle channel is available: RPM climbing >= 150 RPM over ~0.4 s above 2000 RPM.
        if (sample.rpm < NO_THROTTLE_MIN_RPM) return false
        val ref = preRoll.firstOrNull { sample.tMs - it.tMs in 300.0..550.0 }
            ?: preRoll.firstOrNull()?.takeIf { sample.tMs - it.tMs >= 300.0 }
            ?: return false
        return sample.rpm - ref.rpm >= NO_THROTTLE_RPM_RISE
    }

    private fun trimPullToPeak() {
        if (pull.size < 2) return
        var peakIdx = 0
        for (i in 1 until pull.size) {
            if (pull[i].rpm > pull[peakIdx].rpm) peakIdx = i
        }
        if (peakIdx < pull.size - 1) {
            val trimmed = pull.subList(0, peakIdx + 1).toList()
            pull.clear()
            pull.addAll(trimmed)
        }
    }

    companion object {
        const val PRE_ROLL_MS = 500.0
        const val MIN_START_RPM = 1800.0
        const val START_THROTTLE_PCT = 70.0
        const val END_THROTTLE_PCT = 55.0
        const val MIN_PULL_MS_BEFORE_THROTTLE_END = 500.0
        const val RPM_DROP_END = 250.0
        const val MAX_GAP_MS = 1500.0
        const val NO_THROTTLE_MIN_RPM = 2000.0
        const val NO_THROTTLE_RPM_RISE = 150.0
        const val MAX_SAMPLES = 20_000
    }
}
