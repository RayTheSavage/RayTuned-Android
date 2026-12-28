package com.raytunes.session

import com.raytunes.diagnostics.ClearResult
import com.raytunes.diagnostics.DiagnosticReport
import com.raytunes.diagnostics.Diagnostics
import com.raytunes.params.EcuIdTable
import com.raytunes.params.EcuMatch
import com.raytunes.params.ParamSource
import com.raytunes.params.Parameter
import com.raytunes.params.SsmAddressBook
import com.raytunes.params.StandardParams
import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.FlexFuelParams
import com.raytunes.protocol.LaunchControlKind
import com.raytunes.protocol.IsoTpException
import com.raytunes.protocol.IsoTpTiming
import com.raytunes.protocol.Obd2
import com.raytunes.protocol.SecurityAccess
import com.raytunes.protocol.SecurityAccessException
import com.raytunes.protocol.Ssm
import com.raytunes.rom.AesSeedKey
import com.raytunes.rom.EngineCipher
import com.raytunes.rom.EngineProfile
import com.raytunes.rom.FeistelCipher
import com.raytunes.transport.CanLink
import com.raytunes.transport.CanTransport
import com.raytunes.transport.EcuLink
import com.raytunes.params.SubUdsDefinitions
import com.raytunes.params.isRh850Address
import com.raytunes.params.Fa24Did
import com.raytunes.params.Fa24Dids
import com.raytunes.protocol.Mode22Reader
import com.raytunes.params.SubUdsParam
import com.raytunes.protocol.PeriodicStreamInterruptedException
import com.raytunes.protocol.SubUds
import com.raytunes.protocol.SubUdsPeriodicReader
import com.raytunes.protocol.SubUdsReader
import kotlinx.coroutines.CancellationException
import com.raytunes.vehicle.Platform
import com.raytunes.vehicle.Vehicle
import com.raytunes.vehicle.VehicleDetector

data class EcuInfo(
    val transportName: String,
    val vin: String?,
    /** Subaru ROM ID. Identifies the exact calibration; tune files must match it. */
    val romId: String?,
    val ssmInitHex: String?,
    val supportedPids: Set<Int>,
    /** Calibration ID read from ROM memory (e.g. "LF75300H") when it's a known WRX ROM, else null. */
    val calId: String? = null,
    /**
     * The 5-byte ECU ID from UDS 22 F182, if it answered: on its own address (0x7A2) for 2022+ (RH850,
     * no SSM), or on the usual engine address (0x7E0/0x7E8) for a 2015-2021 ECU that never answers the
     * SSM handshake itself (see [EcuSession.identify]).
     */
    val udsEcuId: String? = null,
) {
    /** The car, worked out automatically from the VIN (falling back to CalID on blank/non-USDM VINs). */
    val vehicle: Vehicle get() = VehicleDetector.detect(vin, calId)

    /**
     * Subaru memory reads (calibration ID, logging values) only go to a Subaru: the ECU must answer
     * the SSM handshake (ROM ID), a plain SSM memory read (calibration ID), or the UDS identifier read
     * (ECU ID) — some 2015-2021 ECUs never answer the handshake itself, see [EcuSession.identify] — and
     * the VIN must say Subaru (or can't be read at all). A non-Subaru VIN is always blocked, whatever
     * answers. Excludes 2022+ (RH850): its own calId/udsEcuId checks are UDS-based, not SSM, and are
     * kept separate so this can't also make [EcuSession.availableParams] wrongly treat a 2022+ car as
     * an SSM one.
     */
    val isSubaruEcu: Boolean
        get() = (romId != null || calId != null || udsEcuId != null) && vehicle.platform != Platform.WRX_VB &&
            (vehicle.platform.isSubaru || vehicle.platform == Platform.UNKNOWN)
}

/** The adapter is working, but nothing on the car's CAN bus answered (ignition off, or no car). */
class NoEcuAnswerException : IsoTpException("The cable is connected, but the ECU didn't answer. Is the ignition ON?")

/** Per-sample timing and protocol breakdown, for diagnosing logging bottlenecks. */
data class SampleStats(
    val totalMs: Double,
    val obdMs: Double,
    val obdPids: Int,
    val obdBatchSize: Int,
    val subUdsMs: Double,
    val subUdsParams: Int,
    val subUdsPlan: String?,
    val subUdsTiming: IsoTpTiming?,
    val subUdsRetries: Int,
    val subUdsRetryReason: String?,
    val mode22Ms: Double,
    val mode22Params: Int,
)

