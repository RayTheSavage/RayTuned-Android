package com.raytunes.session

import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.Obd2
import com.raytunes.rom.RomLayout
import com.raytunes.transport.u
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.Locale

/**
 * Checks that must pass before the ECU's flash is erased. Once the erase starts, the ECU holds no
 * working ROM until the write finishes, so a supply brownout or a missing backup can't be undone.
 */
object WritePreflight {
    /** Below this the write is refused. Engine off, ignition on, a healthy battery reads ~12.4 V+. */
    const val MIN_VOLTS = 12.0

    /** The ECU's own supply voltage, or null if it doesn't report one. */
    suspend fun batteryVolts(ecu: EcuClient): Double? = try {
        Obd2.readVoltage(ecu)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * A message saying why the write must not start, or null if the voltage is fine. An ECU that
     * doesn't report voltage at all (some bench rigs) is not refused here: the caller warns instead.
     */
    fun voltageProblem(volts: Double?): String? =
        if (volts != null && (!volts.isFinite() || volts < MIN_VOLTS)) {
            if (!volts.isFinite()) {
                "Battery voltage reading is invalid ($volts). Check the connection and try again. Nothing was changed."
            } else {
                "Battery voltage is too low to flash safely (%.1f V, needs at least %.1f V). Put a charger or bench supply on it and try again. Nothing was changed."
                    .format(Locale.US, volts, MIN_VOLTS)
            }
        } else null

    /**
     * A message refusing a write if the engine is currently running (OBD PID 0x0C > 50 rpm), or null
     * if the engine is off or the ECU doesn't report RPM (e.g. a bench rig).
     */
    suspend fun engineOffProblem(ecu: EcuClient): String? {
        val data = try {
            Obd2.readPids(ecu, listOf(0x0C))[0x0C]
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        if (data.size < 2) return null
        val rpm = (data.u(0) * 256 + data.u(1)) / 4.0
        return if (rpm > 50.0) {
            "Engine is running (${rpm.toInt()} rpm). Turn the engine OFF (ignition ON only) before writing a ROM."
        } else null
    }

    /**
     * The newest already-saved ROM that can stand in for a fresh backup of this ECU, or null.
     * [candidates] must be newest first. A file qualifies if it's not [exclude] (the ROM about to be
     * written), is a full-size ROM with this ECU's calibration ID and valid checksums. It still has
     * to be proven identical to the ECU with [ecuMatches] before it's trusted.
     */
    fun findSavedBackup(candidates: List<File>, exclude: File? = null, expectedSize: Int, ecuCalId: String?, layout: RomLayout): File? {
        if (ecuCalId == null) return null
        val skip = exclude?.let { ex -> runCatching { ex.canonicalPath }.getOrElse { ex.absolutePath } }
        return candidates.firstOrNull { f ->
            f.length() == expectedSize.toLong() &&
                (skip == null || runCatching { f.canonicalPath }.getOrElse { f.absolutePath } != skip) &&
                runCatching {
                    val rom = f.readBytes()
                    layout.calId(rom) == ecuCalId && layout.checksum.isValid(rom)
                }.getOrDefault(false)
        }
    }

    /**
     * Reads the ECU once (with [read]: given a length and a progress callback, returns that many bytes
     * from address 0) and checks it's byte-for-byte [saved]. A saved backup was itself read twice and
     * compared, so an ECU that still matches it needs no new backup. False if it differs or the read
     * fails (the caller then makes a fresh backup instead).
     */
    suspend fun ecuMatches(saved: ByteArray, onProgress: (Double) -> Unit = {}, read: suspend (Int, (Double) -> Unit) -> ByteArray): Boolean =
        try {
            read(saved.size, onProgress).contentEquals(saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }

    /** The 2015–2021 (SSM) case: read straight off the ECU, no unlock needed. */
    suspend fun ecuMatches(ecu: EcuClient, saved: ByteArray, onProgress: (Double) -> Unit = {}): Boolean =
        ecuMatches(saved, onProgress) { len, prog -> RomReader.read(ecu, maxLength = len, onProgress = prog) }

    /**
     * A message saying why [backup] can't be relied on to restore this ECU, or null if it's good:
     * it must be the whole ROM, the same size as the one about to be written, and it has already
     * passed the read-twice-and-compare check (RomReader.backup throws otherwise).
     */
    fun backupProblem(backup: RomBackup, expectedSize: Int): String? = when {
        backup.stoppedAt != null ->
            "The ECU's current ROM could only be backed up as far as 0x%06X, so it couldn't be restored if the write failed. Won't write. Nothing was changed."
                .format(backup.stoppedAt)
        backup.rom.size != expectedSize ->
            "The ECU's current ROM is ${backup.rom.size / 1024} KB but this file is ${expectedSize / 1024} KB. Wrong ROM for this ECU. Won't write. Nothing was changed."
        else -> null
    }
}
