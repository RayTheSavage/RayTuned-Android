package com.raytunes.params

import com.raytunes.definitions.ScalingExpr
import com.raytunes.transport.u
import org.w3c.dom.Element
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory

/** One value from a SUBUDS logger definition, with its RAM address on each ECU that has it. */
class SubUdsParam(
    val id: String,
    val name: String,
    val units: String,
    val expr: String,
    val storageType: String,
    val format: String?,
    /** ECU ID (5-byte hex, as SSM / 22 F182 report it) -> full 32-bit RAM address and byte length. */
    val addresses: Map<String, Pair<Long, Int>>,
    /** The value is stored low byte first (conversion endian="little": the RH850's values). */
    val littleEndian: Boolean = false,
)

/** An RH850 (2022+) RAM address: its RAM sits at 0xFExxxxxx; the SH7254x's at 0xFFF8xxxx. */
fun isRh850Address(address: Long): Boolean = (address ushr 24) == 0xFEL

/**
 * Reads a RomRaider logger definition's SUBUDS parameters (subaru-dit-defs DIT_Logger_SUBUDS.xml by
 * Jengacat, GPL-3.0). Every value is read-only RAM; addresses differ per ROM, so each lists them by
 * ECU ID. SH7254x (2015–2021) addresses are written as 3 bytes (0xF8CD54 means 0xFFF8CD54) and their
 * values are big-endian; RH850 (2022+) addresses are written in full (0xFEF06899) and a conversion
 * marked endian="little" is read low byte first. The first conversion listed is used.
 */
object SubUdsDefinitions {