/** One connection to one car: connect, find out what it supports, read values. */
class EcuSession(val link: EcuLink) {
    constructor(transport: CanTransport) : this(CanLink(transport))

    internal val ecu = EcuClient(link)
    private var batchSize = 6
    private var availableById: Map<String, Parameter> = emptyMap()

    /** Timing and protocol breakdown of the most recent [sample] call. */
    @Volatile var lastSampleStats: SampleStats? = null
        private set

    var info: EcuInfo? = null
        private set

    suspend fun connect(): EcuInfo {
        open()
        return identify()
    }

    /** Opens the adapter only. */
    suspend fun open() = link.open()

    /** Asks the car who it is. Throws [NoEcuAnswerException] if nothing answers, so the caller can wait and retry. */
    suspend fun identify(): EcuInfo {
        val pids = Obd2.supportedPids(ecu)
        if (pids.isEmpty()) throw NoEcuAnswerException()
        val vin = runCatching { Obd2.readVin(ecu) }.getOrNull()
        val vehicle = VehicleDetector.detect(vin)

        // 2022+ WRX (RH850): no SSM and no UDS on 0x7E0 (OBD-II only there); go straight to its own
        // UDS address (0x7A2 -> 0x7AA) for both calibration ID (22 F194) and SUBUDS ECU ID (22 F182).
        if (vehicle.platform == Platform.WRX_VB) {
            val calId = runCatching { Rh850Flasher.readCalId(link) }.getOrNull()
            val udsId = runCatching {
                SubUds.identify(EcuClient(link, SubUds.RH850_TESTER_ID, SubUds.RH850_ECU_ID))
            }.getOrNull()
            return EcuInfo(
                transportName = link.displayName,
                vin = vin,
                romId = null,
                ssmInitHex = null,
                supportedPids = pids,
                calId = calId,
                udsEcuId = udsId,
            ).also { info = it }
        }

        // Confirmed non-Subaru VIN: skip Subaru-specific SSM / UDS probes entirely.
        if (vehicle.platform == Platform.OTHER) {
            return EcuInfo(
                transportName = link.displayName,
                vin = vin,
                romId = null,
                ssmInitHex = null,
                supportedPids = pids,
            ).also { info = it }
        }

        // 2015–2021 Subaru (or VIN unreadable): try UDS 22 F182 first (~20 ms) with one retry on
        // miss so a transient Bluetooth packet drop right after connect doesn't lose all SUBUDS
        // channels. Only fall back to SSM 0xBF if UDS still didn't answer.
        val udsId = runCatching { SubUds.identify(ecu, IDENTIFY_PROBE_TIMEOUT_MS) }.getOrNull()
            ?: run {
                kotlinx.coroutines.delay(80)
                runCatching { SubUds.identify(ecu, IDENTIFY_PROBE_TIMEOUT_MS) }.getOrNull()
            }
        val ssm = if (udsId == null) {
            runCatching { Ssm.init(ecu, IDENTIFY_PROBE_TIMEOUT_MS) }.getOrNull()
        } else {
            null
        }
        val looksLikeOlderSubaru = ssm != null || udsId != null || vehicle.platform.isSubaru
        val calId = if (looksLikeOlderSubaru) {
            // Try standard OBD-II Mode 09 PID 04 first (~20 ms); only fall back to SSM 0xA0 ROM
            // probing when Mode 09 PID 04 doesn't answer (e.g. older ECUs or SimulatedEcu).
            runCatching { Obd2.readCalId(ecu) }.getOrNull()
                ?: runCatching { readCalId() }.getOrNull()
        } else {
            null
        }
        return EcuInfo(
            transportName = link.displayName,
            vin = vin,
            romId = ssm?.romId,
            ssmInitHex = ssm?.rawHex,
            supportedPids = pids,
            calId = calId,
            udsEcuId = udsId,
        ).also { info = it }
    }

