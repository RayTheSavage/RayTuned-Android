package com.raytunes

import com.raytunes.rom.RomLayout
import com.raytunes.rom.RomLayouts
import com.raytunes.session.Rh850Flasher
import com.raytunes.vehicle.Platform
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.provider.OpenableColumns
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialProber
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.raytunes.diagnostics.ClearResult
import com.raytunes.diagnostics.DiagnosticReport
import com.raytunes.diagnostics.Diagnostics
import com.raytunes.logging.DataLogger
import com.raytunes.logging.LogWriter
import com.raytunes.params.DisplayUnit
import com.raytunes.params.Parameter
import com.raytunes.params.Quantity
import com.raytunes.params.StandardParams
import com.raytunes.session.DensoSh72531Flasher
import com.raytunes.session.EcuInfo
import com.raytunes.session.EcuSession
import com.raytunes.session.EngineFlasher
import com.raytunes.session.NoEcuAnswerException
import com.raytunes.session.RomReader
import com.raytunes.session.SubaruEcuFlasher
import com.raytunes.session.WritePreflight
import com.raytunes.rom.FlashRegion
import com.raytunes.rom.RomFiles
import com.raytunes.rom.RomImportResult
import com.raytunes.rom.RomImporter
import com.raytunes.rom.RomMetadata
import com.raytunes.rom.RomMetadataStore
import com.raytunes.params.LoggingLayout
import com.raytunes.params.EcuIdTable
import com.raytunes.params.EcuMatch
import com.raytunes.params.SubUdsDefinitions
import com.raytunes.params.SubUdsParam
import com.raytunes.params.SubUdsStore
import com.raytunes.params.Fa24Dids
import com.raytunes.protocol.FlexFuel
import com.raytunes.protocol.FlexFuelParams
import com.raytunes.protocol.LaunchControlKind
import com.raytunes.protocol.LaunchRpm
import com.raytunes.protocol.LaunchRpmBrz
import com.raytunes.protocol.LaunchRpmMaps
import com.raytunes.protocol.Obd2
import com.raytunes.rom.Ssm4Cipher
import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import com.raytunes.definitions.DefinitionSet
import com.raytunes.definitions.DefinitionStore
import com.raytunes.definitions.layout
import com.raytunes.rom.RomStatus
import com.raytunes.rom.RomVerifier
import com.raytunes.rom.StockRomList
import com.raytunes.sim.SimulatedRom
import com.raytunes.rom.StockTrust
import com.raytunes.transport.CanLink
import com.raytunes.transport.EcuLink
import com.raytunes.transport.Elm327Link
import com.raytunes.transport.ObdxVxLink
import com.raytunes.transport.OpenPort2Transport
import com.raytunes.session.RomBackup
import com.raytunes.transport.SlcanTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** WaitingForCar: the adapter is open, but the car hasn't answered yet (it keeps asking every few seconds). */
enum class ConnectionState { Disconnected, Connecting, WaitingForCar, Connected }
enum class TransportChoice { OpenPort, ObdxVxUsb, Bluetooth }

/** ROM backup on the Tune tab (wired cables only). */
data class RomBackupState(
    val busy: Boolean = false,
    /** What it's doing now, e.g. "Reading again to check". */
    val label: String? = null,
    val progress: Double = 0.0,
    val eta: String? = null,
    val message: String? = null,
    /** True = finished fine, false = failed or needs attention, null = nothing yet. */
    val ok: Boolean? = null,
    /** The file just saved. */
    val file: File? = null,
)

/**
 * ROM write (bench ECU only — see EngineFlasher.WRITE_ENABLED). Writes a ROM over the
 * bootloader, then reads it back and compares, same as a backup.
 */
data class RomWriteState(
    val busy: Boolean = false,
    /** What it's doing now: "Writing", "Reading back to check". */
    val label: String? = null,
    val progress: Double = 0.0,
    val eta: String? = null,
    val message: String? = null,
    /** True = written and read back identical, false = failed or didn't match, null = nothing yet. */
    val ok: Boolean? = null,
    /** The file that was written. */
    val file: File? = null,
    /** One-shot flag to show the post-flash key-cycle popup until the user taps Done. */
    val showKeyCycleDialog: Boolean = false,
)

data class BtDevice(val name: String, val address: String)

/** Table viewer (Tune tab): a ROM file opened read-only with its imported definition. */
data class ViewerState(
    val busy: Boolean = false,
    val romName: String? = null,
    val calId: String? = null,
    val definition: String? = null,
    /** (category, table name) for every table that can be shown. */
    val tables: List<Pair<String, String>> = emptyList(),
    val message: String? = null,
    /** Switch edits made this session (DTC enable/disable, etc.) that haven't been saved to a new file yet. */
    val pendingChanges: Int = 0,
    /** Bumped on every edit, so the UI re-reads the table it's showing instead of a cached value. */
    val editVersion: Int = 0,
    val editMessage: String? = null,
)

/** MAF scaling assistant (Tune tab). */
data class MafAssistState(
    val busy: Boolean = false,
    val romName: String? = null,
    val logCount: Int = 0,
    val result: com.raytunes.logging.MafAssist.Result? = null,
    /** A MAF correction already applied, if known. RayTuned records nothing in the ROM, so this is null. */
    val intakeNowPct: Double? = null,
    /** What to set the intake feature's MAF correction to, %, from the average error. */
    val intakeSuggestedPct: Double? = null,
    val message: String? = null,
)

/** A saved ROM backup, and whether the table tools can use it. */
data class RomChoice(
    val file: File,
    /** Calibration ID, e.g. LF75300H, if found. */
    val calId: String?,
    /** An imported definition matches it: tables can be read. */
    val hasDefinition: Boolean,
    /** The simulator's made-up practice ROM: it has no real tables. */
    val practice: Boolean,
) {
    val note: String get() = when {
        practice -> "Simulator practice ROM (made up, no real tables)"
        hasDefinition -> "${calId ?: "ROM"} · definition imported"
        calId != null -> "$calId · no definition imported yet"
        else -> "Unknown ROM · no matching definition"
    }
}

/** One imported ROM definition, for display. */
data class DefinitionRow(val xmlId: String, val summary: String, val tables: Int, val checksumKnown: Boolean)

/** Status of the SUBUDS RAM logger definitions (DIT_Logger_SUBUDS.xml). */
data class SubUdsInfo(
    val paramCount: Int = 0,
    val ecuCount: Int = 0,
    val source: String = SubUdsStore.SOURCE_BUILT_IN,
    val updatedAt: String? = null,
    val hasOverride: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
    val error: Boolean = false,
)

/** What's been imported on the Tune tab. */
data class DefinitionsInfo(
    val roms: List<DefinitionRow> = emptyList(),
    val bases: List<String> = emptyList(),
    /** Includes that ROM definitions need but nobody imported (usually 32BITBASE). */
    val missingIncludes: List<String> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    /** Set while "Download latest" is fetching from GitHub: (files done, files total). */
    val downloadProgress: Pair<Int, Int>? = null,
)

data class UiState(
    val connection: ConnectionState = ConnectionState.Disconnected,
    val transport: TransportChoice = TransportChoice.Bluetooth,
    /** A Tactrix OpenPort 2.0 is plugged in (beta driver). */
    val openPortPresent: Boolean = false,
    /** A USB-serial adapter (an OBDX Pro VX over its cable) is plugged in. */
    val usbVxPresent: Boolean = false,
    val btPermission: Boolean = false,
    val btEnabled: Boolean = false,
    val btDevices: List<BtDevice> = emptyList(),
    val btAddress: String? = null,
    /** True on a wired, trusted link: a raw-CAN cable, or an OBDX Pro VX over its own USB cable. Never on Bluetooth. */
    val canWriteTunes: Boolean = false,
    /** The ROM can be backed up: a wired raw-CAN cable, or an OBDX Pro VX over either Bluetooth or USB. */
    val canReadRom: Boolean = false,
    val romBackup: RomBackupState = RomBackupState(),
    /**
     * Connected to a Subaru RayTuned has a bootloader unlock key for, over a wired cable, and
     * writing is turned on (EngineFlasher.WRITE_ENABLED). Bench ECU only — see EngineFlasher.
     */
    val canWriteRom: Boolean = false,
    val romWrite: RomWriteState = RomWriteState(),
    /** Saved ROM backups, newest first. */
    val romFiles: List<File> = emptyList(),
    /** Sidecar ROM metadata (labels, notes, VIN) keyed by filename — never touches `.bin` files. */
    val romMetadata: Map<String, RomMetadata> = emptyMap(),
    /** Feedback message from the last "Import Tune (.bin)" action. */
    val romImportMessage: String? = null,
    val romImportOk: Boolean? = null,
    /** Latest battery voltage reading for Write / Recovery Flash confirmation dialogs, or null if unavailable. */
    val preflightVolts: Double? = null,
    val definitions: DefinitionsInfo = DefinitionsInfo(),
    val viewer: ViewerState = ViewerState(),
    val mafAssist: MafAssistState = MafAssistState(),
    val toast: String? = null,
    val ecuInfo: EcuInfo? = null,
    val ecuMatch: EcuMatch? = null,
    val available: List<Parameter> = emptyList(),
    /** Values shown on the Live screen (and logged), in the user's chosen order. */
    val selectedOrder: List<String> = emptyList(),
    /** Units the Live screen starts with, from its Units setting; a quantity that is not here is shown as decoded. */
    val defaultUnits: Map<Quantity, DisplayUnit> = emptyMap(),
    /** Units the Live screen shows now: the defaults, until a tap on a card changes one. */
    val units: Map<Quantity, DisplayUnit> = emptyMap(),
    val live: Map<String, Double> = emptyMap(),
    /** Lowest and highest value seen since connecting (or since Reset). */
    val liveMin: Map<String, Double> = emptyMap(),
    val liveMax: Map<String, Double> = emptyMap(),
    val sampleRateHz: Double = 0.0,
    val logging: Boolean = false,
    val loggingFile: String? = null,
    val samplesLogged: Int = 0,
    val logFiles: List<File> = emptyList(),
    val console: List<String> = emptyList(),
    val showTraffic: Boolean = false,
    val error: String? = null,
    val diagnostics: DiagnosticReport? = null,
    val codesBusy: Boolean = false,
    val codesMessage: String? = null,
    val subUds: SubUdsInfo = SubUdsInfo(),
    val fastProbe: FastProbeState = FastProbeState(),
    val launchControl: LaunchControlState = LaunchControlState(),
    val flexFuel: FlexFuelState = FlexFuelState(),
) {
    val selectedIds: Set<String> get() = selectedOrder.toSet()

    /** Selected parameters in display order. */
    val selectedParams: List<Parameter>
        get() = selectedOrder.mapNotNull { id -> available.firstOrNull { it.id == id } }
}

/** State of the read-only BRZ / 86 fast-logging probe test & shareable report. */
data class FastProbeState(
    val busy: Boolean = false,
    val report: String? = null,
    val error: String? = null,
)

/** Live state of the phone-adjustable Launch Control RPM feature (Kind B per-map or Kind A single). */
data class LaunchControlState(
    val busy: Boolean = false,
    val kind: LaunchControlKind? = null,
    val engineRunning: Boolean? = null,
    val speedKph: Double? = null,
    val message: String? = null,
    val error: Boolean = false,
)

/** Read-only Flex Fuel telemetry state (only populated when flex fuel passed detection). */
data class FlexFuelState(
    val supported: Boolean = false,
    val reading: FlexFuel.Reading? = null,
    val engineRunning: Boolean = false,
    /** True only after status 2 (sensor lost) persists >= 2 seconds to ignore brief CAN box restarts. */
    val lostWarningActive: Boolean = false,
    /** True on BRZ / FR-S / 86 (last byte is CAN box heard 0/1 instead of turbo CAN slot 0..3). */
    val isBrz: Boolean = false,
)