    fun parse(input: InputStream): List<SubUdsParam> {
        val factory = DocumentBuilderFactory.newInstance()
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.isExpandEntityReferences = false }
        val doc = factory.newDocumentBuilder().parse(input)
        val params = doc.getElementsByTagName("ecuparam")
        return (0 until params.length).mapNotNull { i -> param(params.item(i) as Element) }
    }

    private fun param(e: Element): SubUdsParam? {
        val id = e.getAttribute("id").ifEmpty { return null }
        val name = e.getAttribute("name").ifEmpty { return null }
        val conv = e.getElementsByTagName("conversion").let { if (it.length == 0) return null else it.item(0) as Element }
        val storage = conv.getAttribute("storagetype").lowercase()
        val size = when (storage) { "uint8", "int8" -> 1; "uint16", "int16" -> 2; "uint32", "int32" -> 4; else -> return null }
        val addresses = HashMap<String, Pair<Long, Int>>()
        val ecus = e.getElementsByTagName("ecu")
        for (j in 0 until ecus.length) {
            val ecu = ecus.item(j) as Element
            val addr = ecu.getElementsByTagName("address").let { if (it.length == 0) null else it.item(0) as Element } ?: continue
            var a = addr.textContent.trim().removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: continue
            if (a <= 0xFFFFFF) a = a or 0xFF000000L // 3-byte form: top byte is FF on these ECUs
            val len = addr.getAttribute("length").toIntOrNull() ?: size // no length given: the storage type's size
            if (len != size) continue // a length that disagrees with the storage type: skip rather than misread
            ecu.getAttribute("id").split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.forEach { addresses[it] = a to len }
        }
        if (addresses.isEmpty()) return null
        return SubUdsParam(
            id, name, conv.getAttribute("units"), conv.getAttribute("expr"), storage, conv.getAttribute("format").ifEmpty { null }, addresses,
            littleEndian = conv.getAttribute("endian").equals("little", ignoreCase = true),
        )
    }

    /**
     * SUBUDS parameters selected by default when the car exposes them (most are off, there are ~175):
     * the full Subaru e-tuner set covering CAI/MAF scaling, 3-port EBCS boost control, wideband AFR
     * vs target, fuel trims, HPFP rail pressure, injector pulse width, ignition timing, knock/DAM,
     * temps, baro, and battery voltage (22 channels on SH7254x — runs at 100 Hz via hybrid 0x2A + 0x22).
     */
    private val defaultOnIds = setOf(
        // SH7254x (2015–2021): 22-channel pro tuner default set
        "J01", "J02", "J03", "J04", "J05", "J06", "J08", "J09", "J10", "J12",
        "J14", "J15", "J20", "J21", "J28", "J33", "J35", "J36", "J37",
        "L04", "L05", "L09",
        // RH850 (2022+)
        "D700C", "DF405", "DF40F", "D10A1", "D76AF", "D1113", "D7011", "DF406", "DF407", "D1114", "D130C",
    )

    /**
     * Canonical normalized parameter names for default-on tuner channels, so GitHub updates that
     * renumber XML ecuparam IDs (e.g. `J01` -> `P8`, `L04` -> `E10`) never break defaults.
     */
    private val defaultOnNames = setOf(
        "engine speed",
        "coolant temperature",
        "intake air temperature",
        "ignition timing",
        "mass airflow",
        "maf sensor voltage",
        "manifold relative pressure",
        "manifold pressure",
        "target boost",
        "barometric pressure",
        "wastegate duty",
        "battery voltage",
        "knock learning (dam)",
        "throttle position",
        "closed loop target (lambda)",
        "fuel correction",
        "long-term fuel trim (learned cell)",
        "accelerator pedal",
        "a/f sensor lambda",
        "calculated engine load (obd)",
        "injector pulse width (injector 1)",
        "feedback knock correction",
        "fine learning knock correction",
        "fuel rail pressure",
        // Common NA / H4NA (BRZ / FR-S / 86) tuning channel names
        "ignition advance multiplier",
        "iam",
        "engine load",
        "knock correction",
        "a/f correction #1",
        "a/f learning #1",
        "intake vvt advance angle left",
        "intake vvt advance angle right",
        "exhaust vvt retard angle left",
        "exhaust vvt retard angle right",
        "di/pi ratio",
        "port injection ratio",
    )

    /**
     * Standard OBD/SSM parameter id -> the SUBUDS value (ecuparam id) that reads the same thing straight
     * from the ECU's RAM. When a car exposes the twin, the log layout prefers the SUBUDS source, so on a
     * Subaru the definition covers the whole log can run over one UDS session (one read per sample, no
     * OBD/SSM round-trips, no CAN-header switching). A value with no twin, or a car the definition doesn't
     * cover, stays on OBD/SSM. Mappings come from DIT_Logger_SUBUDS.xml cross-referenced with the FA20DIT
     * SSM/OBD params; see the ssmManRel/ssmFuelCorr -> J08/J21 cases where SSM and SUBUDS name it differently.
     */
    private val subudsEquivalent = mapOf(
        // The default log set.
        "rpm" to "J01", "coolant" to "J02", "iat" to "J03", "throttle" to "J15",
        "stft" to "J21", "ltft" to "J28", "ssmMafV" to "J06", "ssmDam" to "J14",
        "ssmManRel" to "J08",
        // Other common values, so anything the user adds also comes from RAM when the car has it.
        "boost" to "J08", "map" to "J07", "baro" to "J09", "maf" to "J05", "timing" to "J04",
        "speed" to "J13", "volts" to "J12", "pedal" to "J33", "cmdThrottle" to "J11",
        "lambda" to "J19", "cmdLambda" to "J20", "load" to "J36", "rail" to "L09",
        "ssmAf" to "J35", "ssmInj" to "J37", "ssmFuelCorr" to "J21", "ssmEtc" to "J34",
        "ssmIntakeCam" to "J29", "ssmIntakeCam2" to "J30", "ssmExhaustCam" to "J31", "ssmExhaustCam2" to "J32",
        "ssmFanDuty" to "J38", "ssmAlternator" to "J40", "ssmPurge" to "J39", "ssmEgr" to "J41",
        "ssmBrakeBoost" to "J46", "ssmIntakeOcv1" to "J42", "ssmIntakeOcv2" to "J43",
        "ssmExhaustOcv1" to "J44", "ssmExhaustOcv2" to "J45",
    )

    /** The SUBUDS parameter id (`subuds_...`) corresponding to an OBD/SSM parameter [id], or null. */
    fun subudsTwinId(id: String): String? = subudsEquivalent[id]?.let { "subuds_$it" }

    /**
     * Rewrite a log-parameter order to use the SUBUDS source for every value that has one and that this
     * car ([availableIds]) exposes. Order is kept and duplicates removed, so a layout that already lists
     * the OBD and SUBUDS form of the same value collapses to the SUBUDS one. A car with no SUBUDS match
     * is unchanged (the OBD/SSM params stay).
     */
    fun preferSubuds(ids: List<String>, availableIds: Set<String>): List<String> =
        ids.map { id -> subudsTwinId(id)?.takeIf { it in availableIds } ?: id }.distinct()

    /** The app parameters [defs] offer on the ECU whose ID is [ecuId]. */
    fun forEcu(defs: List<SubUdsParam>, ecuId: String?): List<Parameter> {
        val key = ecuId?.uppercase() ?: return emptyList()
        return defs.mapNotNull { d ->
            val (address, length) = d.addresses[key] ?: return@mapNotNull null
            val expr = ScalingExpr(d.expr)
            val signed = d.storageType.startsWith("int")
            val little = d.littleEndian
            Parameter(
                id = "subuds_${d.id}",
                name = d.name,
                unit = d.units,
                source = ParamSource.SubUds(address, length),
                decimals = d.format?.substringAfter('.', "")?.length ?: 1,
                group = "Subaru RAM (SUBUDS)",
                defaultOn = d.id in defaultOnIds || d.name.trim().lowercase() in defaultOnNames,
                decode = { b ->
                    var v = 0L
                    for (i in 0 until length) v = (v shl 8) or b.u(if (little) length - 1 - i else i).toLong()
                    if (signed && v >= 1L shl (8 * length - 1)) v -= 1L shl (8 * length)
                    synchronized(expr) { expr.eval(v.toDouble()) }
                },
            )
        }.distinctBy { it.id }
    }
}