    /**
     * Which known WRX calibration the ECU runs: reads the 8-character ID at each known location
     * (a few small SSM memory reads, read-only). Needed because RAM addresses differ per ROM.
     * Stops immediately if SSM 0xA0 times out or is refused so UDS-only ECUs don't wait through
     * every address.
     */
    private suspend fun readCalId(): String? {
        for ((address, ids) in SsmAddressBook.calIdAddresses.entries.groupBy({ it.value }, { it.key })) {
            val bytes = try {
                Ssm.readBlock(ecu, address, 8, IDENTIFY_PROBE_TIMEOUT_MS)
            } catch (_: IsoTpException) {
                break
            } ?: break
            val text = String(bytes, Charsets.US_ASCII)
            if (text in ids) return text
        }
        return null
    }

    private companion object {
        const val IDENTIFY_PROBE_TIMEOUT_MS = 500L
    }

    suspend fun disconnect() {
        runCatching { stopFastLogging() }
        subUdsPeriodic.cancelOverflow()
        link.close()
    }

    /**
     * The right kind of car for a ROM backup: a 2015–2021 Subaru, or a 2022+ (RH850) one whose live
     * calibration ID is recognised (set by [identify]) — that read goes through SecurityAccess rather
     * than the unlock-free SSM reads 2015–2021 use, so an unrecognised calibration has no key to use.
     * Says nothing about the link; see [canReadRom] for the check the UI/[backupRom] actually gate on.
     */
    private val isRomReadableCar: Boolean
        get() = info?.isSubaruEcu == true ||
            info?.vehicle?.platform == Platform.BRZ_GEN1 ||
            (info?.vehicle?.platform == Platform.WRX_VB && info?.calId != null)

    /** ROM backup: the right car (see [isRomReadableCar]) over a link allowed to read it — any wired cable, or an OBDX Pro VX. */
    val canReadRom: Boolean get() = isRomReadableCar && link.canReadRom

    /**
     * The bootloader unlock profile RayTuned knows for this car's calibration, or null if its
     * CalID isn't catalogued (unsupported year/ECU, or the ROM couldn't be identified).
     */
    val engineSecurityProfile: EngineProfile? get() = EngineProfile.forCalId(info?.calId)

    /**
     * Runs the SecurityAccess (UDS 0x27) seed/key handshake at [level] so a bootloader-protected
     * read or write can proceed. Uses [engineSecurityProfile] (detected from the CalID) unless
     * [profileOverride] is given — for a bench rig that doesn't echo a real calibration ID (your
     * own test ECU/emulator, say), where the operator knows what it actually is even though
     * RayTuned's automatic detection can't. Throws [SecurityAccessException] if there's no
     * profile to use, it has no key for [level], or the ECU rejects the computed key.
     *
     * [target] is which EcuClient the handshake goes to: this session's own (0x7E0/0x7E8, the
     * 2015–2021 default) unless given — a 2022+ (RH850) car's SecurityAccess lives on its own engine
     * address (0x7A2/0x7AA) instead, so [Rh850Flasher] passes that one explicitly.
     */
    suspend fun unlockEngineSecurity(level: Int = 1, profileOverride: EngineProfile? = null, target: EcuClient = ecu) {
        val profile = profileOverride ?: engineSecurityProfile
            ?: throw SecurityAccessException("RayTuned doesn't have a SecurityAccess key for this ECU's calibration (${info?.calId ?: "unknown"}).")
        val key = profile.keysByLevel[level]
            ?: throw SecurityAccessException("No level-$level key catalogued for ${profile.name}.")
        val algorithm = when (profile.cipher) {
            EngineCipher.FEISTEL -> FeistelCipher(key, level)
            EngineCipher.AES_ECB -> AesSeedKey(key)
        }
        SecurityAccess.unlock(target, level, algorithm)
    }