private data class Quad4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    val logger = DataLogger(File(app.getExternalFilesDir(null), "logs"))
    private val usbManager = app.getSystemService(Context.USB_SERVICE) as UsbManager
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss")

    @Volatile private var session: EcuSession? = null
    @Volatile private var pollJob: Job? = null
    @Volatile private var connectJob: Job? = null

    /**
     * Safety net for every background job: an unexpected error shows a message instead of closing the
     * app. If it was the connection or the live-data loop, the connection is closed cleanly too.
     */
    private val crashGuard = CoroutineExceptionHandler { ctx, e ->
        val msg = "Something went wrong: ${e.message ?: e.javaClass.simpleName}"
        appendConsole("Error: $msg")
        _state.update { it.copy(error = msg) }
        val job = ctx[Job]
        if (job != null && (job === pollJob || job === connectJob)) {
            viewModelScope.launch(Dispatchers.IO) { runCatching { teardown(msg) } }
        }
    }

    /**
     * SUBUDS logger parameters (subaru-dit-defs DIT_Logger_SUBUDS.xml by Jengacat, GPL-3.0).
     * Loaded from [subUdsStore] (override file if present, else bundled asset) off the main thread.
     */
    private val subUdsStore = SubUdsStore(app)
    @Volatile private var subUdsDefinitions: List<SubUdsParam> = emptyList()
    @Volatile private var subUdsLoaded = false
    @Volatile private var lastSubUdsProblem: String? = null
    @Volatile private var lastFastLoggingStatus: String? = null

    /** 2022+ WRX mode-22 values (subaru-dit-defs FA24DIT_LHBKC40M CSVs by Jengacat, GPL-3.0, in assets). */
    private val fa24Dids by lazy {
        runCatching {
            val assets = getApplication<Application>().assets
            Fa24Dids.parse(
                assets.open("FA24DIT_LHBKC40M_Torque.csv").bufferedReader().use { it.readText() },
                assets.open("FA24DIT_LHBKC40M_DIDs.csv").bufferedReader().use { it.readText() },
            )
        }.onFailure { appendConsole("Couldn't load the mode-22 logging list: ${it.message}") }.getOrDefault(emptyList())
    }
    @Volatile private var lastMode22Problem: String? = null

    /** Only one job talks to the ECU at a time. */
    private val bus = Mutex()

    /** Timer tab (0-60, 1/4 mile...). Car speed reaches it through the poll loop below. */
    val perf = com.raytunes.perf.PerfSession(app)
    /** Virtual Dyno (Perf tab). Live RPM/TPS/boost reach it through the poll loop below when armed. */
    val dyno = com.raytunes.perf.DynoSession(app)
    @Volatile private var writer: LogWriter? = null

    private val codesDir = File(app.getExternalFilesDir(null), "codes")
    private val prefs = app.getSharedPreferences("raytunes", Context.MODE_PRIVATE)

    private val definitionStore = DefinitionStore(app)
    @Volatile var definitionSet: DefinitionSet = DefinitionSet(emptyList())
        private set

    private companion object {
        const val KEY_LIVE_ORDER = "live_order"
        const val KEY_BT_ADDRESS = "bt_address"
        const val KEY_TRANSPORT = "transport"
        const val KEY_LIVE_UNITS = "live_units"
    }

    init {
        refreshLogs()
        refreshUsb()
        // Remember which interface was used last time.
        prefs.getString(KEY_TRANSPORT, null)
            ?.let { name -> TransportChoice.entries.firstOrNull { it.name == name } }
            ?.let { choice -> _state.update { it.copy(transport = choice) } }
        prefs.getStringSet(KEY_LIVE_UNITS, null)?.let { names ->
            val units = DisplayUnit.entries.filter { it.name in names }.associateBy { it.quantity }
            _state.update { it.copy(defaultUnits = units, units = units) }
        }
        refreshBluetooth()
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            reloadDefinitions(null)
            loadInitialSubUds()
        }
    }

    private fun loadInitialSubUds(): List<SubUdsParam> {
        val loaded = runCatching { subUdsStore.load(getApplication<Application>().assets) }
            .onFailure { appendConsole("Couldn't load the SUBUDS logger definition: ${it.message}") }
            .getOrNull()
        if (loaded != null) {
            subUdsDefinitions = loaded.params
            subUdsLoaded = true
            _state.update {
                it.copy(
                    subUds = SubUdsInfo(
                        paramCount = loaded.params.size,
                        ecuCount = loaded.ecuCount,
                        source = loaded.source,
                        updatedAt = loaded.updatedAt,
                        hasOverride = loaded.hasOverride,
                    ),
                )
            }
            return loaded.params
        }
        return emptyList()
    }

    private suspend fun applyLoadedSubUds(loaded: SubUdsStore.LoadedSubUds, message: String?, error: Boolean = false) {
        subUdsDefinitions = loaded.params
        subUdsLoaded = true
        _state.update {
            it.copy(
                subUds = SubUdsInfo(
                    paramCount = loaded.params.size,
                    ecuCount = loaded.ecuCount,
                    source = loaded.source,
                    updatedAt = loaded.updatedAt,
                    hasOverride = loaded.hasOverride,
                    busy = false,
                    message = message,
                    error = error,
                ),
            )
        }
        val s = session
        if (s != null && _state.value.connection == ConnectionState.Connected) {
            val available = bus.withLock {
                s.subUdsDefinitions = loaded.params
                LoggingLayout.filterLoggingParams(s.availableParams())
            }
            _state.update { st ->
                val kept = LoggingLayout.resolveLayout(
                    available,
                    st.selectedOrder.ifEmpty { loadSavedOrder() },
                    st.ecuInfo?.vehicle?.platform,
                )
                st.copy(available = available, selectedOrder = kept, ecuMatch = s.ecuMatch)
            }
            appendConsole("Reloaded SUBUDS definitions (${loaded.params.size} params across ${loaded.ecuCount} ECUs; ${available.size} available on this car).")
        }
    }

    fun updateSubUdsFromGitHub() {
        if (_state.value.subUds.busy) return
        _state.update { it.copy(subUds = it.subUds.copy(busy = true, message = "Checking GitHub for updates…", error = false)) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            when (val res = subUdsStore.checkAndUpdateFromGitHub()) {
                is SubUdsStore.UpdateResult.Updated -> {
                    val msg = "Updated from GitHub (${res.loaded.params.size} params across ${res.loaded.ecuCount} ECUs)."
                    appendConsole("SUBUDS definitions: $msg")
                    applyLoadedSubUds(res.loaded, message = msg, error = false)
                }
                SubUdsStore.UpdateResult.UpToDate -> {
                    _state.update {
                        it.copy(subUds = it.subUds.copy(busy = false, message = "Already up to date with GitHub.", error = false))
                    }
                }
                is SubUdsStore.UpdateResult.Failed -> {
                    appendConsole("SUBUDS update failed: ${res.message}")
                    _state.update {
                        it.copy(subUds = it.subUds.copy(busy = false, message = res.message, error = true))
                    }
                }
            }
        }
    }

    fun importSubUdsFile(uri: Uri) {
        if (_state.value.subUds.busy) return
        _state.update { it.copy(subUds = it.subUds.copy(busy = true, message = "Importing XML…", error = false)) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            val result = runCatching {
                val app = getApplication<Application>()
                val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > SubUdsStore.MAX_BYTES) {
                            throw IllegalArgumentException("File is too large (max ${SubUdsStore.MAX_BYTES / (1024 * 1024)} MB).")
                        }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                } ?: error("Couldn't open the selected file.")
                subUdsStore.importBytes(bytes)
            }
            result.onSuccess { loaded ->
                val msg = "Imported XML (${loaded.params.size} params across ${loaded.ecuCount} ECUs)."
                appendConsole("SUBUDS definitions: $msg")
                applyLoadedSubUds(loaded, message = msg, error = false)
            }.onFailure { e ->
                val msg = e.message ?: "Couldn't import SUBUDS XML."
                appendConsole("SUBUDS import failed: $msg")
                _state.update { it.copy(subUds = it.subUds.copy(busy = false, message = msg, error = true)) }
            }
        }
    }

    fun resetSubUdsToBuiltIn() {
        if (_state.value.subUds.busy) return
        _state.update { it.copy(subUds = it.subUds.copy(busy = true, message = "Restoring built-in definitions…", error = false)) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            val result = runCatching { subUdsStore.resetToBuiltIn(getApplication<Application>().assets) }
            result.onSuccess { loaded ->
                val msg = "Restored built-in definitions (${loaded.params.size} params across ${loaded.ecuCount} ECUs)."
                appendConsole("SUBUDS definitions: $msg")
                applyLoadedSubUds(loaded, message = msg, error = false)
            }.onFailure { e ->
                val msg = e.message ?: "Couldn't restore built-in definitions."
                appendConsole("SUBUDS reset failed: $msg")
                _state.update { it.copy(subUds = it.subUds.copy(busy = false, message = msg, error = true)) }
            }
        }
    }

    /** ROM backups read by the app (wired cables only). */
    private val romDir = File(app.getExternalFilesDir(null), "roms")
    private val romMetaStore = RomMetadataStore(File(romDir, "rom_metadata.tsv"))

    init {
        refreshRoms() // after romDir exists
    }

    // ---- ROM backup (read-only, wired cables only) -----------------------------------

    @Volatile private var backupJob: Job? = null
    @Volatile private var writeJob: Job? = null
    @Volatile private var romJobActive = false

    private val stockList: StockRomList by lazy {
        runCatching {
            StockRomList.parse(getApplication<Application>().assets.open("stock_roms.csv").bufferedReader().use { it.readText() })
        }.getOrDefault(StockRomList(emptyList()))
    }

    private val ecuIdTable: EcuIdTable by lazy {
        runCatching {
            EcuIdTable.parse(getApplication<Application>().assets.open("ecu-ids.csv").bufferedReader().use { it.readText() })
        }.getOrDefault(EcuIdTable.EMPTY)
    }

    fun refreshRoms() {
        _state.update { it.copy(romFiles = viewerFiles(), romMetadata = romMetaStore.loadAll()) }
    }

    fun updateRomMeta(file: File, label: String, notes: String) {
        val updated = romMetaStore.updateLabelAndNotes(file.name, label, notes)
        _state.update { it.copy(romMetadata = updated) }
    }

    /**
     * Imports an external `.bin` tune file (e.g. emailed by a tuner and saved in Downloads/Drive)
     * into RayTuned's `roms/` folder after validating its size, plaintext format, and calibration.
     */
    fun importRomFile(uri: Uri) {
        val app = getApplication<Application>()
        _state.update { it.copy(romImportMessage = "Importing tune file…", romImportOk = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val displayName = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                } ?: uri.lastPathSegment
                val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
                    val cap = RomImporter.MAX_IMPORT_BYTES + 1
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(chunk)
                        if (n <= 0) break
                        total += n
                        if (total > cap) {
                            return@use ByteArray(cap) // triggers MAX_IMPORT_BYTES rejection cleanly
                        }
                        buf.write(chunk, 0, n)
                    }
                    buf.toByteArray()
                } ?: throw IOException("Couldn't open the selected file.")

                when (val result = RomImporter.importBytes(bytes, displayName, romDir, romMetaStore)) {
                    is RomImportResult.Imported -> {
                        refreshRoms()
                        appendConsole(result.message)
                        _state.update { it.copy(romImportMessage = result.message, romImportOk = true) }
                    }
                    is RomImportResult.Rejected -> {
                        appendConsole("ROM import rejected: ${result.reason}")
                        _state.update { it.copy(romImportMessage = result.reason, romImportOk = false) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = "Couldn't import file: ${e.message ?: e.javaClass.simpleName}"
                appendConsole(msg)
                _state.update { it.copy(romImportMessage = msg, romImportOk = false) }
            }
        }
    }

    fun deleteRom(file: File) {
        if (file.parentFile?.canonicalPath == romDir.canonicalPath) file.delete()
        romMetaStore.remove(file.name)
        _state.update { st -> st.copy(romBackup = if (st.romBackup.file == file) RomBackupState() else st.romBackup) }
        refreshRoms()
    }

    /**
     * Reads live battery voltage for the Write ROM / Recovery Flash confirmation dialog: uses the
     * live SUBUDS/OBD voltage tile if currently streaming, and otherwise probes OBD-II PID 0x42
     * directly on the connected ECU.
     */
    fun refreshPreflightVoltage() {
        val st = _state.value
        val liveVolt = st.available.firstOrNull { p ->
            val n = p.name.trim().lowercase()
            n.contains("battery voltage") || n == "control module voltage" || p.id == "obd_voltage" || p.id == "J20"
        }?.let { st.live[it.id] }?.takeIf { it.isFinite() && it in 5.0..20.0 }
        if (liveVolt != null) {
            _state.update { it.copy(preflightVolts = liveVolt) }
            return
        }
        val s = session ?: run {
            _state.update { it.copy(preflightVolts = null) }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val v = runCatching {
                bus.withLock { WritePreflight.batteryVolts(s.ecu) }
            }.getOrNull()?.takeIf { it.isFinite() && it in 5.0..20.0 }
            _state.update { it.copy(preflightVolts = v) }
        }
    }

    /**
     * Reads the car's ROM twice, compares, checks it and saves it (read-only: nothing on the ECU changes).
     * Wired cables only, never Bluetooth. Live data pauses while it runs.
     */
    private fun formatDuration(elapsedMs: Long): String {
        val totalS = (elapsedMs / 1000L).coerceAtLeast(1L)
        val mins = totalS / 60
        val secs = totalS % 60
        return if (mins > 0) "${mins}m ${secs}s" else "${secs}s"
    }

    private fun formatEta(startNs: Long, progress: Double): String? {
        if (startNs <= 0L || progress < 0.02 || progress >= 0.999) return null
        val elapsedS = (System.nanoTime() - startNs) / 1e9
        if (elapsedS < 2.0) return null
        val remainS = ((elapsedS * (1.0 - progress)) / progress).toLong().coerceAtLeast(1L)
        val mins = remainS / 60
        val secs = remainS % 60
        return if (mins > 0) "~${mins}m ${secs}s left" else "~${secs}s left"
    }

    /**
     * Runs the read-only fast-logging probe (UDS 0x2A + 22 F300 benchmark + CAN sniff) and stores a
     * self-contained text report in [UiState.fastProbe] so a BRZ / FR-S / 86 tester can share it
     * back in one tap. Pauses live polling while running and resumes afterwards.
     */
    fun runFastLoggingProbe() {
        val s = session ?: return
        val st = _state.value
        if (st.fastProbe.busy || st.romBackup.busy || st.romWrite.busy) return
        _state.update { it.copy(fastProbe = FastProbeState(busy = true)) }
        viewModelScope.launch(Dispatchers.IO) {
            pollJob?.cancelAndJoin()
            pollJob = null
            try {
                appendConsole("Running read-only fast-logging probe…")
                val lines = bus.withLock { s.probeFastLogging(st.available) }
                val report = lines.joinToString("\n")
                lines.forEach { appendConsole(it) }
                _state.update { it.copy(fastProbe = FastProbeState(busy = false, report = report)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                appendConsole("Fast-logging probe failed: $msg")
                _state.update { it.copy(fastProbe = FastProbeState(busy = false, error = msg)) }
            } finally {
                if (session === s && _state.value.connection == ConnectionState.Connected) {
                    startPolling(s)
                }
            }
        }
    }

    fun backupRom() {
        val s = session ?: return
        val st = _state.value
        if (!s.canReadRom || st.romBackup.busy) return
        if (romJobStillRunning()) return
        if (st.logging) {
            _state.update { it.copy(romBackup = RomBackupState(ok = false, message = "Stop the running log first: nothing else may talk to the ECU during a backup.")) }
            return
        }
        _state.update { it.copy(romBackup = RomBackupState(busy = true, label = "Starting")) }
        appendConsole("ROM backup started.")
        backupJob = romJob("Reading ROM", { it.romBackup.label to it.romBackup.progress }) {
            val result = try {
                val backupStartNs = System.nanoTime()
                var phaseLabel: String? = null
                var phaseStartNs = 0L
                val backup = bus.withLock {
                    s.backupRom(onNote = { appendConsole(it) }) { label, p ->
                        if (label != phaseLabel || p <= 0.0) {
                            phaseLabel = label
                            phaseStartNs = System.nanoTime()
                        }
                        val eta = formatEta(phaseStartNs, p)
                        _state.update { it.copy(romBackup = it.romBackup.copy(label = label, progress = p, eta = eta)) }
                    }
                }
                val elapsedMs = (System.nanoTime() - backupStartNs) / 1_000_000L
                val kbPerSec = if (elapsedMs > 0) (backup.rom.size / 1024.0) / (elapsedMs / 1000.0) else 0.0
                val timingNote = String.format(java.util.Locale.US, "Completed in %s (%.1f KB/s).", formatDuration(elapsedMs), kbPerSec)
                appendConsole("ROM backup timing: $timingNote")
                val saved = saveBackup(backup, s.info)
                saved.copy(message = saved.message?.let { "$it · $timingNote" } ?: timingNote)
            } catch (e: CancellationException) {
                _state.update { it.copy(romBackup = RomBackupState(ok = false, message = "Backup cancelled. Nothing was saved.")) }
                appendConsole("ROM backup cancelled.")
                throw e
            } catch (e: Exception) {
                RomBackupState(ok = false, message = "Backup failed: ${e.message ?: e.javaClass.simpleName}")
            }
            appendConsole(result.message ?: "ROM backup finished.")
            _state.update { it.copy(romBackup = result) }
            refreshRoms()
        }
    }

    fun cancelBackup() {
        backupJob?.cancel()
    }

    /**
     * Writes [file] to the engine ECU over the bootloader, then reads the ROM back and checks it
     * matches (same read-back-and-compare rule as a backup). Bench ECU only: needs
     * [EngineFlasher.WRITE_ENABLED] on and a car RayTuned has a SecurityAccess key for
     * ([UiState.canWriteRom]). Goes through [SubaruEcuFlasher] with the SSM4 block cipher. [file] can
     * be a full 2 / 2.5 MB image or just the code region, plaintext or already encrypted (see [RomFiles]).
     */
    fun writeRom(file: File) {
        val s = session ?: return
        val st = _state.value
        if (!st.canWriteRom || st.romWrite.busy) return
        if (romJobStillRunning()) return
        if (st.logging) {
            _state.update { it.copy(romWrite = RomWriteState(ok = false, message = "Stop the running log first: nothing else may talk to the ECU during a write.")) }
            return
        }
        _state.update { it.copy(romWrite = RomWriteState(busy = true, label = "Starting", file = file)) }
        appendConsole("ROM write started: ${file.name}")
        writeJob = romJob("Writing ROM", { it.romWrite.label to it.romWrite.progress }) {
            val result = try {
                bus.withLock { s.stopFastLogging() }
                when (s.info?.vehicle?.platform) {
                    Platform.WRX_VB -> writeRom2022(s, file)
                    Platform.BRZ_GEN1 -> writeRomBrzSh72531(s, file)
                    else -> writeRomSh7254x(s, file)
                }
            } catch (e: CancellationException) {
                _state.update {
                    it.copy(romWrite = RomWriteState(ok = false, file = file, message = "Write cancelled partway through. Read the ROM back before trusting this ECU's flash."))
                }
                appendConsole("ROM write cancelled.")
                throw e
            } catch (e: Exception) {
                RomWriteState(ok = false, file = file, message = "Write failed: ${e.message ?: e.javaClass.simpleName}")
            }
            appendConsole(result.message ?: "ROM write finished.")
            if (result.ok == true) {
                s.flexFuelSupported = false
                val refreshed = LoggingLayout.filterLoggingParams(s.availableParams())
                _state.update { st ->
                    val kept = st.selectedOrder.filter { id -> refreshed.any { it.id == id } }
                    st.copy(
                        romWrite = result.copy(showKeyCycleDialog = true),
                        launchControl = LaunchControlState(),
                        flexFuel = FlexFuelState(),
                        available = refreshed,
                        selectedOrder = kept,
                    )
                }
            } else {
                _state.update { it.copy(romWrite = result.copy(showKeyCycleDialog = false)) }
            }
        }
    }

    fun dismissFlashCompleteDialog() {
        _state.update { it.copy(romWrite = it.romWrite.copy(showKeyCycleDialog = false)) }
    }

    /**
     * Boot-loop ECU recovery flash for a 2015–2021 WRX (SH72543R/SH72544R) stuck in its onboard
     * kernel after an interrupted flash. Works whether [UiState.connection] is Disconnected,
     * WaitingForCar, or Connected: skips OBD-II `identify()` and opens a wired USB link directly
     * (OBDX Pro VX native DVI or Tactrix OpenPort), probes `0x34 -> 74 20`, and flashes [file].
     */
    fun recoverRom(file: File) {
        val st = _state.value
        if (!EngineFlasher.WRITE_ENABLED || st.romWrite.busy || romJobStillRunning()) return
        if (st.logging) {
            _state.update { it.copy(romWrite = RomWriteState(ok = false, file = file, message = "Stop the running log first.")) }
            return
        }
        _state.update { it.copy(romWrite = RomWriteState(busy = true, label = "Preparing recovery", file = file)) }
        appendConsole("Recovery flash started: ${file.name}")
        writeJob = romJob("Recovering ECU", { it.romWrite.label to it.romWrite.progress }) {
            var tempLink: EcuLink? = null
            val result = try {
                // 1. Validate ROM file locally before touching the cable or ECU.
                val bytes = file.readBytes()
                if (RomFiles.isOtherToolsEncryptedFile(bytes)) error(RomFiles.ENCRYPTED_FILE_MESSAGE)
                val isBrzRecovery = bytes.size == DensoSh72531Flasher.ROM_SIZE
                val rom: ByteArray
                val hitachiRegion: com.raytunes.rom.FlashRegion?
                if (isBrzRecovery) {
                    rom = bytes.copyOf()
                    val brzLayout = RomLayouts.BRZ_DENSO_SH72531
                    val brzEntries = (brzLayout.checksum as com.raytunes.rom.SubaruChecksum).entries(rom)
                    if (brzEntries.isNotEmpty()) {
                        val wasValid = brzLayout.checksum.isValid(rom)
                        brzLayout.checksum.fix(rom)
                        if (!wasValid && brzLayout.checksum.isValid(rom)) {
                            appendConsole("BRZ ROM checksum was corrected before recovery flash.")
                        }
                        if (!brzLayout.checksum.isValid(rom)) {
                            error("This BRZ ROM's checksum table looks corrupt. Won't flash it.")
                        }
                    }
                    hitachiRegion = null
                } else {
                    val image = RomFiles.forWrite(bytes)
                        ?: error("RayTuned doesn't recognise this ROM (wrong size or unknown calibration), so it won't flash it.")
                    rom = image.full
                    val layout = image.layout
                    val checksumWasValid = layout.checksum.isValid(rom)
                    layout.checksum.fix(rom)
                    if (!checksumWasValid && layout.checksum.isValid(rom)) {
                        appendConsole("This ROM's checksum was corrected before recovery flash.")
                    }
                    if (!layout.checksum.isValid(rom)) {
                        error("This ROM's checksum can't be made valid (its fixed header words don't match) — it looks corrupt. Won't flash it.")
                    }
                    hitachiRegion = image.region
                }

                // 2. Stop any pending connect/identify loop so nothing else talks on the USB bus.
                connectJob?.cancelAndJoin()
                connectJob = null

                // 3. Reuse an active writable USB session, or open the plugged-in USB cable directly without identify().
                val existing = session
                val targetSession = if (existing != null && existing.link.canWriteTunes) {
                    bus.withLock { existing.stopFastLogging() }
                    appendConsole("Using active USB connection (${existing.link.displayName}) for recovery.")
                    existing
                } else {
                    if (existing != null && existing.link.wired) {
                        runCatching { teardown(null) }
                    }
                    _state.update { it.copy(romWrite = it.romWrite.copy(label = "Opening USB cable")) }
                    val usbLink: EcuLink = findObdxVxUsb()?.let { driver ->
                        if (!requestUsbPermission(driver.device)) throw IOException("USB permission was denied.")
                        ObdxVxLink.usb(usbManager, driver)
                    } ?: findOpenPort()?.let { device ->
                        if (!requestUsbPermission(device)) throw IOException("USB permission was denied.")
                        CanLink(OpenPort2Transport(usbManager, device))
                    } ?: throw IOException("No USB cable found. Plug in your OBDX Pro VX or Tactrix OpenPort over USB and try again.")

                    if (_state.value.showTraffic) usbLink.trafficListener = this@MainViewModel::appendConsole
                    tempLink = usbLink
                    appendConsole("Opening ${usbLink.displayName} for boot-loop recovery (skipping OBD-II identify)…")
                    usbLink.open()
                    if (!usbLink.canWriteTunes) {
                        error("Recovery flash requires native DVI mode (OBDX Pro VX) or Tactrix OpenPort over USB. ELM327 fallback cannot flash.")
                    }
                    EcuSession(usbLink)
                }

                // 4. Probe onboard kernel (Hitachi 0x34 -> 74 20, or BRZ 10 5F -> 50 5F) and flash recovery ROM.
                _state.update { it.copy(romWrite = it.romWrite.copy(label = "Probing recovery kernel", progress = 0.0, eta = null)) }
                var recoverStartNs = 0L
                bus.withLock {
                    if (isBrzRecovery) {
                        DensoSh72531Flasher.write(
                            targetSession,
                            rom,
                            recoveryOnly = true,
                            onNote = { appendConsole(it) },
                        ) { p ->
                            if (recoverStartNs == 0L && p > 0.0) recoverStartNs = System.nanoTime()
                            _state.update { it.copy(romWrite = it.romWrite.copy(label = "Recovering BRZ ECU", progress = p, eta = formatEta(recoverStartNs, p))) }
                        }
                    } else {
                        SubaruEcuFlasher.write(
                            targetSession,
                            hitachiRegion!!,
                            RomFiles.codeOf(rom),
                            cipher = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY),
                            securityLevel = 1,
                            recoveryOnly = true,
                            onNote = { appendConsole(it) },
                        ) { p ->
                            if (recoverStartNs == 0L && p > 0.0) recoverStartNs = System.nanoTime()
                            _state.update { it.copy(romWrite = it.romWrite.copy(label = "Recovering ECU", progress = p, eta = formatEta(recoverStartNs, p))) }
                        }
                    }
                }
                RomWriteState(
                    ok = true,
                    file = file,
                    message = "✓ ECU recovered and verified by hardware checksum (${rom.size / 1024} KB). Cycle ignition off and on.",
                )
            } catch (e: CancellationException) {
                _state.update {
                    it.copy(romWrite = RomWriteState(ok = false, file = file, message = "Recovery cancelled partway through. Run Recovery Flash again before trusting this ECU's flash."))
                }
                appendConsole("Recovery flash cancelled.")
                throw e
            } catch (e: Exception) {
                RomWriteState(ok = false, file = file, message = "Recovery failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                if (tempLink != null) {
                    withContext(NonCancellable) { runCatching { tempLink.close() } }
                }
            }
            appendConsole(result.message ?: "Recovery flash finished.")
            _state.update { it.copy(romWrite = result.copy(showKeyCycleDialog = result.ok == true)) }
        }
    }

    /**
     * 2013–2020 Subaru BRZ / Scion FR-S / Toyota 86 (Denso SH72531, 1.25 MB): verifies size,
     * fixes/validates the 32-bit 0x5AA5A55A checksum table at 0x13F500, checks engine-off and
     * battery voltage (>= 12.0 V), and flashes via [DensoSh72531Flasher].
     */
    private suspend fun writeRomBrzSh72531(s: EcuSession, file: File): RomWriteState {
        val bytes = file.readBytes()
        if (RomFiles.isOtherToolsEncryptedFile(bytes)) error(RomFiles.ENCRYPTED_FILE_MESSAGE)
        if (bytes.size != DensoSh72531Flasher.ROM_SIZE) {
            error("BRZ / FR-S / 86 ROM must be 1280 KB (1.25 MB), got ${bytes.size / 1024} KB. Won't write it.")
        }
        val rom = bytes.copyOf()
        val layout = RomLayouts.BRZ_DENSO_SH72531
        val entries = (layout.checksum as com.raytunes.rom.SubaruChecksum).entries(rom)
        if (entries.isNotEmpty()) {
            val wasValid = layout.checksum.isValid(rom)
            layout.checksum.fix(rom)
            if (!wasValid && layout.checksum.isValid(rom)) {
                appendConsole("BRZ ROM checksum was wrong (normal after editing); corrected before writing.")
            }
            if (!layout.checksum.isValid(rom)) {
                error("This BRZ ROM's checksum table looks corrupt. Won't write it.")
            }
        }

        _state.update { it.copy(romWrite = it.romWrite.copy(label = "Checking engine & battery", progress = 0.0)) }
        bus.withLock { WritePreflight.engineOffProblem(s.ecu) }?.let { error(it) }
        val volts = bus.withLock { WritePreflight.batteryVolts(s.ecu) }
        WritePreflight.voltageProblem(volts)?.let { error(it) }
        appendConsole(
            if (volts != null) "Battery voltage: %.1f V (ok).".format(java.util.Locale.US, volts)
            else "Battery voltage couldn't be read — make sure a charger is connected.",
        )

        val writeStartNs = System.nanoTime()
        _state.update { it.copy(romWrite = it.romWrite.copy(label = "Erasing & writing BRZ ROM", progress = 0.0, eta = null)) }
        var blockStartNs = 0L
        bus.withLock {
            DensoSh72531Flasher.write(
                s,
                rom,
                recoveryOnly = false,
                onNote = { appendConsole(it) },
            ) { p ->
                if (blockStartNs == 0L && p > 0.0) blockStartNs = System.nanoTime()
                _state.update { it.copy(romWrite = it.romWrite.copy(label = "Writing BRZ ROM", progress = p, eta = formatEta(blockStartNs, p))) }
            }
        }
        val elapsedMs = (System.nanoTime() - writeStartNs) / 1_000_000L
        return RomWriteState(
            ok = true,
            file = file,
            message = "✓ BRZ / 86 ROM written and verified by ECU checksum (${rom.size / 1024} KB in ${formatDuration(elapsedMs)}). Cycle ignition OFF, ON (10s), then OFF.",
        )
    }

    /**
     * 2015–2021 (SH72543/SH72544): the real bootloader protocol, custom SubaruTransferRequest (0xB6),
     * SSM4-encrypted blocks. [file] can be a full 2 / 2.5 MB image or just the code region, plaintext
     * or already encrypted (see [RomFiles]).
     */
    private suspend fun writeRomSh7254x(s: EcuSession, file: File): RomWriteState {
        // The file may be a full image or just the plaintext code region. Other tools' encrypted
        // files are refused, never decrypted. The flasher encrypts the code region itself.
        val bytes = file.readBytes()
        if (RomFiles.isOtherToolsEncryptedFile(bytes)) error(RomFiles.ENCRYPTED_FILE_MESSAGE)
        val image = RomFiles.forWrite(bytes)
            ?: error("RayTuned doesn't recognise this ROM (wrong size or unknown calibration), so it won't write it.")
        val rom = image.full
        val layout = image.layout
        if (image.codeOnly) appendConsole("This ROM file holds only the code region; the boot area is never written.")
        // The checksum is a pure function of the data, so it's always safe to recompute —
        // this is what actually needs fixing after any edit (web editor, a RayTune patch,
        // a hand edit). If it's STILL invalid after that, the fixed/marker words don't
        // match either, which fix() can't repair: that means real corruption, or this
        // isn't actually a WRX ROM — refuse rather than write something broken.
        val checksumWasValid = layout.checksum.isValid(rom)
        layout.checksum.fix(rom)
        if (!checksumWasValid && layout.checksum.isValid(rom)) {
            appendConsole("This ROM's checksum was wrong (normal after editing a table); it has been corrected before writing.")
        }
        if (!layout.checksum.isValid(rom)) {
            error("This ROM's checksum can't be made valid (its fixed header words don't match) — it looks corrupt. Won't write it.")
        }
        // Full image = [0x0000, 0x6000) bootloader-protected area (never written here)
        // + [0x6000, end) ROM/CODE, which lines up exactly with the real ECU's ROM/CODE region.
        val region = image.region
        val romCode = RomFiles.codeOf(rom)

        _state.update { it.copy(romWrite = it.romWrite.copy(label = "Confirming this is the right ECU")) }
        val identityConfirmed = bus.withLock { SubaruEcuFlasher.confirmEcuIdentity(s) }
        if (!identityConfirmed) {
            error("This ECU's ROM header doesn't match what RayTuned's SSM4 key is for. Refusing to write — the key would be wrong for this silicon.")
        }

        // Everything below happens BEFORE the erase. Once the erase starts the ECU has no
        // working ROM until the write finishes, so power and a way back must be sorted first.
        checkEngineOff(s)
        checkWriteVoltage(s, "before starting")

        // FastECU-style: check locally for an existing saved backup on this phone (0 ms, no CAN read).
        // Only read a fresh backup from the ECU if no saved backup for this car exists on the phone yet.
        val savedFile = WritePreflight.findSavedBackup(viewerFiles(), exclude = null, rom.size, s.info?.calId, layout)
        val backupName: String?
        var madeFreshBackup = false
        if (savedFile != null) {
            backupName = savedFile.name
            appendConsole("Using saved backup ${savedFile.name} on this phone (skipping pre-read).")
        } else {
            _state.update { it.copy(romWrite = it.romWrite.copy(label = "Backing up the ECU first", progress = 0.0, eta = null)) }
            var preBackupLabel: String? = null
            var preBackupStartNs = 0L
            val backup = bus.withLock {
                s.backupRom(onNote = { appendConsole(it) }) { label, p ->
                    if (label != preBackupLabel || p <= 0.0) {
                        preBackupLabel = label
                        preBackupStartNs = System.nanoTime()
                    }
                    _state.update { it.copy(romWrite = it.romWrite.copy(label = "Backing up the ECU first: $label", progress = p, eta = formatEta(preBackupStartNs, p))) }
                }
            }
            WritePreflight.backupProblem(backup, rom.size)?.let { error(it) }
            val saved = saveBackup(backup, s.info)
            appendConsole("Backed up the ECU's current ROM before writing: ${saved.file?.name}")
            refreshRoms()
            backupName = saved.file?.name
            madeFreshBackup = true
        }

        if (madeFreshBackup) {
            // The backup took minutes: check the engine and supply again right before erasing.
            checkEngineOff(s)
            checkWriteVoltage(s, "after the backup")
        }

        val writeTotalStartNs = System.nanoTime()
        var writeStartNs = 0L
        bus.withLock {
            SubaruEcuFlasher.write(
                s, region, romCode, cipher = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY), securityLevel = 1,
                onNote = { appendConsole(it) },
            ) { p ->
                if (writeStartNs == 0L && p > 0.0) writeStartNs = System.nanoTime()
                _state.update { it.copy(romWrite = it.romWrite.copy(label = "Writing", progress = p, eta = formatEta(writeStartNs, p))) }
            }
        }
        val elapsedMs = (System.nanoTime() - writeTotalStartNs) / 1_000_000L
        val kbPerSec = if (elapsedMs > 0) (romCode.size / 1024.0) / (elapsedMs / 1000.0) else 0.0
        val timingNote = String.format(java.util.Locale.US, "in %s (%.1f KB/s)", formatDuration(elapsedMs), kbPerSec)
        appendConsole("ROM write timing: $timingNote")
        return RomWriteState(
            ok = true,
            file = file,
            message = "✓ Flash complete $timingNote and verified by ECU checksum (${rom.size / 1024} KB). Cycle ignition off and on. Saved backup: $backupName.",
        )
    }

    /**
     * 2022+ (RH850): UDS-native, no kernel — see [Rh850Flasher]. NEVER RUN ON REAL HARDWARE: unlike
     * the 2015-2021 path, none of this (the central gateway, the security keys, the write sequence)
     * has been confirmed by RayTuned against a real car.
     */
    private suspend fun writeRom2022(s: EcuSession, file: File): RomWriteState {
        val bytes = file.readBytes()
        if (RomFiles.isOtherToolsEncryptedFile(bytes)) error(RomFiles.ENCRYPTED_FILE_MESSAGE)
        val layout = RomLayouts.FA24DIT_RH850
        // Accept either the full 4 MB flash image or the 4032 KB image the definitions use (without
        // its 64 KB boot block) — the same two forms the table viewer accepts (see RomFiles.forViewing).
        val rom = when (bytes.size) {
            layout.size + 0x10000 -> bytes.copyOfRange(0x10000, bytes.size)
            layout.size -> bytes.copyOf()
            else -> error("RayTuned doesn't recognise this ROM (wrong size for a 2022+ WRX), so it won't write it.")
        }
        val fileCalId = layout.calId(rom)
            ?: error("No 2022+ WRX calibration ID found in this file, so it won't write it.")

        val checksumWasValid = layout.checksum.isValid(rom)
        layout.checksum.fix(rom)
        if (!checksumWasValid && layout.checksum.isValid(rom)) {
            appendConsole("This ROM's checksum was wrong (normal after editing a table); it has been corrected before writing.")
        }
        if (!layout.checksum.isValid(rom)) {
            error("This ROM's checksum can't be made valid — it looks corrupt. Won't write it.")
        }

        _state.update { it.copy(romWrite = it.romWrite.copy(label = "Confirming this is the right ECU")) }
        val liveCalId = bus.withLock { Rh850Flasher.readCalId(s.link) }
        if (liveCalId == null || liveCalId != fileCalId) {
            error("This ECU's calibration (${liveCalId ?: "unreadable"}) doesn't match the file's ($fileCalId). Refusing to write.")
        }

        // Everything below happens BEFORE the erase: once it starts, the ECU has no working ROM
        // until the write finishes, so power and a way back must be sorted first.
        checkEngineOff(s)
        checkWriteVoltage(s, "before starting")

        val savedFile = WritePreflight.findSavedBackup(viewerFiles(), file, rom.size, fileCalId, layout)
        val savedBytes = savedFile?.readBytes()
        var ecuRom: ByteArray? = null
        var backupName: String? = null
        if (savedFile != null && savedBytes != null) {
            _state.update { it.copy(romWrite = it.romWrite.copy(label = "Checking the ECU still matches your saved ROM", progress = 0.0)) }
            val matches = bus.withLock {
                WritePreflight.ecuMatches(savedBytes, { p -> _state.update { it.copy(romWrite = it.romWrite.copy(label = "Checking the ECU still matches your saved ROM", progress = p)) } }) { len, prog ->
                    Rh850Flasher.read(s, maxLength = len, onProgress = prog)
                }
            }
            if (matches) {
                ecuRom = savedBytes
                backupName = savedFile.name
                appendConsole("The ECU matches the saved ROM ${savedFile.name}, so it's used as the backup (nothing new saved).")
            } else {
                appendConsole("The ECU doesn't match the saved ROM ${savedFile.name} (or couldn't be read), so a fresh backup is being made.")
            }
        }
        if (ecuRom == null) {
            _state.update { it.copy(romWrite = it.romWrite.copy(label = "Backing up the ECU first", progress = 0.0, eta = null)) }
            var preBackupLabel: String? = null
            var preBackupStartNs = 0L
            val backup = bus.withLock {
                s.backupRom(onNote = { appendConsole(it) }) { label, p ->
                    if (label != preBackupLabel || p <= 0.0) {
                        preBackupLabel = label
                        preBackupStartNs = System.nanoTime()
                    }
                    _state.update { it.copy(romWrite = it.romWrite.copy(label = "Backing up the ECU first: $label", progress = p, eta = formatEta(preBackupStartNs, p))) }
                }
            }
            WritePreflight.backupProblem(backup, rom.size)?.let { error(it) }
            val saved = saveBackup(backup, s.info)
            appendConsole("Backed up the ECU's current ROM before writing: ${saved.file?.name}")
            refreshRoms()
            ecuRom = backup.rom
            backupName = saved.file?.name
        }

        return if (checkNotNull(ecuRom).contentEquals(rom)) {
            RomWriteState(ok = true, file = file, message = "The ECU already has exactly this ROM, so nothing was written. Its backup is $backupName.")
        } else {
            checkEngineOff(s)
            checkWriteVoltage(s, "after the backup")

            bus.withLock {
                Rh850Flasher.write(s, rom, onNote = { appendConsole(it) }) { p ->
                    _state.update { it.copy(romWrite = it.romWrite.copy(label = "Writing", progress = p)) }
                }
            }
            _state.update { it.copy(romWrite = it.romWrite.copy(label = "Reading back to check", progress = 0.0)) }
            val readBack = bus.withLock {
                Rh850Flasher.read(s) { p -> _state.update { it.copy(romWrite = it.romWrite.copy(label = "Reading back to check", progress = p)) } }
            }
            if (readBack.contentEquals(rom)) {
                RomWriteState(ok = true, file = file, message = "✓ Written, then read back and it matches (${rom.size / 1024} KB). The ECU's previous ROM is $backupName.")
            } else {
                RomWriteState(
                    ok = false, file = file,
                    message = "Written, but the read-back doesn't match. Don't trust this ECU's flash — read it again before anything else. The ECU's previous ROM is $backupName.",
                )
            }
        }
    }

    /** Refuses (throws) if the engine is currently running (RPM > 50). */
    private suspend fun checkEngineOff(s: EcuSession) {
        val problem = bus.withLock { WritePreflight.engineOffProblem(s.ecu) }
        if (problem != null) error(problem)
    }

    /** Refuses (throws) if the ECU's supply voltage is too low to flash; warns if it can't be read. */
    private suspend fun checkWriteVoltage(s: EcuSession, whenText: String) {
        val volts = bus.withLock { WritePreflight.batteryVolts(s.ecu) }
        WritePreflight.voltageProblem(volts)?.let { error(it) }
        if (volts == null) {
            appendConsole("Warning: this ECU doesn't report its supply voltage, so it couldn't be checked $whenText. Use a charger or bench supply.")
        } else {
            appendConsole("Supply voltage $whenText: %.1f V".format(volts))
        }
    }

    @Volatile private var cleared = false

    /**
     * Runs a ROM read or write so nothing but the job itself can stop it: in [RomJobs.scope] (not the
     * screen's scope, so closing or swiping away the screen doesn't cancel it), under [RomJobService]
     * (a foreground service and wake lock, so Android doesn't kill it for memory or pause it with the
     * screen off). The notification follows the job's progress. Cancel still works: it's the user's call.
     */
    private fun romJob(
        title: String,
        progress: (UiState) -> Pair<String?, Double>,
        block: suspend CoroutineScope.() -> Unit,
    ): Job {
        val app = getApplication<Application>()
        romJobActive = true
        RomJobs.running.value = title
        runCatching { RomJobService.start(app, title) }
            .onFailure { appendConsole("Couldn't start the background guard (${it.message}). Keep this screen open until it's done.") }
        return RomJobs.scope.launch(crashGuard) {
            val notifier = launch {
                state.map { st -> progress(st).let { (label, p) -> (label ?: title) to (p * 100).toInt() } }
                    .distinctUntilChanged()
                    .collect { (label, pct) -> RomJobService.update(app, title, "$label… $pct%", pct) }
            }
            try {
                // Pause live polling completely so nothing competes for the bus during ROM backup or write.
                pollJob?.cancelAndJoin()
                pollJob = null
                block()
            } finally {
                withContext(NonCancellable) {
                    notifier.cancelAndJoin()
                    RomJobs.running.value = null
                    runCatching { RomJobService.stop(app) }
                    romJobActive = false
                    // The screen was closed while this ran: it left the cable to the job, so release it now.
                    if (cleared) {
                        runCatching { session?.disconnect() }
                    } else {
                        val activeSession = session
                        if (activeSession != null && _state.value.connection == ConnectionState.Connected) {
                            startPolling(activeSession)
                        }
                    }
                }
            }
        }
    }

    /** A read or write started from an earlier screen is still going: don't start another or touch the cable. */
    private fun romJobStillRunning(): Boolean {
        val running = RomJobs.running.value ?: return false
        _state.update { it.copy(error = "$running is still finishing. Wait until its notification goes away.") }
        return true
    }

    fun cancelWrite() {
        writeJob?.cancel()
    }

    private fun saveBackup(b: RomBackup, info: EcuInfo?): RomBackupState {
        val rom = b.rom
        val layout = if (b.stoppedAt == null) knownLayout(rom) else null
        val id = layout?.calId(rom) ?: info?.calId ?: info?.romId ?: "unknown"
        val safeId = id.filter { it.isLetterOrDigit() || it == '_' }.ifEmpty { "unknown" }
        val stamp = java.time.LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
        val name = if (b.stoppedAt != null) "ROM_${safeId}_partial-0x%06X_$stamp.bin".format(b.stoppedAt) else "ROM_${safeId}_$stamp.bin"
        romDir.mkdirs()
        val file = File(romDir, name)
        file.writeBytes(rom)
        val existingMeta = romMetaStore.loadAll()
        val normVin = info?.vin?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val hasPriorForCar = normVin != null && existingMeta.values.any { it.vin?.equals(normVin, ignoreCase = true) == true }
        romMetaStore.save(
            file.name,
            RomMetadata(
                label = if (b.stoppedAt != null) "Partial Backup" else if (!hasPriorForCar) "Stock Backup" else "ROM Backup",
                notes = "",
                vin = normVin,
                vehicleName = info?.vehicle?.name,
                calId = id.takeIf { it != "unknown" },
            ),
        )

        val verifyPrefix = if (b.stoppedAt == null && RomLayouts.hasValidChecksum(rom)) "Checksum verified" else "Read twice, identical"
        val (text, ok) = when {
            b.stoppedAt != null -> "✓ Read twice, identical, up to 0x%06X (%d KB). The ECU wouldn't answer past that address, so this is a partial read."
                .format(b.stoppedAt, b.stoppedAt / 1024) to true
            layout != null -> when (val check = RomVerifier(stockList).classify(rom, layout)) {
                is RomStatus.VerifiedStock -> "✓ $verifyPrefix. Factory ROM ${check.stock.romId}." to true
                is RomStatus.Unverified -> ("✓ $verifyPrefix. RayTuned's built-in factory-ROM list is small and doesn't " +
                    "cover every calibration yet, so $id not being on it doesn't mean anything is wrong — it's still a good backup.") to true
                is RomStatus.Damaged -> "Read OK, but the ROM looks damaged: ${check.reason}" to false
            }
            rom.size == 0x280000 -> ("✓ $verifyPrefix: a full 2019+ WRX ROM (2.5 MB), but its calibration ID wasn't recognised. " +
                "It's still a good backup to keep.") to true
            else -> "✓ $verifyPrefix (${rom.size / 1024} KB). RayTuned doesn't know this ECU's layout yet." to true
        }
        return RomBackupState(ok = ok, file = file, message = "$text Saved as ${file.name}.")
    }

    // ---- Table viewer -------------------------------------------------------------------

    private var viewerRom: ByteArray? = null
    private var viewerDef: com.raytunes.definitions.ResolvedDefinition? = null
    /** A working copy with switch edits applied, kept separate from [viewerRom] (the original read). Null until the first edit. */
    private var viewerWorkingRom: ByteArray? = null

    /** ROM backups saved by RayTuned (car and simulator), newest first. */
    fun viewerFiles(): List<File> =
        romDir.listFiles { f -> f.extension.equals("bin", true) }.orEmpty().sortedByDescending { it.lastModified() }

    /**
     * Every saved backup with what the table tools can do with it. Usable ones (definition imported)
     * come first, newest first. Reads each file, so call it off the main thread.
     */
    fun romChoices(): List<RomChoice> {
        val set = definitionSet
        return viewerFiles().map { f ->
            val practice = f.length() == SimulatedRom.layout.size.toLong() && f.name.contains("RTSIM")
            val rom = if (practice) null else runCatching { RomFiles.forViewing(f.readBytes()) }.getOrNull()
            RomChoice(
                file = f,
                calId = rom?.let { knownLayout(it)?.calId(it) },
                hasDefinition = rom != null && set.identify(rom) != null,
                practice = practice,
            )
        }.sortedByDescending { it.hasDefinition }
    }

    fun viewerOpenFile(file: File) = viewerOpen(file.name) { RomFiles.forViewing(file.readBytes()) }

    fun viewerOpenUri(uri: Uri) {
        val app = getApplication<Application>()
        val name = runCatching {
            app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: "ROM file"
        viewerOpen(name) { app.contentResolver.openInputStream(uri)?.use { input -> RomFiles.forViewing(input.readBytes()) } ?: error("Couldn't open the file") }
    }

    private fun viewerOpen(name: String, load: () -> ByteArray) {
        viewerWorkingRom = null
        _state.update { it.copy(viewer = ViewerState(busy = true, romName = name)) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            val result = runCatching {
                val rom = load()
                require(rom.size in 0x10000..0x800000) { "That doesn't look like a ROM (${rom.size / 1024} KB)." }
                require(!RomFiles.isOtherToolsEncryptedFile(rom)) { RomFiles.ENCRYPTED_FILE_MESSAGE }
                val set = definitionSet
                val calId = knownLayout(rom)?.calId(rom)
                val d = set.identify(rom) ?: error(noDefinitionMessage(rom, calId))
                val resolved = set.resolve(d)
                require(resolved.missingIncludes.isEmpty()) { "The definition needs ${resolved.missingIncludes.joinToString()}, which isn't imported." }
                viewerRom = rom
                viewerDef = resolved
                ViewerState(
                    romName = name,
                    calId = calId ?: d.xmlId,
                    definition = "${d.xmlId} ${d.romId.summary}".trim(),
                    tables = resolved.tables.filter { it.type in setOf("1D", "2D", "3D") }
                        .map { (it.category ?: "Other") to it.name }
                        .sortedWith(compareBy({ it.first }, { it.second })),
                )
            }
            _state.update {
                it.copy(viewer = result.getOrElse { e -> ViewerState(romName = name, message = e.message ?: e.toString()) })
            }
        }
    }

    /** One table of the open ROM, or null with nothing open. Throws with a reason if it can't be shown. */
    fun viewerTable(name: String): com.raytunes.definitions.TableView? {
        val rom = viewerWorkingRom ?: viewerRom ?: return null
        val def = viewerDef ?: return null
        return com.raytunes.definitions.TableReader.read(rom, def, name)
    }

    /**
     * The names [name] can be set to, if it's a single on/off switch table (a DTC enable bit, say).
     * Null for an ordinary (numeric) table, or one this app can't edit as a single switch.
     */
    fun viewerSwitchOptions(name: String): List<String>? {
        val def = viewerDef ?: return null
        val t = com.raytunes.definitions.RomTable.find(def, name) ?: return null
        if (!t.scaling.isBlobList || t.count != 1) return null
        // A "DTC enabled bN ..." scaling's own blob list spans every combination of the OTHER DTCs
        // that share its byte (often 20+ entries) — show a clean Enabled/Disabled toggle instead.
        if (t.dtcBit != null) return listOf("Enabled", "Disabled")
        return t.scaling.blobs.map { it.first }
    }

    /**
     * Sets a switch table to one of its named values, in memory only — nothing is written to the car.
     * Call [viewerSaveEdited] to save the result as a new ROM file, then write that like any other ROM
     * (Tune tab, bench ECU only).
     */
    fun viewerSetSwitch(name: String, newValue: String) {
        val def = viewerDef ?: return
        val base = viewerRom ?: return
        val rom = viewerWorkingRom ?: base.copyOf().also { viewerWorkingRom = it }
        val t = com.raytunes.definitions.RomTable.find(def, name) ?: return
        val change = runCatching {
            val bit = t.dtcBit
            if (bit != null) t.changeBit(rom, bit, newValue == "Enabled") else t.changeByName(newValue)
        }.getOrElse { e ->
            _state.update { it.copy(viewer = it.viewer.copy(editMessage = e.message)) }
            return
        }
        change.bytes.copyInto(rom, change.address)
        _state.update {
            it.copy(
                viewer = it.viewer.copy(
                    pendingChanges = it.viewer.pendingChanges + 1,
                    editVersion = it.viewer.editVersion + 1,
                    editMessage = null,
                ),
            )
        }
    }

    /** Throws away every switch edit made this session, back to the ROM as it was read or opened. */
    fun viewerDiscardEdits() {
        viewerWorkingRom = null
        _state.update {
            it.copy(viewer = it.viewer.copy(pendingChanges = 0, editVersion = it.viewer.editVersion + 1, editMessage = "Changes discarded."))
        }
    }

    /**
     * Saves the edited ROM as a new file (the original backup is never touched), fixing its checksum
     * first if this is a known ECU layout. The new file shows up with your other saved ROMs and can be
     * flashed the normal way (Tune tab, bench ECU only) — nothing here talks to the car.
     */
    fun viewerSaveEdited() {
        val rom = viewerWorkingRom ?: return
        val name = _state.value.viewer.romName.orEmpty()
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            val final = rom.copyOf()
            val layout = knownLayout(final)
            layout?.checksum?.fix(final)
            val safeName = name.substringBeforeLast(".").ifBlank { "rom" }
                .filter { it.isLetterOrDigit() || it == '_' || it == '-' || it == ' ' }.trim().replace(' ', '_')
            romDir.mkdirs()
            val out = File(romDir, "${safeName}_edited_${System.currentTimeMillis()}.bin")
            out.writeBytes(final)
            refreshRoms()
            _state.update {
                it.copy(
                    viewer = it.viewer.copy(
                        pendingChanges = 0,
                        editMessage = "Saved ${out.name}" +
                            if (layout != null) ", checksum fixed." else " — unknown ECU layout, checksum not recalculated.",
                    ),
                )
            }
        }
    }

    fun viewerClose() {
        viewerRom = null
        viewerDef = null
        viewerWorkingRom = null
        _state.update { it.copy(viewer = ViewerState()) }
    }

    // ---- MAF scaling assistant -----------------------------------------------------------

    /**
     * Work out MAF corrections from [logs] driven on [romFile]. Read-only: nothing is changed;
     * the corrections are then made in the web editor.
     */
    fun mafAssistRun(romFile: File, logs: List<File>) {
        if (logs.isEmpty()) return
        _state.update { it.copy(mafAssist = MafAssistState(busy = true, romName = romFile.name, logCount = logs.size)) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            val state = runCatching {
                val rom = RomFiles.forViewing(romFile.readBytes())
                val set = definitionSet
                val d = set.identify(rom) ?: error(noDefinitionMessage(rom, knownLayout(rom)?.calId(rom)))
                val def = set.resolve(d)
                val view = com.raytunes.definitions.TableReader.read(rom, def, "MAF Sensor Scaling")
                val volts = view.y?.labels ?: error("The MAF table has no voltage axis")
                val result = com.raytunes.logging.MafAssist.analyze(logs.map { com.raytunes.logging.LogReader.read(it) }, view.values, volts)

                // RayTuned records nothing in the ROM about corrections already applied (no in-ROM
                // signature, by design), so the suggestion stands on its own.
                val intakeNow: Double? = null
                val suggested = result.averagePct?.let { avg ->
                    val step = avg.coerceIn(-com.raytunes.logging.MafAssist.MAX_STEP_PCT, com.raytunes.logging.MafAssist.MAX_STEP_PCT)
                    ((1 + (intakeNow ?: 0.0) / 100) * (1 + step / 100) - 1) * 100
                }
                MafAssistState(
                    romName = romFile.name, logCount = logs.size, result = result,
                    intakeNowPct = intakeNow, intakeSuggestedPct = suggested,
                )
            }.getOrElse { e -> MafAssistState(romName = romFile.name, logCount = logs.size, message = e.message ?: e.toString()) }
            _state.update { it.copy(mafAssist = state) }
        }
    }

    private fun noDefinitionMessage(rom: ByteArray, calId: String?): String = when {
        RomFiles.isOtherToolsEncryptedFile(rom) -> RomFiles.ENCRYPTED_FILE_MESSAGE
        rom.size == SimulatedRom.layout.size -> "That's the simulator's made-up practice ROM: it has no real tables, so no definition can match it. " +
            "Pick a real ROM backup instead."
        calId != null -> "No definition for $calId is imported. Import it on the Tune tab (ROM definitions), then try again."
        else -> "No imported definition matches this ROM. Import its definition on the Tune tab (ROM definitions)."
    }

    fun mafAssistClear() = _state.update { it.copy(mafAssist = MafAssistState()) }

    /** The layout of a ROM read from a real car, if RayTuned knows that ECU (size + a calibration ID it recognises). */
    private fun knownLayout(rom: ByteArray): RomLayout? =
        RomLayouts.all.firstOrNull { rom.size == it.size && it.calId(rom) != null }

    // ---- ROM definitions (EcuFlash XML) ---------------------------------------------

    fun importDefinitions(uris: List<Uri>) {
        if (uris.isEmpty()) return
        _state.update { it.copy(definitions = it.definitions.copy(busy = true, message = null)) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            val results = definitionStore.import(uris)
            val added = results.filterIsInstance<DefinitionStore.ImportResult.Added>()
            val rejected = results.filterIsInstance<DefinitionStore.ImportResult.Rejected>()
            val msg = buildString {
                append("Imported ${added.size} of ${results.size} file(s).")
                rejected.take(3).forEach { appendLine().append("✗ ${it.fileName}: ${it.reason}") }
                if (rejected.size > 3) appendLine().append("… and ${rejected.size - 3} more not imported")
            }
            reloadDefinitions(msg)
        }
    }

    fun clearDefinitions() {
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            definitionStore.deleteAll()
            reloadDefinitions("Removed all definition files.")
        }
    }

    /** Fetches the current WRX definition set from the subaru-dit-defs GitHub repo. Additive: only replaces a file if its ID matches one already here. */
    fun downloadLatestDefinitions() {
        _state.update { it.copy(definitions = it.definitions.copy(busy = true, message = null, downloadProgress = 0 to 0)) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            val message = try {
                val downloader = com.raytunes.definitions.DefinitionsDownloader
                var added = 0
                var replaced = 0
                var failed = 0
                var seen = 0
                // Each platform file streams straight from the network into the parser (they run 50+ MB),
                // saving one calibration at a time — the total count isn't known until it's done, so the
                // progress shown is a running count, not "i of N".
                downloader.listLatest().forEach { f ->
                    downloader.downloadAndSplit(f) { xmlId, bytes ->
                        seen++
                        _state.update { it.copy(definitions = it.definitions.copy(downloadProgress = seen to 0)) }
                        val result = try {
                            definitionStore.importBytes(xmlId, bytes)
                        } catch (e: Exception) {
                            DefinitionStore.ImportResult.Rejected(xmlId, e.message ?: e.javaClass.simpleName)
                        }
                        when (result) {
                            is DefinitionStore.ImportResult.Added -> { added++; if (result.replaced) replaced++ }
                            is DefinitionStore.ImportResult.Rejected -> failed++
                        }
                    }
                }
                buildString {
                    append("Downloaded $added definition(s) from GitHub (Jengacat's subaru-dit-defs)")
                    if (replaced > 0) append(" ($replaced updated)")
                    if (failed > 0) append(", $failed failed")
                    append(".")
                }
            } catch (e: Exception) {
                "Couldn't reach GitHub: ${e.message ?: e.javaClass.simpleName}"
            }
            reloadDefinitions(message)
        }
    }

    private fun reloadDefinitions(message: String?) {
        val set = definitionStore.load()
        definitionSet = set
        val rows = set.romDefinitions.map { d ->
            val r = set.resolve(d)
            DefinitionRow(d.xmlId, d.romId.summary, r.tables.size, d.romId.layout() != null)
        }.sortedBy { it.xmlId }
        val missing = set.romDefinitions.flatMap { set.resolve(it).missingIncludes }.distinct().sorted()
        _state.update {
            it.copy(
                definitions = DefinitionsInfo(
                    roms = rows,
                    bases = set.bases.map { b -> b.xmlId }.sorted(),
                    missingIncludes = missing,
                    busy = false,
                    message = message,
                ),
            )
        }
    }

    fun toastShown() {
        _state.update { it.copy(toast = null) }
    }

    /**
     * Probes Kind B (`00 03 37..47`, per-map) first, then falls back to Kind A (`00 03 48..4D`, single)
     * directly via SSM `0xA8`. Read-only and safe on any connected ECU.
     */
    fun readLaunchControl() {
        val s = session ?: return
        if (_state.value.launchControl.busy || romJobActive) return
        _state.update { it.copy(launchControl = it.launchControl.copy(busy = true, message = null, error = false)) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            try {
                val (detected, rpm, speedKph) = bus.withLock {
                    s.stopFastLogging()
                    val (r, spd) = readEngineAndSpeed(s)
                    val kind = LaunchControlKind.detect(
                        ecu = s.ecu,
                        platform = s.info?.vehicle?.platform,
                        calId = s.info?.calId,
                    )
                    Triple(kind, r, spd)
                }
                val running = rpm?.let { it > 500.0 }
                val msg = when (detected) {
                    is LaunchControlKind.BrzPerMap -> {
                        val st = detected.found.state
                        val effectiveRunning = running != false && st.map in 1..st.maps
                        appendConsole("Launch Control Kind C (BRZ) read (KEPT=${detected.found.keptHex()}): maps=${st.maps}, active=Map ${st.map}, now=${st.nowRpm}, lastMap=${detected.found.startsOnLastMap}")
                        when {
                            !effectiveRunning -> "Read OK (${st.maps} maps · start the engine to see the map in use)."
                            st.mapLaunchOff -> "Launch control is off on the currently active map (Map ${st.map})."
                            else -> null
                        }
                    }
                    is LaunchControlKind.PerMap -> {
                        val st = detected.state
                        appendConsole("Launch Control Kind B read (${st.headerHex()}): maps=${st.maps}, active=Map ${st.map}, now=${st.nowRpm}")
                        when {
                            running == false -> "Read OK (${st.maps} maps · start the engine to see which map and RPM are active)."
                            st.mapLaunchOff -> "Launch control is off on the currently active map (Map ${st.map})."
                            else -> null
                        }
                    }
                    is LaunchControlKind.Single -> {
                        val st = detected.state
                        appendConsole("Launch Control Kind A read (${st.rawHex()}): now=${st.nowRpm}, phone=${st.phoneRpm}, rom=${st.romRpm}")
                        when {
                            running == false -> "Read OK (engine off — start the engine to see the active launch RPM)."
                            st.mapLaunchOff -> "Launch control is turned off on the currently active map."
                            else -> null
                        }
                    }
                    is LaunchControlKind.Unsupported -> {
                        appendConsole("Launch Control read: unsupported (${detected.rawHex})")
                        "This ROM doesn't have phone launch control enabled (ECU answered ${detected.rawHex})."
                    }
                }
                _state.update {
                    it.copy(
                        launchControl = LaunchControlState(
                            busy = false,
                            kind = detected,
                            engineRunning = running,
                            speedKph = speedKph,
                            message = msg,
                            error = false,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                appendConsole("Launch Control read failed: $msg")
                _state.update {
                    it.copy(
                        launchControl = it.launchControl.copy(
                            busy = false,
                            message = "Couldn't read launch control: $msg",
                            error = true,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Writes a new phone Launch Control RPM (or clears back to ROM default when [rpm] is null).
     * For Kind B, [map] specifies which map (`1..maps`) to update; for Kind A, [map] is ignored.
     * Enforces: support check passed on this connection, engine running (> 500 RPM), car stopped (0 km/h).
     */
    fun setLaunchControlRpm(rpm: Int?, map: Int? = null) {
        val s = session ?: return
        val cur = _state.value.launchControl
        if (cur.busy || romJobActive) return
        val kind = cur.kind
        if (kind == null || kind is LaunchControlKind.Unsupported) {
            _state.update {
                it.copy(
                    launchControl = cur.copy(
                        message = "Read from the ECU first to confirm this ROM supports phone launch control.",
                        error = true,
                    ),
                )
            }
            return
        }
        _state.update { it.copy(launchControl = cur.copy(busy = true, message = null, error = false)) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            try {
                when (kind) {
                    is LaunchControlKind.BrzPerMap -> {
                        val targetMap = map ?: kind.found.state.map.takeIf { it in 1..kind.found.state.maps } ?: 1
                        val (afterFound, liveRpm, speedKph) = bus.withLock {
                            s.stopFastLogging()
                            val (r, spd) = readEngineAndSpeed(s)
                            if (r == null || r <= 500.0) {
                                error("Start the engine first (RPM must be above 500) before changing launch control.")
                            }
                            if (spd == null || spd > 1.0) {
                                error("Come to a complete stop (0 mph) before changing launch control.")
                            }
                            val updated = LaunchRpmBrz(s.ecu).set(targetMap, rpm)
                            Triple(updated, r, spd)
                        }
                        val after = afterFound.state
                        appendConsole("Launch Control Kind C (BRZ) set(Map $targetMap -> ${rpm ?: "ROM"}): KEPT=${afterFound.keptHex()}, active=Map ${after.map}, phone=${after.phoneRpm(targetMap)}, now=${after.nowRpm}")
                        val isActiveMap = after.map == targetMap
                        val msg = when {
                            rpm == null -> when {
                                after.off(targetMap) -> "Map $targetMap phone override cleared (launch control is off in this tune)."
                                else -> String.format(
                                    java.util.Locale.US,
                                    "Map %d reset to tune default: %,d RPM (confirmed by ECU).",
                                    targetMap,
                                    after.romRpm(targetMap) ?: 0,
                                )
                            }
                            isActiveMap && after.nowRpm != after.phoneRpm(targetMap) -> String.format(
                                java.util.Locale.US,
                                "Map %d stored %,d RPM — ECU is holding %,d RPM and will switch once the launch ends.",
                                targetMap,
                                after.phoneRpm(targetMap) ?: rpm,
                                after.nowRpm ?: (after.romRpm(targetMap) ?: 0),
                            )
                            isActiveMap -> String.format(
                                java.util.Locale.US,
                                "Map %d set to %,d RPM (active now, confirmed by ECU).",
                                targetMap,
                                after.nowRpm ?: rpm,
                            )
                            else -> String.format(
                                java.util.Locale.US,
                                "Map %d set to %,d RPM (stored in ECU; active map is Map %d).",
                                targetMap,
                                after.phoneRpm(targetMap) ?: rpm,
                                after.map,
                            )
                        }
                        _state.update {
                            it.copy(
                                launchControl = LaunchControlState(
                                    busy = false,
                                    kind = LaunchControlKind.BrzPerMap(afterFound),
                                    engineRunning = liveRpm > 500.0,
                                    speedKph = speedKph,
                                    message = msg,
                                    error = false,
                                ),
                            )
                        }
                    }

                    is LaunchControlKind.PerMap -> {
                        val targetMap = map ?: kind.state.map.coerceIn(1, kind.state.maps)
                        val (after, liveRpm, speedKph) = bus.withLock {
                            s.stopFastLogging()
                            val (r, spd) = readEngineAndSpeed(s)
                            if (r == null || r <= 500.0) {
                                error("Start the engine first (RPM must be above 500) before changing launch control.")
                            }
                            if (spd == null || spd > 1.0) {
                                error("Come to a complete stop (0 mph) before changing launch control.")
                            }
                            val updated = LaunchRpmMaps(s.ecu).set(targetMap, rpm)
                            Triple(updated, r, spd)
                        }
                        appendConsole("Launch Control Kind B set(Map $targetMap -> ${rpm ?: "ROM"}): header=${after.headerHex()}, phone=${after.phoneRpm(targetMap)}, now=${after.nowRpm}")
                        val isActiveMap = after.map == targetMap
                        val msg = when {
                            rpm == null -> when {
                                after.off(targetMap) -> "Map $targetMap phone override cleared (launch control is off in this tune)."
                                else -> String.format(
                                    java.util.Locale.US,
                                    "Map %d reset to tune default: %,d RPM (confirmed by ECU).",
                                    targetMap,
                                    after.romRpm(targetMap) ?: 0,
                                )
                            }
                            after.off(targetMap) -> String.format(
                                java.util.Locale.US,
                                "Map %d stored %,d RPM, but launch control is off on Map %d in this tune.",
                                targetMap,
                                after.phoneRpm(targetMap) ?: rpm,
                                targetMap,
                            )
                            isActiveMap && after.nowRpm != after.phoneRpm(targetMap) -> String.format(
                                java.util.Locale.US,
                                "Map %d stored %,d RPM — ECU is holding %,d RPM and will switch once the launch ends.",
                                targetMap,
                                after.phoneRpm(targetMap) ?: rpm,
                                after.nowRpm ?: (after.romRpm(targetMap) ?: 0),
                            )
                            isActiveMap -> String.format(
                                java.util.Locale.US,
                                "Map %d set to %,d RPM (active now, confirmed by ECU).",
                                targetMap,
                                after.nowRpm ?: rpm,
                            )
                            else -> String.format(
                                java.util.Locale.US,
                                "Map %d set to %,d RPM (stored in ECU; active map is Map %d).",
                                targetMap,
                                after.phoneRpm(targetMap) ?: rpm,
                                after.map,
                            )
                        }
                        _state.update {
                            it.copy(
                                launchControl = LaunchControlState(
                                    busy = false,
                                    kind = LaunchControlKind.PerMap(after),
                                    engineRunning = liveRpm > 500.0,
                                    speedKph = speedKph,
                                    message = msg,
                                    error = false,
                                ),
                            )
                        }
                    }

                    is LaunchControlKind.Single -> {
                        val (after, liveRpm, speedKph) = bus.withLock {
                            s.stopFastLogging()
                            val (r, spd) = readEngineAndSpeed(s)
                            if (r == null || r <= 500.0) {
                                error("Start the engine first (RPM must be above 500) before changing launch control.")
                            }
                            if (spd == null || spd > 1.0) {
                                error("Come to a complete stop (0 mph) before changing launch control.")
                            }
                            val updated = LaunchRpm(s.ecu).set(rpm)
                            Triple(updated, r, spd)
                        }
                        appendConsole("Launch Control Kind A set(${rpm ?: "ROM"}): ECU read back ${after.rawHex()} (now=${after.nowRpm}, phone=${after.phoneRpm})")
                        val msg = when {
                            rpm == null -> when {
                                after.mapLaunchOff -> "Cleared phone override (launch control is off on the current map)."
                                else -> String.format(java.util.Locale.US, "Reset to ROM default: %,d RPM (confirmed by ECU).", after.nowRpm ?: after.romRpm)
                            }
                            after.mapLaunchOff -> String.format(
                                java.util.Locale.US,
                                "Stored %,d RPM, but launch control is off on the current map.",
                                after.phoneRpm ?: rpm,
                            )
                            after.nowRpm != after.phoneRpm -> String.format(
                                java.util.Locale.US,
                                "Stored %,d RPM — ECU is currently holding %,d RPM and will switch once the launch ends.",
                                after.phoneRpm ?: rpm,
                                after.nowRpm ?: after.romRpm,
                            )
                            else -> String.format(java.util.Locale.US, "Launch control set to %,d RPM (confirmed by ECU).", after.nowRpm ?: rpm)
                        }
                        _state.update {
                            it.copy(
                                launchControl = LaunchControlState(
                                    busy = false,
                                    kind = LaunchControlKind.Single(after),
                                    engineRunning = liveRpm > 500.0,
                                    speedKph = speedKph,
                                    message = msg,
                                    error = false,
                                ),
                            )
                        }
                    }

                    is LaunchControlKind.Unsupported -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                appendConsole("Launch Control set failed: $msg")
                _state.update {
                    it.copy(
                        launchControl = it.launchControl.copy(
                            busy = false,
                            message = msg,
                            error = true,
                        ),
                    )
                }
            }
        }
    }

    /** Kind B & Kind C: clears phone launch RPM overrides on every map (`1..maps`) back to ROM defaults. */
    fun resetAllLaunchControlMaps() {
        val s = session ?: return
        val cur = _state.value.launchControl
        val kind = cur.kind
        if (cur.busy || romJobActive || (kind !is LaunchControlKind.PerMap && kind !is LaunchControlKind.BrzPerMap)) return
        _state.update { it.copy(launchControl = cur.copy(busy = true, message = null, error = false)) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            try {
                val (nextKind, mapsCount, liveRpm, speedKph) = bus.withLock {
                    s.stopFastLogging()
                    val (r, spd) = readEngineAndSpeed(s)
                    if (r == null || r <= 500.0) {
                        error("Start the engine first (RPM must be above 500) before resetting launch control.")
                    }
                    if (spd == null || spd > 1.0) {
                        error("Come to a complete stop (0 mph) before resetting launch control.")
                    }
                    when (kind) {
                        is LaunchControlKind.BrzPerMap -> {
                            val updated = LaunchRpmBrz(s.ecu).resetAll()
                            Quad4(LaunchControlKind.BrzPerMap(updated), updated.state.maps, r, spd)
                        }
                        is LaunchControlKind.PerMap -> {
                            val updated = LaunchRpmMaps(s.ecu).resetAll()
                            Quad4(LaunchControlKind.PerMap(updated), updated.maps, r, spd)
                        }
                        else -> error("Unsupported")
                    }
                }
                appendConsole("Launch Control resetAll complete ($mapsCount maps)")
                _state.update {
                    it.copy(
                        launchControl = LaunchControlState(
                            busy = false,
                            kind = nextKind,
                            engineRunning = liveRpm > 500.0,
                            speedKph = speedKph,
                            message = "All $mapsCount maps reset to tune defaults (confirmed by ECU).",
                            error = false,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                appendConsole("Launch Control resetAll failed: $msg")
                _state.update {
                    it.copy(
                        launchControl = it.launchControl.copy(
                            busy = false,
                            message = msg,
                            error = true,
                        ),
                    )
                }
            }
        }
    }

    /** Reads OBD-II Mode 01 PID 0x0C (RPM) and 0x0D (vehicle speed km/h) safely inside the bus lock. */
    private suspend fun readEngineAndSpeed(s: EcuSession): Pair<Double?, Double?> {
        val pids = runCatching { Obd2.readPids(s.ecu, listOf(0x0C, 0x0D)) }.getOrDefault(emptyMap())
        val rpm = pids[0x0C]?.takeIf { it.size >= 2 }?.let {
            (((it[0].toInt() and 0xFF) * 256) + (it[1].toInt() and 0xFF)) / 4.0
        }
        val speedKph = pids[0x0D]?.takeIf { it.isNotEmpty() }?.let { (it[0].toInt() and 0xFF).toDouble() }
        return rpm to speedKph
    }

    // ---- check engine light / trouble codes ---------------------------------------

    fun readCodes() {
        val s = session ?: return
        if (_state.value.codesBusy) return
        _state.update { it.copy(codesBusy = true, codesMessage = null) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            try {
                val report = bus.withLock { s.readDiagnostics() }
                _state.update { it.copy(diagnostics = report) }
                appendConsole("Codes: ${report.stored.size} stored, ${report.pending.size} pending, ${report.permanent.size} permanent")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(codesMessage = "Couldn't read codes: ${e.message}") }
            } finally {
                _state.update { it.copy(codesBusy = false) }
            }
        }
    }

    /** Saves a report of the current codes, then clears them and reads them again. */
    fun clearCodes() {
        val s = session ?: return
        if (_state.value.codesBusy) return
        _state.update { it.copy(codesBusy = true, codesMessage = null) }
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            try {
                bus.withLock {
                    val before = _state.value.diagnostics ?: s.readDiagnostics()
                    val saved = saveReport(before)
                    when (val result = s.clearCodes()) {
                        is ClearResult.Refused -> _state.update { it.copy(codesMessage = result.reason) }
                        ClearResult.Cleared -> {
                            appendConsole("Codes cleared. Report saved as ${saved.name}")
                            val after = runCatching { s.readDiagnostics() }.getOrNull()
                            _state.update {
                                it.copy(
                                    diagnostics = after,
                                    codesMessage = "Codes cleared. A copy of the codes was saved first (${saved.name}).",
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(codesMessage = "Couldn't clear codes: ${e.message}") }
            } finally {
                _state.update { it.copy(codesBusy = false) }
            }
        }
    }

    /** Writes the current report to a text file (for sharing). */
    fun currentReportFile(): File? {
        val report = _state.value.diagnostics ?: return null
        return runCatching { saveReport(report) }.getOrNull()
    }

    private fun saveReport(report: DiagnosticReport): File {
        codesDir.mkdirs()
        val stamp = java.time.LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
        val file = File(codesDir, "raytuned_codes_$stamp.txt")
        file.writeText(Diagnostics.formatReport(report, session?.info ?: _state.value.ecuInfo))
        return file
    }

    // ---- connection -------------------------------------------------------------

    fun selectTransport(choice: TransportChoice) {
        if (_state.value.connection == ConnectionState.Disconnected) {
            _state.update { it.copy(transport = choice) }
            prefs.edit().putString(KEY_TRANSPORT, choice.name).apply()
            if (choice == TransportChoice.Bluetooth) refreshBluetooth()
        }
    }

    fun refreshUsb() {
        _state.update {
            it.copy(
                openPortPresent = runCatching { findOpenPort() != null }.getOrDefault(false),
                usbVxPresent = runCatching { findObdxVxUsb() != null }.getOrDefault(false),
            )
        }
    }

    // ---- Bluetooth --------------------------------------------------------------

    fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /** Lists adapters already paired in phone Settings (no scanning needed). */
    @SuppressLint("MissingPermission")
    fun refreshBluetooth() {
        if (!hasBluetoothPermission()) {
            _state.update { it.copy(btPermission = false, btDevices = emptyList()) }
            return
        }
        val adapter = bluetoothAdapter()
        val devices = runCatching {
            adapter?.bondedDevices.orEmpty().map { BtDevice(it.name ?: it.address, it.address) }.sortedBy { it.name }
        }.getOrDefault(emptyList())
        _state.update { st ->
            val saved = st.btAddress ?: prefs.getString(KEY_BT_ADDRESS, null)
            st.copy(
                btPermission = true,
                btEnabled = adapter?.isEnabled == true,
                btDevices = devices,
                btAddress = saved?.takeIf { a -> devices.any { it.address == a } } ?: devices.singleOrNull()?.address,
            )
        }
    }

    fun selectBluetoothDevice(address: String) {
        _state.update { it.copy(btAddress = address) }
        prefs.edit().putString(KEY_BT_ADDRESS, address).apply()
    }

    private fun bluetoothAdapter(): BluetoothAdapter? =
        (getApplication<Application>().getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun connect() {
        if (_state.value.connection != ConnectionState.Disconnected) return
        // A ROM read/write from a closed screen may still hold the cable: never open it twice.
        if (romJobStillRunning()) return
        _state.update { it.copy(connection = ConnectionState.Connecting, error = null) }
        connectJob = viewModelScope.launch(Dispatchers.IO + crashGuard) {
            var link: EcuLink? = null
            try {
                link = createLink()
                if (_state.value.showTraffic) link.trafficListener = this@MainViewModel::appendConsole
                appendConsole("Connecting via ${link.displayName}...")
                val s = EcuSession(link)
                s.subUdsDefinitions = if (subUdsLoaded) subUdsDefinitions else loadInitialSubUds()
                s.ecuIdTable = ecuIdTable
                s.fa24Dids = fa24Dids
                s.open()
                session = s
                // The adapter is open. If the car doesn't answer (ignition off, no car), stay connected to the
                // adapter and keep asking every few seconds, instead of dropping it.
                var info: EcuInfo? = null
                var waiting = false
                while (info == null) {
                    try {
                        info = s.identify()
                    } catch (e: NoEcuAnswerException) {
                        if (!waiting) {
                            waiting = true
                            appendConsole("Adapter connected. Waiting for the car: turn the ignition ON.")
                            _state.update { it.copy(connection = ConnectionState.WaitingForCar, ecuInfo = null) }
                        }
                        delay(3000)
                    }
                }
                dyno.applyVehiclePlatform(info.vehicle.platform)
                // Probe read-only Flex Fuel once before live logging starts:
                // turbo cars use 0xA8 (00 03 30..35), BRZ/FR-S/86 use 0x23 (000EE000 + FFF8FFB6).
                val shouldProbeFlex = info.vehicle.platform in setOf(
                    Platform.WRX_VA, Platform.WRX_VA_LATE, Platform.FORESTER_XT_SJ,
                    Platform.LEVORG_VM, Platform.BRZ_GEN1, Platform.OTHER_SUBARU, Platform.UNKNOWN,
                )
                val isBrzFlex = LaunchControlKind.isBrzPlatform(info.vehicle.platform, info.calId)
                val (flexInitial, flexRunning) = if (shouldProbeFlex) {
                    val (rpmNow, _) = readEngineAndSpeed(s)
                    val running = rpmNow != null && rpmNow > 500.0
                    val detected = runCatching {
                        FlexFuel.detectForPlatform(s.ecu, info.vehicle.platform, info.calId, engineRunning = running)
                    }.getOrNull()
                    detected to running
                } else {
                    null to false
                }
                s.flexFuelSupported = flexInitial != null
                if (flexInitial != null) {
                    appendConsole("Flex fuel detected (${flexInitial.rawHex()}): ${flexInitial.ethanolPct}%, status=${flexInitial.statusLabel()}")
                }
                val available = LoggingLayout.filterLoggingParams(s.availableParams())
                val match = s.ecuMatch
                _state.update { st ->
                    val kept = LoggingLayout.resolveLayout(available, loadSavedOrder(), info.vehicle.platform)
                    st.copy(
                        connection = ConnectionState.Connected,
                        canWriteTunes = s.link.canWriteTunes,
                        canReadRom = s.canReadRom,
                        // s.link.canWriteTunes, not just canReadRom: a ROM write needs a wired, trusted
                        // link (a raw-CAN cable, or an OBDX Pro VX over its own USB cable) — never Bluetooth.
                        canWriteRom = s.canReadRom && s.link.canWriteTunes && EngineFlasher.WRITE_ENABLED &&
                            (s.engineSecurityProfile != null || info.vehicle.platform == Platform.BRZ_GEN1),
                        ecuInfo = info,
                        ecuMatch = match,
                        available = available,
                        selectedOrder = kept,
                        flexFuel = if (flexInitial != null) {
                            FlexFuelState(
                                supported = true,
                                reading = flexInitial,
                                engineRunning = flexRunning,
                                isBrz = isBrzFlex,
                            )
                        } else {
                            FlexFuelState()
                        },
                    )
                }
                val carId = info.romId ?: info.udsEcuId ?: "none"
                val usedId = match?.ecuId ?: "none"
                appendConsole(
                    "Connected. VIN ${info.vin ?: "unknown"}, calibration ${info.calId ?: "none"}, " +
                        "ECU ID $carId -> logger ID $usedId (${match?.kind ?: "NONE"}), ${available.size} parameters available.",
                )
                lastFastLoggingStatus = null
                startPolling(s)
            } catch (e: CancellationException) {
                if (session == null) runCatching { link?.close() }
                throw e
            } catch (e: Exception) {
                runCatching { link?.close() }
                session = null
                val msg = e.message ?: e.toString()
                appendConsole("Error: $msg")
                _state.update { it.copy(connection = ConnectionState.Disconnected, error = msg) }
            }
        }
    }

    fun disconnect() {
        viewModelScope.launch(Dispatchers.IO + crashGuard) {
            connectJob?.cancelAndJoin()
            connectJob = null
            backupJob?.cancelAndJoin()
            backupJob = null
            writeJob?.cancelAndJoin()
            writeJob = null
            pollJob?.cancelAndJoin()
            teardown(null)
            appendConsole("Disconnected.")
        }
    }

    private suspend fun teardown(error: String?) {
        dyno.disarm()
        stopLoggingInternal()
        runCatching { session?.disconnect() }
        session = null
        pollJob = null
        _state.update {
            it.copy(
                connection = ConnectionState.Disconnected, canWriteTunes = false, canReadRom = false, canWriteRom = false,
                ecuInfo = null, ecuMatch = null, available = emptyList(), diagnostics = null, codesMessage = null,
                fastProbe = FastProbeState(), preflightVolts = null,
                launchControl = LaunchControlState(), flexFuel = FlexFuelState(),
                live = emptyMap(), liveMin = emptyMap(), liveMax = emptyMap(), sampleRateHz = 0.0, error = error,
            )
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun createLink(): EcuLink = when (_state.value.transport) {
        TransportChoice.OpenPort -> {
            val device = findOpenPort()
                ?: throw IOException("Tactrix OpenPort not found. Plug it into the phone with a USB-OTG adapter.")
            if (!requestUsbPermission(device)) throw IOException("USB permission was denied.")
            CanLink(OpenPort2Transport(usbManager, device))
        }
        TransportChoice.ObdxVxUsb -> {
            val driver = findObdxVxUsb()
                ?: throw IOException("OBDX Pro VX not found over USB. Plug it in with a USB-OTG adapter, and unplug other USB adapters.")
            if (!requestUsbPermission(driver.device)) throw IOException("USB permission was denied.")
            // Prefer the VX's native DVI binary mode (fast); fall back to ELM text mode automatically.
            ObdxVxLink.usb(usbManager, driver)
        }
        TransportChoice.Bluetooth -> {
            if (!hasBluetoothPermission()) throw IOException("Allow Bluetooth access first.")
            val adapter = bluetoothAdapter() ?: throw IOException("This phone has no Bluetooth.")
            if (!adapter.isEnabled) throw IOException("Bluetooth is turned off.")
            val address = _state.value.btAddress ?: throw IOException("Pick your Bluetooth adapter from the list.")
            val device = adapter.getRemoteDevice(address)
            // The home-built RayTuned adapter speaks SLCAN; the OBDX Pro VX is a trusted ELM327 that may
            // also read the ROM; any other Bluetooth adapter is a plain ELM327 (logging and codes only).
            val btName = runCatching { device.name }.getOrNull()
            when {
                SlcanTransport.isRayTunedAdapter(btName) -> CanLink(SlcanTransport.bluetooth(device), wired = false)
                // The OBDX Pro VX: try native DVI over Bluetooth (fast), fall back to ELM automatically.
                Elm327Link.isObdxVx(btName) -> ObdxVxLink.bluetooth(device)
                else -> Elm327Link.bluetooth(device)
            }
        }
    }

    private fun findOpenPort(): UsbDevice? = usbManager.deviceList.values.firstOrNull {
        it.vendorId == OpenPort2Transport.VENDOR_ID && it.productId == OpenPort2Transport.PRODUCT_ID
    }

    // OBDX Pro VX over USB: STM32 virtual COM port (VID 0x0483 / PID 0x5740), the runtime serial mode the
    // OBDX Pro Manager uses. (0x1EAF/0x0004 is its STM32/Maple DFU firmware-update mode — not for data.)
    private val vxUsbProber by lazy {
        UsbSerialProber(ProbeTable().addProduct(0x0483, 0x5740, CdcAcmSerialDriver::class.java))
    }

    /**
     * The OBDX Pro VX over USB. Matches its STM32 virtual COM port id; if that isn't seen, falls back to
     * the first USB-serial device that isn't the Tactrix OpenPort (plug in only the VX). Beta.
     */
    private fun findObdxVxUsb(): UsbSerialDriver? =
        vxUsbProber.findAllDrivers(usbManager).firstOrNull()
            ?: UsbSerialProber.getDefaultProber().findAllDrivers(usbManager).firstOrNull {
                it.device.vendorId != OpenPort2Transport.VENDOR_ID || it.device.productId != OpenPort2Transport.PRODUCT_ID
            }

    private suspend fun requestUsbPermission(device: UsbDevice): Boolean {
        val app = getApplication<Application>()
        if (usbManager.hasPermission(device)) return true
        return withTimeoutOrNull(30_000L) {
            suspendCancellableCoroutine { cont ->
                val resumed = AtomicBoolean(false)
                val action = "${app.packageName}.USB_PERMISSION"
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        val extraDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                        }
                        if (extraDevice != null && extraDevice.deviceId != device.deviceId) return
                        if (resumed.compareAndSet(false, true)) {
                            runCatching { app.unregisterReceiver(this) }
                            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                            if (cont.isActive) cont.resume(granted)
                        }
                    }
                }
                ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
                val pi = PendingIntent.getBroadcast(
                    app,
                    0,
                    Intent(action).setPackage(app.packageName),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                usbManager.requestPermission(device, pi)
                cont.invokeOnCancellation {
                    if (resumed.compareAndSet(false, true)) {
                        runCatching { app.unregisterReceiver(receiver) }
                    }
                }
            }
        } ?: false
    }

    // ---- live data --------------------------------------------------------------

    @Volatile private var minMaxVersion = 0

    /** Start min/max over from the current values. */
    fun resetMinMax() {
        minMaxVersion++
        _state.update { it.copy(liveMin = it.live, liveMax = it.live) }
    }

    private fun startPolling(s: EcuSession) {
        pollJob = viewModelScope.launch(Dispatchers.IO + crashGuard) {
            var failures = 0
            var windowStart = System.nanoTime()
            var windowCount = 0
            var streamWindowCount = 0
            var lastSampleValues: Map<String, Double>? = null
            var lastWrittenNs = 0L
            var lastUiUpdate = 0L
            val localMin = HashMap<String, Double>()
            val localMax = HashMap<String, Double>()
            var seenMinMaxVersion = minMaxVersion

            // 3-second averaged performance breakdown printed to the Console.
            var perfStart = System.nanoTime()
            var perfCount = 0
            var perfUniqueCount = 0
            var sumTotalMs = 0.0
            var sumObdMs = 0.0
            var sumSubMs = 0.0
            var sumM22Ms = 0.0
            var sumTxFfMs = 0.0
            var sumFfFcMs = 0.0
            var sumFcDoneMs = 0.0
            var isoCount = 0
            var lastRxFrames = 0
            var sumRetries = 0
            var lastRetryReason: String? = null
            var flexLostSinceNs = 0L

            while (isActive) {
                val st = _state.value
                val timing = perf.wantsCarSpeed
                val dynoArmed = dyno.wantsLiveSamples
                val selected = buildList {
                    addAll(st.selectedParams)
                    if (st.flexFuel.supported) {
                        for (fp in FlexFuelParams.all) {
                            if (st.available.any { it.id == fp.id } && none { it.id == fp.id }) {
                                add(fp)
                            }
                        }
                    }
                    if (timing) {
                        val subUdsSpeed = st.available.firstOrNull {
                            it.id in setOf("subuds_J13", "subuds_P9", "subuds_D10C5") ||
                                it.name.equals("Vehicle Speed", ignoreCase = true)
                        }
                        val speedParam = subUdsSpeed ?: StandardParams.get("speed")
                        val hasSpeed = any {
                            it.id in setOf("subuds_J13", "subuds_P9", "subuds_D10C5", "speed") ||
                                it.name.equals("Vehicle Speed", ignoreCase = true)
                        }
                        if (speedParam != null && !hasSpeed) add(speedParam)
                    }
                    if (dynoArmed) {
                        val rpmParam = st.available.firstOrNull {
                            it.id in setOf("subuds_J01", "subuds_P8", "subuds_D700C") ||
                                it.name.equals("Engine Speed", ignoreCase = true)
                        } ?: StandardParams.get("rpm")
                        val hasRpm = any {
                            it.id in setOf("subuds_J01", "subuds_P8", "subuds_D700C", "rpm") ||
                                it.name.equals("Engine Speed", ignoreCase = true)
                        }
                        if (rpmParam != null && !hasRpm) add(rpmParam)

                        val tpsParam = st.available.firstOrNull {
                            it.id in setOf("subuds_J15", "subuds_P74", "subuds_D7011") ||
                                it.name.equals("Throttle Position", ignoreCase = true)
                        } ?: StandardParams.get("throttle")
                        val hasTps = any {
                            it.id in setOf("subuds_J15", "subuds_P74", "subuds_D7011", "throttle") ||
                                it.name.equals("Throttle Position", ignoreCase = true)
                        }
                        if (tpsParam != null && !hasTps) add(tpsParam)
                    }
                }
                if (selected.isEmpty() || bus.isLocked || romJobActive) {
                    delay(100) // paused while the ROM is being read or written
                    continue
                }
                try {
                    val values = bus.withLock { s.sample(selected) }
                    if (s.fastLoggingStatus != lastFastLoggingStatus) {
                        lastFastLoggingStatus = s.fastLoggingStatus
                        lastFastLoggingStatus?.let { appendConsole(it) }
                    }
                    if (s.subUdsProblem != lastSubUdsProblem) {
                        lastSubUdsProblem = s.subUdsProblem
                        appendConsole(lastSubUdsProblem?.let { "Subaru RAM logging (SUBUDS): $it" } ?: "Subaru RAM logging (SUBUDS) is working.")
                    }
                    if (s.mode22Problem != lastMode22Problem) {
                        lastMode22Problem = s.mode22Problem
                        appendConsole(lastMode22Problem?.let { "Logging (mode 22): $it" } ?: "Logging (mode 22) is working via ${s.mode22Route}.")
                    }
                    val speedMph = if (timing || dynoArmed) {
                        (values["subuds_J13"] ?: values["subuds_P9"])?.let { it * 0.621371 }
                            ?: values["subuds_D10C5"]
                            ?: values["speed"]
                    } else null
                    if (timing) {
                        speedMph?.let { perf.onCarSpeed(android.os.SystemClock.elapsedRealtimeNanos() / 1e6, it) }
                    }
                    if (dynoArmed) {
                        val rpm = values["subuds_J01"] ?: values["subuds_P8"] ?: values["subuds_D700C"] ?: values["rpm"]
                        if (rpm != null) {
                            val tps = values["subuds_J28"] ?: values["subuds_P73"]
                                ?: values["subuds_J15"] ?: values["subuds_P74"] ?: values["subuds_D7011"] ?: values["throttle"]
                            // SUBUDS baro (J09, P24, D7033, DF433) are psi/psia; OBD baro is kPa.
                            val baroPsi = values["subuds_J09"] ?: values["subuds_P24"] ?: values["subuds_D7033"] ?: values["subuds_DF433"]
                            val baroInHg = baroPsi?.let { it * 2.036021 } ?: values["baro"]?.let { it * 0.2952998 }
                            // J08 / P25 are gauge psi; RH850 D76AF is absolute psia -> subtract baro for gauge psi.
                            val boost = values["subuds_J08"]
                                ?: values["subuds_P25"]
                                ?: values["subuds_D76AF"]?.let { psia -> psia - (baroPsi ?: 14.696) }
                                ?: values["boost"]
                            // J03, P11, DF40F, and OBD iat are all already decoded in °F.
                            val iatF = values["subuds_J03"] ?: values["subuds_P11"] ?: values["subuds_DF40F"] ?: values["iat"]
                            dyno.onSample(
                                com.raytunes.perf.DynoSample(
                                    tMs = android.os.SystemClock.elapsedRealtimeNanos() / 1e6,
                                    rpm = rpm,
                                    throttlePct = tps,
                                    boostPsi = boost,
                                    iatF = iatF,
                                    baroInHg = baroInHg,
                                    speedMph = speedMph,
                                ),
                            )
                        }
                    }
                    failures = 0
                    val now = System.nanoTime()
                    // Subaru's 0x2A periodic stream pushes CAN frames at 100 Hz, but the ECU's own
                    // diagnostic RAM only refreshes every ~40 ms (~25 Hz) — 3 out of 4 frames are
                    // exact duplicates. Only write/count samples when at least one channel changed
                    // (plus a 500 ms heartbeat at KOEO) so CSVs have no duplicate bloat and the Hz
                    // readout reflects the true unique data rate.
                    val changed = lastSampleValues == null || values != lastSampleValues
                    val heartbeatDue = (now - lastWrittenNs) >= 500_000_000L
                    val emitSample = changed || heartbeatDue
                    if (emitSample) {
                        lastSampleValues = values
                        lastWrittenNs = now
                    }

                    val w = writer
                    if (w != null && emitSample) {
                        try {
                            w.write(values)
                        } catch (e: IOException) {
                            appendConsole("Logging stopped (storage error): ${e.message ?: e.javaClass.simpleName}")
                            stopLoggingInternal()
                            _state.update { it.copy(error = "Logging stopped: couldn't write to storage (${e.message ?: "disk full?"}).") }
                        }
                    }

                    if (seenMinMaxVersion != minMaxVersion) {
                        localMin.clear()
                        localMax.clear()
                        seenMinMaxVersion = minMaxVersion
                    }
                    values.forEach { (k, v) ->
                        if (!v.isNaN()) {
                            localMin[k] = localMin[k]?.let { minOf(it, v) } ?: v
                            localMax[k] = localMax[k]?.let { maxOf(it, v) } ?: v
                        }
                    }

                    streamWindowCount++
                    if (emitSample) windowCount++
                    val elapsed = (now - windowStart) / 1e9
                    var rate = _state.value.sampleRateHz
                    var rateUpdated = false
                    if (elapsed >= 1.0) {
                        rate = windowCount / elapsed
                        windowStart = now
                        windowCount = 0
                        streamWindowCount = 0
                        rateUpdated = true
                    }

                    s.lastSampleStats?.let { stats ->
                        perfCount++
                        if (emitSample) perfUniqueCount++
                        sumTotalMs += stats.totalMs
                        sumObdMs += stats.obdMs
                        sumSubMs += stats.subUdsMs
                        sumM22Ms += stats.mode22Ms
                        stats.subUdsTiming?.let { t ->
                            isoCount++
                            sumTxFfMs += t.txToFirstMs
                            sumFfFcMs += t.ffToFcMs
                            sumFcDoneMs += t.fcToDoneMs
                            lastRxFrames = t.rxFrames
                        }
                        if (stats.subUdsRetries > 0) {
                            sumRetries += stats.subUdsRetries
                            lastRetryReason = stats.subUdsRetryReason
                        }
                        val perfElapsed = (now - perfStart) / 1e9
                        if (perfElapsed >= 3.0 && perfCount > 0) {
                            val avgHz = perfCount / perfElapsed
                            val uniqueHz = perfUniqueCount / perfElapsed
                            val avgTotal = sumTotalMs / perfCount
                            val line = buildString {
                                append(String.format(java.util.Locale.US, "Perf: %.1f Hz unique / %.1f Hz CAN (%.1f ms)", uniqueHz, avgHz, avgTotal))
                                if (stats.subUdsParams > 0) {
                                    append(String.format(java.util.Locale.US, " | SUBUDS %.1f ms (%d vals", sumSubMs / perfCount, stats.subUdsParams))
                                    stats.subUdsPlan?.let { append(", $it") }
                                    if (isoCount > 0) {
                                        append(
                                            String.format(
                                                java.util.Locale.US,
                                                ", %df: tx->ff %.1f, fc %.1f, cf %.1f ms",
                                                lastRxFrames,
                                                sumTxFfMs / isoCount,
                                                sumFfFcMs / isoCount,
                                                sumFcDoneMs / isoCount,
                                            ),
                                        )
                                    }
                                    append(")")
                                }
                                if (stats.obdPids > 0) {
                                    append(String.format(java.util.Locale.US, " | OBD %.1f ms (%d pids, batch=%d)", sumObdMs / perfCount, stats.obdPids, stats.obdBatchSize))
                                }
                                if (stats.mode22Params > 0) {
                                    append(String.format(java.util.Locale.US, " | M22 %.1f ms (%d vals)", sumM22Ms / perfCount, stats.mode22Params))
                                }
                                if (sumRetries > 0) {
                                    append(" | RETRIES: $sumRetries")
                                    lastRetryReason?.let { append(" ($it)") }
                                }
                            }
                            appendConsole(line)
                            perfStart = now
                            perfCount = 0
                            perfUniqueCount = 0
                            sumTotalMs = 0.0; sumObdMs = 0.0; sumSubMs = 0.0; sumM22Ms = 0.0
                            sumTxFfMs = 0.0; sumFfFcMs = 0.0; sumFcDoneMs = 0.0; isoCount = 0
                            sumRetries = 0; lastRetryReason = null
                        }
                    }

                    // Throttle Compose UI updates to ~20 fps so high-rate logging doesn't burn CPU on recomposition.
                    if (rateUpdated || now - lastUiUpdate >= 50_000_000L) {
                        lastUiUpdate = now
                        val minSnap = HashMap(localMin)
                        val maxSnap = HashMap(localMax)
                        val liveRpmNow = values["subuds_J01"] ?: values["subuds_P8"] ?: values["subuds_D700C"] ?: values["rpm"]
                        val liveRunning = liveRpmNow != null && liveRpmNow > 500.0
                        val liveFlex = if (st.flexFuel.supported) FlexFuel.Reading.fromLiveValues(values) else null
                        if (liveFlex != null && liveRunning && liveFlex.status == FlexFuel.STATUS_LOST) {
                            if (flexLostSinceNs == 0L) flexLostSinceNs = now
                        } else {
                            flexLostSinceNs = 0L
                        }
                        val lostWarn = flexLostSinceNs != 0L && (now - flexLostSinceNs) >= 2_000_000_000L
                        _state.update { cur ->
                            val nextFlex = if (cur.flexFuel.supported) {
                                cur.flexFuel.copy(
                                    reading = liveFlex ?: cur.flexFuel.reading,
                                    engineRunning = liveRunning,
                                    lostWarningActive = lostWarn,
                                )
                            } else {
                                cur.flexFuel
                            }
                            cur.copy(
                                live = values,
                                liveMin = minSnap,
                                liveMax = maxSnap,
                                sampleRateHz = rate,
                                samplesLogged = w?.samples ?: cur.samplesLogged,
                                flexFuel = nextFlex,
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    appendConsole("Read error: ${e.message}")
                    if (failures >= 5) {
                        appendConsole("Lost connection to the ECU.")
                        teardown("Lost connection to the ECU")
                        return@launch
                    }
                    delay(200)
                }
            }
        }
    }

    fun toggleParam(id: String) {
        if (id in _state.value.selectedIds) removeParam(id) else addParam(id)
    }

    /** Adds a value to the end of the Live screen, preferring its SUBUDS twin when available. */
    fun addParam(id: String) {
        if (_state.value.logging) return // log columns are fixed while a log is running
        val availableIds = _state.value.available.map { it.id }.toSet()
        val preferred = SubUdsDefinitions.preferSubuds(listOf(id), availableIds).first()
        if (preferred !in availableIds) return
        setOrder { if (preferred in it) it else it + preferred }
    }

    fun removeParam(id: String) {
        if (_state.value.logging) return
        setOrder { it - id }
    }

    /** Moves a value up (-1) or down (+1) on the Live screen. Allowed while logging. */
    fun moveParam(id: String, delta: Int) {
        setOrder { order ->
            val from = order.indexOf(id)
            val to = from + delta
            if (from < 0 || to !in order.indices) order
            else order.toMutableList().apply { add(to, removeAt(from)) }
        }
    }

    fun resetLayout() {
        if (_state.value.logging) return
        val defaults = LoggingLayout.defaultLayout(_state.value.available, _state.value.ecuInfo?.vehicle?.platform)
        setOrder { _ -> defaults }
    }

    private fun setOrder(change: (List<String>) -> List<String>) {
        _state.update { it.copy(selectedOrder = change(it.selectedOrder)) }
        prefs.edit().putString(KEY_LIVE_ORDER, _state.value.selectedOrder.joinToString(",")).apply()
    }

    /** Shows [p], and every other value of the same quantity, in the next unit until the app closes. */
    fun showNextUnit(p: Parameter) {
        _state.update { it.copy(units = p.nextUnits(it.units)) }
    }

    /** Saves [unit] as the default for its quantity and shows it; null goes back to the unit as decoded. */
    fun setDefaultUnit(quantity: Quantity, unit: DisplayUnit?) {
        _state.update {
            if (unit == null) {
                it.copy(defaultUnits = it.defaultUnits - quantity, units = it.units - quantity)
            } else {
                it.copy(defaultUnits = it.defaultUnits + (quantity to unit), units = it.units + (quantity to unit))
            }
        }
        prefs.edit().putStringSet(KEY_LIVE_UNITS, _state.value.defaultUnits.values.map { it.name }.toSet()).apply()
    }

    private fun loadSavedOrder(): List<String> =
        prefs.getString(KEY_LIVE_ORDER, null)?.split(",")?.filter { it.isNotBlank() } ?: emptyList()

    // ---- logging ----------------------------------------------------------------

    fun startLogging() {
        val s = session ?: return
        if (writer != null) return
        val st = _state.value
        val selected = st.selectedParams
        if (selected.isEmpty()) return
        val w = logger.start(StandardParams.withInputs(selected), s.info, BuildConfig.VERSION_NAME)
        writer = w
        _state.update { it.copy(logging = true, loggingFile = w.csvFile.name, samplesLogged = 0) }
        appendConsole("Logging to ${w.csvFile.name}")
    }

    fun stopLogging() {
        stopLoggingInternal()
    }

    private fun stopLoggingInternal() {
        val w = writer ?: return
        writer = null
        runCatching { w.close() }
        appendConsole("Saved ${w.csvFile.name} (${w.samples} samples)")
        _state.update { it.copy(logging = false, loggingFile = null) }
        refreshLogs()
    }

    fun refreshLogs() {
        _state.update { it.copy(logFiles = logger.list()) }
    }

    fun deleteLog(csv: File) {
        logger.delete(csv)
        refreshLogs()
    }

    // ---- console ----------------------------------------------------------------

    fun setShowTraffic(on: Boolean) {
        _state.update { it.copy(showTraffic = on) }
        session?.link?.trafficListener = if (on) this::appendConsole else null
    }

    fun clearConsole() {
        _state.update { it.copy(console = emptyList()) }
    }

    private fun appendConsole(line: String) {
        if (BuildConfig.DEBUG) android.util.Log.i("RayTuned", line)
        val stamped = "${LocalTime.now().format(timeFmt)}  $line"
        _state.update { it.copy(console = (it.console + stamped).takeLast(300)) }
    }

    override fun onCleared() {
        cleared = true
        perf.close()
        dyno.disarm()
        runCatching { writer?.close() }
        val s = session
        // A running ROM read/write keeps the cable and disconnects itself when done (see romJob):
        // cutting the link here would stop a write halfway.
        val romJobRunning = listOfNotNull(backupJob, writeJob).any { it.isActive }
        if (s != null && !romJobRunning) CoroutineScope(Dispatchers.IO).launch { runCatching { s.disconnect() } }
        super.onCleared()
    }
}
