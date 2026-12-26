package com.raytunes.diagnostics

/**
 * Plain-English meanings for common generic (SAE) trouble codes.
 * Subaru-specific codes (P1xxx etc.) get a general description until a WRX list is added.
 */
object DtcDescriptions {

    private val KNOWN = mapOf(
        "P0010" to "Intake camshaft position actuator circuit (bank 1)",
        "P0011" to "Intake camshaft timing over-advanced (bank 1)",
        "P0014" to "Exhaust camshaft timing over-advanced (bank 1)",
        "P0016" to "Crankshaft / camshaft position correlation (bank 1)",
        "P0020" to "Intake camshaft position actuator circuit (bank 2)",
        "P0021" to "Intake camshaft timing over-advanced (bank 2)",
        "P0030" to "O2 sensor heater control circuit (bank 1 sensor 1)",
        "P0031" to "O2 sensor heater circuit low (bank 1 sensor 1)",
        "P0032" to "O2 sensor heater circuit high (bank 1 sensor 1)",
        "P0037" to "O2 sensor heater circuit low (bank 1 sensor 2)",
        "P0038" to "O2 sensor heater circuit high (bank 1 sensor 2)",
        "P0068" to "Manifold pressure / throttle position correlation",
        "P0087" to "Fuel rail pressure too low",
        "P0088" to "Fuel rail pressure too high",
        "P0101" to "Mass airflow (MAF) sensor range/performance",
        "P0102" to "Mass airflow (MAF) sensor circuit low",
        "P0103" to "Mass airflow (MAF) sensor circuit high",
        "P0106" to "Manifold pressure (MAP) sensor range/performance",
        "P0107" to "Manifold pressure (MAP) sensor circuit low",
        "P0108" to "Manifold pressure (MAP) sensor circuit high",
        "P0111" to "Intake air temp sensor range/performance",
        "P0112" to "Intake air temp sensor circuit low",
        "P0113" to "Intake air temp sensor circuit high",
        "P0117" to "Coolant temp sensor circuit low",
        "P0118" to "Coolant temp sensor circuit high",
        "P0121" to "Throttle position sensor A range/performance",
        "P0122" to "Throttle position sensor A circuit low",
        "P0123" to "Throttle position sensor A circuit high",
        "P0128" to "Coolant temperature below thermostat regulating temperature",
        "P0130" to "O2 sensor circuit (bank 1 sensor 1)",
        "P0131" to "O2 sensor circuit low voltage (bank 1 sensor 1)",
        "P0132" to "O2 sensor circuit high voltage (bank 1 sensor 1)",
        "P0133" to "O2 sensor slow response (bank 1 sensor 1)",
        "P0137" to "O2 sensor circuit low voltage (bank 1 sensor 2)",
        "P0138" to "O2 sensor circuit high voltage (bank 1 sensor 2)",
        "P0171" to "System too lean (bank 1)",
        "P0172" to "System too rich (bank 1)",
        "P0174" to "System too lean (bank 2)",
        "P0175" to "System too rich (bank 2)",
        "P0191" to "Fuel rail pressure sensor range/performance",
        "P0192" to "Fuel rail pressure sensor circuit low",
        "P0193" to "Fuel rail pressure sensor circuit high",
        "P0234" to "Turbo overboost condition",
        "P0243" to "Wastegate (boost control) solenoid A circuit",
        "P0244" to "Wastegate (boost control) solenoid A range/performance",
        "P0245" to "Wastegate (boost control) solenoid A circuit low",
        "P0246" to "Wastegate (boost control) solenoid A circuit high",
        "P0299" to "Turbo underboost condition",
        "P0300" to "Random / multiple cylinder misfire",
        "P0301" to "Cylinder 1 misfire",
        "P0302" to "Cylinder 2 misfire",
        "P0303" to "Cylinder 3 misfire",
        "P0304" to "Cylinder 4 misfire",
        "P0327" to "Knock sensor circuit low (bank 1)",
        "P0328" to "Knock sensor circuit high (bank 1)",
        "P0335" to "Crankshaft position sensor A circuit",
        "P0340" to "Camshaft position sensor A circuit (bank 1)",
        "P0345" to "Camshaft position sensor A circuit (bank 2)",
        "P0420" to "Catalyst efficiency below threshold (bank 1)",
        "P0441" to "EVAP system incorrect purge flow",
        "P0442" to "EVAP system small leak",
        "P0455" to "EVAP system large leak",
        "P0456" to "EVAP system very small leak",
        "P0457" to "EVAP leak detected (fuel cap loose or off)",
        "P0458" to "EVAP purge valve circuit low",
        "P0459" to "EVAP purge valve circuit high",
        "P0500" to "Vehicle speed sensor A",
        "P0506" to "Idle speed lower than expected",
        "P0507" to "Idle speed higher than expected",
        "P0562" to "System voltage low",
        "P0563" to "System voltage high",
        "P0600" to "Control module communication link",
        "P0604" to "Control module RAM error",
        "P0605" to "Control module ROM error",
        "P0606" to "Control module processor fault",
        "P2096" to "Post-catalyst fuel trim too lean (bank 1)",
        "P2097" to "Post-catalyst fuel trim too rich (bank 1)",
        "P2101" to "Throttle actuator motor circuit range/performance",
        "P2135" to "Throttle position sensor A/B correlation",
        "P2138" to "Accelerator pedal position sensor D/E correlation",
        "P2227" to "Barometric pressure sensor range/performance",
        "P2228" to "Barometric pressure sensor circuit low",
        "P2229" to "Barometric pressure sensor circuit high",
        "P2261" to "Turbo bypass valve mechanical fault",
        "P2263" to "Turbo boost system performance",
    )

    fun describe(code: String): String {
        KNOWN[code]?.let { return it }
        if (code.length != 5) return "Unknown code"
        val manufacturer = "Manufacturer-specific (Subaru) code. Description not in RayTuned yet"
        return when (code[0]) {
            'P' -> when {
                code[1] == '1' || code[1] == '3' -> manufacturer
                code[2] == '0' || code[2] == '1' || code[2] == '2' -> "Fuel and air metering"
                code[2] == '3' -> "Ignition system or misfire"
                code[2] == '4' -> "Emission controls"
                code[2] == '5' -> "Vehicle speed, idle control or inputs"
                code[2] == '6' -> "Engine computer or outputs"
                else -> "Transmission"
            }
            'U' -> "Network / module communication"
            'B' -> "Body system"
            'C' -> "Chassis system"
            else -> "Unknown code"
        }
    }
}
