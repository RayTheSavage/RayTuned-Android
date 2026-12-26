package com.raytunes.definitions

/**
 * Which table categories matter for actually tuning the car, as opposed to the hundreds of startup,
 * emissions, idle and diagnostic tables every definition also carries. Categories here follow
 * Jengacat's subaru-dit-defs RomRaider convention, "Group//Sub-group" (e.g. "Boost Control//Boost
 * Targets"), which is consistent across the FA20DIT and FA24DIT files.
 */
object ImportantTables {
    private val CATEGORIES = setOf(
        "Fueling//Injectors & Rail Pressure",
        "Fueling//Open Loop & Enrichment Targets",
        "Fueling//Closed Loop & Fuel Trims",
        "Fueling//Transient Fueling",
        "Ignition Timing//Base Timing",
        "Ignition Timing//Timing Compensations",
        "Ignition Timing//Knock Control",
        "Ignition Timing//Retards & Transient Timing",
        "Boost Control//Boost Targets",
        "Boost Control//Wastegate Duty",
        "Boost Control//Boost Feedback & Compensations",
        "Torque & Throttle//Torque Limits & Engine Protection", // rev/boost limiters
        "AVCS (Cam Timing)//Intake Targets",
        "AVCS (Cam Timing)//Exhaust Targets",
        "Diagnostics & Switches//DTC Switches", // enable/disable individual fault codes
    )

    fun isImportant(category: String): Boolean = category in CATEGORIES
}
