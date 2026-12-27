package com.raytunes.vehicle

/**
 * Car families RayTuned knows about. Each one says what RayTuned can do on it.
 * Logging and trouble codes use standard OBD-II, so they work on every car.
 */
enum class Platform(
    val family: String,
    /** RayTuned tuning features (ROM backup, presets, flashing) are being built for this car. */
    val tuning: Boolean,
    val supportNote: String,
) {
    WRX_VA(
        "2015–2018 Subaru WRX (FA20DIT)", tuning = true,
        "Full support: logging, codes, and tuning as it's released.",
    ),
    /** Same engine, newer 2.5 MB ECU (SH72544R). ROM backup works; writing is in bench testing. */
    WRX_VA_LATE(
        "2019–2021 Subaru WRX (FA20DIT)", tuning = true,
        "Full support: logging, codes, ROM backup, and flashing.",
    ),
    FORESTER_XT_SJ(
        "2014–2018 Subaru Forester XT (FA20DIT)", tuning = true,
        "Full support: logging, codes, ROM backup, and flashing (Hitachi SH72543R 2.0 MB).",
    ),
    LEVORG_VM(
        "2015–2020 Subaru Levorg (DIT)", tuning = true,
        "Full support: logging, codes, ROM backup, and flashing (Hitachi SH7254x).",
    ),
    WRX_STI_VA(
        "2015–2021 Subaru WRX STI (EJ257)", tuning = false,
        "Logging and codes. STI tuning is planned for later.",
    ),
    WRX_VB(
        "2022+ Subaru WRX (FA24)", tuning = false,
        "Logging (OBD-II plus 88 Subaru values), codes and the table viewer. Reading or writing this ECU isn't possible yet.",
    ),
    BRZ_GEN1(
        "2013–2020 Subaru BRZ / FR-S / 86 (FA20)", tuning = true,
        "Full support: logging, codes, ROM backup, flashing, and OBK recovery (Denso SH72531 1.25 MB).",
    ),
    BRZ_GEN2(
        "2022+ Subaru BRZ / GR86 (FA24)", tuning = false,
        "Logging and codes. ROM read/write isn't supported on this ECU yet.",
    ),
    OTHER_SUBARU(
        "Subaru", tuning = false,
        "Logging and codes. This model isn't supported for tuning.",
    ),
    OTHER(
        "Other vehicle", tuning = false,
        "Logging and codes (standard OBD-II). RayTuned tuning is Subaru-only.",
    ),
    UNKNOWN(
        "Unknown vehicle", tuning = false,
        "Couldn't read the VIN, so the car can't be identified. Logging and codes still work.",
    ),
    ;

    /** Any Subaru, tuned by RayTuned or not. */
    val isSubaru: Boolean get() = this == WRX_VA || this == WRX_VA_LATE || this == FORESTER_XT_SJ ||
        this == LEVORG_VM || this == WRX_STI_VA || this == WRX_VB ||
        this == BRZ_GEN1 || this == BRZ_GEN2 || this == OTHER_SUBARU
}

/** The car RayTuned detected, e.g. "2020 Subaru WRX". */
data class Vehicle(val platform: Platform, val year: Int?, val name: String) {
    val tuningSupported: Boolean get() = platform.tuning
}

/**
 * Works out the car from its VIN, automatically on connect.
 *   positions 1-3   maker (JF1/JF2 = Subaru Japan, 4S3/4S4 = Subaru USA)
 *   positions 4-5   model line (VA = WRX/STI 2015-21, VB = WRX 2022+, ZC/ZN = BRZ/FR-S/86, ZD = BRZ 2022+)
 *   position 6      VA: 1 = WRX, 2 = STI
 *   position 10     model year
 */
object VehicleDetector {

    private val YEARS = mapOf(
        'A' to 2010, 'B' to 2011, 'C' to 2012, 'D' to 2013, 'E' to 2014, 'F' to 2015, 'G' to 2016,
        'H' to 2017, 'J' to 2018, 'K' to 2019, 'L' to 2020, 'M' to 2021, 'N' to 2022, 'P' to 2023,
        'R' to 2024, 'S' to 2025, 'T' to 2026, 'V' to 2027,
    )

    fun detect(vin: String?): Vehicle {
        // Some ECUs report a VIN of zeros: that names no car, so it must not read as a non-Subaru one.
        if (vin == null || vin.length != 17 || vin.all { it == '0' }) return Vehicle(Platform.UNKNOWN, null, "Unknown vehicle")
        val v = vin.uppercase()
        val year = YEARS[v[9]]
        val y = year?.let { "$it " } ?: ""
        val subaru = v.startsWith("JF1") || v.startsWith("JF2") || v.startsWith("4S3") || v.startsWith("4S4")
        val line = v.substring(3, 5)

        return when {
            subaru && line == "VA" && v[5] == '1' && year in 2015..2018 ->
                Vehicle(Platform.WRX_VA, year, "${y}Subaru WRX")
            subaru && line == "VA" && v[5] == '1' && year in 2019..2021 ->
                Vehicle(Platform.WRX_VA_LATE, year, "${y}Subaru WRX")
            subaru && line == "VA" && v[5] == '2' && year in 2015..2021 ->
                Vehicle(Platform.WRX_STI_VA, year, "${y}Subaru WRX STI")
            subaru && line == "SJ" && v[5] == 'G' && year in 2014..2018 ->
                Vehicle(Platform.FORESTER_XT_SJ, year, "${y}Subaru Forester XT")
            subaru && line == "VM" && year in 2015..2020 ->
                Vehicle(Platform.LEVORG_VM, year, "${y}Subaru Levorg")
            subaru && line == "VB" ->
                Vehicle(Platform.WRX_VB, year, "${y}Subaru WRX")
            subaru && line == "ZC" ->
                Vehicle(Platform.BRZ_GEN1, year, "${y}Subaru BRZ")
            subaru && line == "ZN" && (year == null || year <= 2021) ->
                Vehicle(Platform.BRZ_GEN1, year, "${y}Scion FR-S / Toyota 86")
            subaru && line == "ZD" ->
                Vehicle(Platform.BRZ_GEN2, year, "${y}Subaru BRZ")
            subaru && line == "ZN" && year != null && year >= 2022 ->
                Vehicle(Platform.BRZ_GEN2, year, "${y}Toyota GR86")
            subaru -> Vehicle(Platform.OTHER_SUBARU, year, "${y}Subaru")
            else -> Vehicle(Platform.OTHER, year, "${y}vehicle (VIN ${v.take(3)})")
        }
    }
}