    /**
     * Reads the ROM twice and compares (read-only). 2015–2021: tries the plain live SSM read first
     * ([RomReader.backup], no unlock needed) — some of these ECUs refuse that outright, in which case
     * [HitachiBootloaderReader.backup] (SecurityAccess + UDS bootloader) is tried instead. 2022+
     * (RH850, SecurityAccess level 5 + the central gateway): see [Rh850Flasher.backup] — NEVER RUN ON
     * REAL HARDWARE.
     */
    suspend fun backupRom(onNote: (String) -> Unit = {}, onProgress: (String, Double) -> Unit = { _, _ -> }): RomBackup {
        if (!isRomReadableCar) {
            val why = if (info?.vehicle?.platform == Platform.WRX_VB) "this car's calibration isn't recognised" else "this car isn't a Subaru RayTuned knows"
            throw RomReadException("ROM backup only works on a Subaru WRX RayTuned knows ($why), so nothing was read.")
        }
        if (!link.canReadRom) throw RomReadException("Reading the ROM needs a wired cable or an OBDX Pro VX, not a plain Bluetooth adapter.")
        stopFastLogging()
        if (info?.vehicle?.platform == Platform.WRX_VB) return Rh850Flasher.backup(this, onNote, onProgress)
        if (info?.vehicle?.platform == Platform.BRZ_GEN1) return DensoSh72531Reader.backup(this, onNote, onProgress)
        return try {
            RomReader.backup(ecu, onNote, onProgress)
        } catch (e: RomReadException) {
            if (!e.sidRefused) throw e
            HitachiBootloaderReader.backup(this, onNote, onProgress)
        }
    }

    suspend fun readDiagnostics(): DiagnosticReport {
        stopFastLogging()
        return Diagnostics.read(ecu, info?.supportedPids ?: emptySet())
    }

    suspend fun clearCodes(): ClearResult {
        stopFastLogging()
        return Diagnostics.clear(ecu)
    }

    /**
     * Every SUBUDS logger parameter (all ECUs); [availableParams] offers the ones listed for this ECU's
     * ID. Set before [identify]. Works over cables and Bluetooth (ELM adapters keep reads to one frame).
     */
    var subUdsDefinitions: List<SubUdsParam> = emptyList()
    private val subUdsReadTimeoutMs: Long get() = if (link.wired) 200L else 350L
    private val subUdsLazy = lazy {
        SubUdsReader(ecu, if (link.singleFrameReadsOnly) 3 else SubUds.MAX_DIDS, subUdsReadTimeoutMs)
    }
    private val subUds: SubUdsReader by subUdsLazy
    /** High-speed UDS 0x2A streamer on CAN IDs 0x771..0x77F (100 Hz on SH7254x ECUs over DVI). */
    private val subUdsPeriodic = SubUdsPeriodicReader(ecu, link) {
        if (info?.vehicle?.platform == Platform.BRZ_GEN1) {
            SecurityAccess.unlock(ecu, DensoSh72531Reader.SECURITY_LEVEL, com.raytunes.rom.DensoSh72531SeedKey)
        } else {
            unlockEngineSecurity(level = 5)
        }
    }
    /** Selection permanently refused by the ECU for 0x2A (e.g. unsupported NRC, too many PDIDs). */
    private var periodicFailedFor: List<SubUds.Need>? = null
    /** Cooldown timestamp after a transient 0x2A interruption (e.g. app backgrounded); auto-resumes afterwards. */
    private var periodicRetryAfterMs: Long = 0L
    /** 2022+ (RH850): the same SUBUDS requests, sent to that ECU's own UDS address (0x7A2 -> 0x7AA). */
    private val subUdsRh850Lazy = lazy {
        SubUdsReader(
            EcuClient(link, SubUds.RH850_TESTER_ID, SubUds.RH850_ECU_ID),
            if (link.singleFrameReadsOnly) 3 else SubUds.MAX_DIDS,
            subUdsReadTimeoutMs,
        )
    }
    private val subUdsRh850: SubUdsReader by subUdsRh850Lazy

    /** Status message for the Console when UDS 0x2A periodic fast logging starts or falls back. */
    @Volatile var fastLoggingStatus: String? = null
        private set
    private var lastFastLoggingPlan: String? = null

    /** Cleanly stop UDS 0x2A periodic streaming (2A 04 + 2C 03 + 10 01) before ROM/DTC ops or disconnect. */
    suspend fun stopFastLogging() {
        if (subUdsPeriodic.isActive) {
            subUdsPeriodic.stop()
            lastFastLoggingPlan = null
            if (subUdsLazy.isInitialized()) subUds.reset()
        }
    }

    /**
     * Runs the read-only UDS 0x2A + 1-frame SUBUDS speed probe against the first available SUBUDS
     * RAM address on this car. If the ECU gates 0x2A behind SecurityAccess (NRC 0x33) and we have
     * a known engine key profile for this calibration, tries unlocking in Extended Session (10 03)
     * and returns to Default Session (10 01) afterwards. Resets [SubUdsReader] so normal logging
     * defines cleanly.
     */
    suspend fun probeFastLogging(available: List<Parameter>): List<String> {
        stopFastLogging()
        val cur = info
        val subUdsParams = available.filter { it.source is ParamSource.SubUds }
        val maskedVin = cur?.vin?.let { if (it.length == 17) it.take(11) + "******" else it } ?: "unavailable"
        val header = mutableListOf(
            "RayTuned Fast Logging Probe",
            "Vehicle: ${cur?.vehicle?.name ?: "Unknown"} (${cur?.vehicle?.platform?.name ?: "UNKNOWN"})",
            "VIN: $maskedVin",
            "CalID: ${cur?.calId ?: "none"} | SSM ROM ID: ${cur?.romId ?: "none"} | UDS ECU ID: ${cur?.udsEcuId ?: "none"}",
            "Adapter: ${link.displayName} (wired=${link.wired}, singleFrame=${link.singleFrameReadsOnly})",
            "SUBUDS Params Matched: ${subUdsParams.size}",
        )

        val sample = subUdsParams.firstOrNull()
        if (sample == null) {
            // Even without matched SUBUDS definitions, still probe whether 0x2A is implemented.
            val stopResp = runCatching {
                ecu.request(byteArrayOf(0x10, 0x03), 500)
                ecu.request(byteArrayOf(0x2A, 0x04), 500)
            }.getOrNull()
            runCatching { ecu.request(byteArrayOf(0x10, 0x01), 400) }
            header += "Probe 0x2A (no SUBUDS match): 2A04->${stopResp?.joinToString("") { "%02X".format(it) } ?: "timeout"}"
            header += "Note: Tap Tune -> Update SUBUDS to download BRZ/86 (H4NA) definitions if not installed."
            return header
        }

        val src = sample.source as ParamSource.SubUds
        val isRh850 = isRh850Address(src.address)
        val isBrzGen1 = cur?.vehicle?.platform == Platform.BRZ_GEN1
        val target = if (isRh850) EcuClient(link, SubUds.RH850_TESTER_ID, SubUds.RH850_ECU_ID) else ecu
        val unlockLevels = if (isBrzGen1) listOf(DensoSh72531Reader.SECURITY_LEVEL) else listOf(5, 3, 1)
        val tryUnlock: (suspend (Int) -> String?)? = when {
            isBrzGen1 -> { level ->
                try {
                    SecurityAccess.unlock(target, level, com.raytunes.rom.DensoSh72531SeedKey)
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
            }
            !isRh850 && engineSecurityProfile != null -> { level ->
                try {
                    unlockEngineSecurity(level = level, target = target)
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
            }
            else -> null
        }
        val probeLines = SubUds.probeFastLogging(
            target, link, src.address, src.length,
            tryUnlock = tryUnlock,
            unlockLevels = unlockLevels,
        )
        if (subUdsLazy.isInitialized()) subUds.reset()
        if (subUdsRh850Lazy.isInitialized()) subUdsRh850.reset()
        return header + probeLines
    }

    /** Why the last SUBUDS read failed, or null while it works (for the console). */
    var subUdsProblem: String? = null
        private set

    /**
     * Subaru mode-22 logging values (subaru-dit-defs FA24DIT_LHBKC40M CSVs by Jengacat, GPL-3.0).
     * Set before [identify]. Full set on a 2022+ (RH850) car; the public-Subaru-DID subset on a
     * 2015-2021 (SH7254x) one, which the author says also answers mode 22.
     */
    var fa24Dids: List<Fa24Did> = emptyList()

    /**
     * Picked once the car is known: the RH850 takes mode 22 on its own address (0x7A2); the SH7254x
     * has no separate gateway, so it answers on the address already used for SSM/OBD.
     */
    private val mode22Lazy = lazy {
        if (info?.vehicle?.platform == Platform.WRX_VB) Mode22Reader(link, SubUds.RH850_TESTER_ID, SubUds.RH850_ECU_ID)
        else Mode22Reader(link, ecu.requestId, ecu.responseId)
    }
    private val mode22: Mode22Reader by mode22Lazy

    /** Why the last mode-22 read failed, or null while it works (for the console). */
    var mode22Problem: String? = null
        private set

    /** Which address the ECU answers mode 22 on, once found. */
    val mode22Route: String? get() = if (mode22Lazy.isInitialized()) mode22.routeName else null

    /** Calibration ID -> stock ECU ID table (`assets/ecu-ids.csv`), set before [identify]. */
    var ecuIdTable: EcuIdTable = EcuIdTable.EMPTY

    /** Result of matching this car against [subUdsDefinitions] in [availableParams]. */
    @Volatile var ecuMatch: EcuMatch? = null
        private set

    /** True only after [com.raytunes.protocol.FlexFuel.detect] confirmed flex fuel on this connection. */
    @Volatile var flexFuelSupported: Boolean = false

    fun availableParams(): List<Parameter> {
        val supported = info?.supportedPids ?: return emptyList()
        val standard = StandardParams.all.filter { StandardParams.isAvailable(it, supported, info?.romId, info?.calId) }
        // SUBUDS values are matched by ECU ID (or by calibration ID when a tune shifted the ECU ID).
        val match = when {
            info?.isSubaruEcu == true || info?.udsEcuId != null -> EcuMatch.find(
                subUdsDefinitions,
                ecuIdTable,
                info?.romId ?: info?.udsEcuId,
                info?.calId,
            )
            else -> null
        }
        ecuMatch = match
        val ram = if (match != null && match.found) {
            SubUdsDefinitions.forEcu(subUdsDefinitions, match.ecuId)
        } else {
            emptyList()
        }
        // Only add flex fuel SUBUDS channels when flex fuel passed detection AND normal SUBUDS
        // channels exist (so filterLoggingParams never hides standard channels).
        val isBrz = LaunchControlKind.isBrzPlatform(info?.vehicle?.platform, info?.calId)
        val flexParams = if (flexFuelSupported && ram.isNotEmpty()) FlexFuelParams.forPlatform(isBrz) else emptyList()
        val mode22Params = when (info?.vehicle?.platform) {
            Platform.WRX_VB -> Fa24Dids.params(fa24Dids)
            Platform.WRX_VA, Platform.WRX_VA_LATE, Platform.FORESTER_XT_SJ, Platform.LEVORG_VM -> Fa24Dids.paramsGeneric(fa24Dids)
            else -> emptyList()
        }
        val all = standard + ram + flexParams + mode22Params
        availableById = all.associateBy { it.id }
        return all
    }

    /**
     * Expand derived parameters to include their inputs, preferring each input's SUBUDS (RAM) twin
     * when this car exposes it — so selecting e.g. AFR or Total Fuel Trim doesn't silently pull in
     * extra OBD-II Mode 01 round-trips per sample.
     */
    private fun resolveNeeded(selected: List<Parameter>): Pair<List<Parameter>, Map<String, String>> {
        val result = LinkedHashMap<String, Parameter>()
        val aliases = HashMap<String, String>() // obdInputId -> subudsId
        val avail = availableById
        fun add(p: Parameter) {
            val s = p.source
            if (s is ParamSource.Derived) {
                s.inputs.forEach { inputId ->
                    val twinId = SubUdsDefinitions.subudsTwinId(inputId)
                    val twin = twinId?.let { avail[it] }
                    if (twin != null) {
                        aliases[inputId] = twin.id
                        add(twin)
                    } else {
                        StandardParams.get(inputId)?.let { add(it) }
                    }
                }
            }
            result[p.id] = p
        }
        selected.forEach { add(it) }
        return result.values.toList() to aliases
    }

    /** Read one sample of every selected parameter. Fewer parameters = faster samples. */
    suspend fun sample(selected: List<Parameter>): Map<String, Double> {
        val tSample0 = System.nanoTime()
        val (needed, inputAliases) = resolveNeeded(selected)
        val pids = needed.mapNotNull { (it.source as? ParamSource.Obd)?.pid }.distinct()
        val subUdsList = needed.filter { it.source is ParamSource.SubUds }
        val mode22Wanted = needed.count { it.source is ParamSource.Did }

        // Fast path: when every selected value comes from SH7254x SUBUDS RAM and the link supports a
        // dedicated 0x771 periodic channel (OBDX Pro VX DVI), stream over UDS 0x2A at up to 100 Hz.
        val shNeeds = if (pids.isEmpty() && mode22Wanted == 0 && subUdsList.isNotEmpty() && link.supportsPeriodicStream && engineSecurityProfile != null) {
            val allNeeds = subUdsList.map { p -> (p.source as ParamSource.SubUds).let { SubUds.Need(p.id, it.address, it.length) } }
            if (allNeeds.none { isRh850Address(it.address) }) allNeeds else null
        } else null

        val nowMs = System.currentTimeMillis()
        if (shNeeds != null && shNeeds != periodicFailedFor && nowMs >= periodicRetryAfterMs) {
            val tSub0 = System.nanoTime()
            try {
                val got = subUdsPeriodic.read(shNeeds)
                val subUdsMs = (System.nanoTime() - tSub0) / 1e6
                val values = mutableMapOf<String, Double>()
                subUdsList.forEach { p -> got[p.id]?.let { values[p.id] = p.decode(it) } }
                inputAliases.forEach { (obdId, subId) ->
                    if (obdId !in values) values[subId]?.let { values[obdId] = it }
                }
                for (p in needed) {
                    val s = p.source
                    if (s is ParamSource.Derived) {
                        val inputs = s.inputs.map { values[it] }
                        if (inputs.all { it != null }) values[p.id] = s.compute(inputs.map { it!! })
                    }
                }
                subUdsProblem = null
                periodicRetryAfterMs = 0L
                val planSummary = subUdsPeriodic.lastPlanSummary
                if (planSummary != lastFastLoggingPlan || fastLoggingStatus == null) {
                    lastFastLoggingPlan = planSummary
                    fastLoggingStatus = "Fast logging (UDS 0x2A on 0x77x): active ($planSummary)"
                }
                lastSampleStats = SampleStats(
                    totalMs = (System.nanoTime() - tSample0) / 1e6,
                    obdMs = 0.0,
                    obdPids = 0,
                    obdBatchSize = batchSize,
                    subUdsMs = subUdsMs,
                    subUdsParams = subUdsList.size,
                    subUdsPlan = planSummary,
                    subUdsTiming = null,
                    subUdsRetries = 0,
                    subUdsRetryReason = null,
                    mode22Ms = 0.0,
                    mode22Params = 0,
                )
                return values
            } catch (e: CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                subUdsPeriodic.cancelOverflow()
                lastFastLoggingPlan = null
                throw e
            } catch (e: Exception) {
                runCatching { subUdsPeriodic.stop() }
                if (subUdsLazy.isInitialized()) subUds.reset()
                lastFastLoggingPlan = null
                // Transient interruptions (background pause, missed keep-alive, temporary ISO-TP timeout)
                // should auto-resume 0x2A after a brief cooldown instead of permanently falling back to 0x22.
                val transient = e is PeriodicStreamInterruptedException || e is IsoTpException
                if (transient) {
                    periodicRetryAfterMs = System.currentTimeMillis() + 3000L
                    fastLoggingStatus = "Fast logging (UDS 0x2A): ${e.message ?: e.javaClass.simpleName} — using 0x22 temporarily, will auto-resume"
                } else {
                    periodicFailedFor = shNeeds
                    fastLoggingStatus = "Fast logging (UDS 0x2A): ${e.message ?: e.javaClass.simpleName} — using 0x22 polling"
                }
            }
        } else if (subUdsPeriodic.isActive && shNeeds == null) {
            // Selection now includes non-periodic params (e.g. OBD/Mode22): cleanly stop 0x2A before polling.
            stopFastLogging()
        }

        val tObd0 = System.nanoTime()
        val raw = mutableMapOf<Int, ByteArray>()
        for (chunk in pids.chunked(batchSize)) {
            val got = Obd2.readPids(ecu, chunk)
            // Some ECUs only answer the first PID of a batch; fall back to one at a time.
            if (chunk.size > 1 && got.size <= 1) batchSize = 1
            raw.putAll(got)
        }
        val obdMs = if (pids.isEmpty()) 0.0 else (System.nanoTime() - tObd0) / 1e6

        val values = mutableMapOf<String, Double>()
        for (p in needed) {
            val s = p.source
            if (s is ParamSource.Obd) raw[s.pid]?.let { values[p.id] = p.decode(it) }
        }

        val subUdsWanted = subUdsList.size
        val tSub0 = System.nanoTime()
        val subTiming = readSubUds(needed, values)
        val subUdsMs = if (subUdsWanted == 0) 0.0 else (System.nanoTime() - tSub0) / 1e6

        val tM220 = System.nanoTime()
        readMode22(needed, values)
        val mode22Ms = if (mode22Wanted == 0) 0.0 else (System.nanoTime() - tM220) / 1e6

        // Populate aliased input keys so Derived formulas (and LogWriter columns) see their inputs
        // from SUBUDS without needing an extra OBD round-trip.
        inputAliases.forEach { (obdId, subId) ->
            if (obdId !in values) values[subId]?.let { values[obdId] = it }
        }
        for (p in needed) {
            val s = p.source
            if (s is ParamSource.Derived) {
                val inputs = s.inputs.map { values[it] }
                if (inputs.all { it != null }) values[p.id] = s.compute(inputs.map { it!! })
            }
        }

        val shReader = if (subUdsLazy.isInitialized()) subUds else null
        val rhReader = if (subUdsRh850Lazy.isInitialized()) subUdsRh850 else null
        val retries = (shReader?.lastReadRetries ?: 0) + (rhReader?.lastReadRetries ?: 0)
        val retryReason = shReader?.lastRetryReason ?: rhReader?.lastRetryReason
        val planSummary = listOfNotNull(
            shReader?.lastPlanSummary?.takeIf { needed.any { p -> (p.source as? ParamSource.SubUds)?.let { !isRh850Address(it.address) } == true } },
            rhReader?.lastPlanSummary?.takeIf { needed.any { p -> (p.source as? ParamSource.SubUds)?.let { isRh850Address(it.address) } == true } },
        ).joinToString("+").ifEmpty { null }
        lastSampleStats = SampleStats(
            totalMs = (System.nanoTime() - tSample0) / 1e6,
            obdMs = obdMs,
            obdPids = pids.size,
            obdBatchSize = batchSize,
            subUdsMs = subUdsMs,
            subUdsParams = subUdsWanted,
            subUdsPlan = planSummary,
            subUdsTiming = subTiming,
            subUdsRetries = retries,
            subUdsRetryReason = retryReason,
            mode22Ms = mode22Ms,
            mode22Params = mode22Wanted,
        )
        return values
    }

    /** Subaru RAM values over SUBUDS: one read of all of them per sample. */
    private suspend fun readSubUds(needed: List<Parameter>, values: MutableMap<String, Double>): IsoTpTiming? {
        val wanted = needed.filter { it.source is ParamSource.SubUds }
        if (wanted.isEmpty()) return null
        val needs = wanted.map { p -> (p.source as ParamSource.SubUds).let { SubUds.Need(p.id, it.address, it.length) } }
        return try {
            // RH850 (2022+) addresses go to that ECU's own address; SH7254x ones to the usual engine IDs.
            val (rh850, sh) = needs.partition { isRh850Address(it.address) }
            val got = subUds.read(sh) + subUdsRh850.read(rh850)
            wanted.forEach { p -> got[p.id]?.let { values[p.id] = p.decode(it) } }
            subUdsProblem = null
            link.lastTiming
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            // Transport died (e.g. USB cable unplugged or Bluetooth dropped): let the poll loop disconnect cleanly.
            throw e
        } catch (e: Exception) {
            subUdsProblem = e.message ?: e.javaClass.simpleName
            null
        }
    }

    /** 2022+ WRX values over UDS mode 22. */
    private suspend fun readMode22(needed: List<Parameter>, values: MutableMap<String, Double>) {
        val wanted = needed.filter { it.source is ParamSource.Did }
        if (wanted.isEmpty()) return
        try {
            val got = mode22.read(wanted.map { (it.source as ParamSource.Did).let { s -> s.did to s.length } }.distinct())
            wanted.forEach { p -> got[(p.source as ParamSource.Did).did]?.let { values[p.id] = p.decode(it) } }
            mode22Problem = if (got.isEmpty()) "the ECU answered none of the selected values" else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            throw e
        } catch (e: Exception) {
            mode22Problem = e.message ?: e.javaClass.simpleName
        }
    }
}
