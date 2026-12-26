package com.raytunes.rom

import java.io.File

/** Result of importing an external `.bin` tune/ROM file into RayTuned's `roms/` folder. */
sealed class RomImportResult {
    data class Imported(
        val file: File,
        val calId: String?,
        val checksumValid: Boolean?,
        val message: String,
    ) : RomImportResult()

    data class Rejected(val reason: String) : RomImportResult()
}

/**
 * Validates and copies an external `.bin` tune file (e.g. emailed by a tuner) into RayTuned's
 * `roms/` directory without overwriting existing backups and without modifying a single byte of
 * the ROM image itself.
 */
object RomImporter {
    /** Hard cap so accidentally picking a large media file can never cause an OOM. */
    const val MAX_IMPORT_BYTES = 8 * 1024 * 1024

    private const val BRZ_GEN1_SIZE = 0x140000

    fun importBytes(
        bytes: ByteArray,
        originalName: String?,
        romDir: File,
        metaStore: RomMetadataStore,
    ): RomImportResult {
        if (bytes.isEmpty()) {
            return RomImportResult.Rejected("The selected file is empty.")
        }
        if (bytes.size > MAX_IMPORT_BYTES) {
            return RomImportResult.Rejected("File is too large (${bytes.size / (1024 * 1024)} MB) to be a Subaru ROM.")
        }
        if (RomFiles.isOtherToolsEncryptedFile(bytes)) {
            return RomImportResult.Rejected(RomFiles.ENCRYPTED_FILE_MESSAGE)
        }

        val writeImg = RomFiles.forWrite(bytes)
        val isBrzSize = bytes.size == BRZ_GEN1_SIZE
        val isRh850Size = bytes.size == RomLayouts.FA24DIT_RH850.size || bytes.size == RomLayouts.FA24DIT_RH850.size + 0x10000

        if (writeImg == null && !isBrzSize && !isRh850Size) {
            return RomImportResult.Rejected(
                "This file (${bytes.size / 1024} KB) isn't a recognised plaintext Subaru ROM " +
                    "(expected a 2.0 MB / 2.5 MB WRX, 1.25 MB BRZ, or 4.0 MB VB WRX .bin).",
            )
        }

        val calId: String? = when {
            writeImg != null -> writeImg.layout.calId(writeImg.full)
            isRh850Size -> {
                val img = if (bytes.size == RomLayouts.FA24DIT_RH850.size + 0x10000) {
                    bytes.copyOfRange(0x10000, bytes.size)
                } else bytes
                RomLayouts.FA24DIT_RH850.calId(img)
            }
            else -> null
        }

        val checksumValid: Boolean? = writeImg?.let { it.layout.checksum.isValid(it.full) }

        romDir.mkdirs()
        val dest = uniqueFile(romDir, sanitizeFileName(originalName, calId))
        dest.writeBytes(bytes)

        metaStore.save(
            dest.name,
            RomMetadata(
                label = "Imported Tune",
                notes = "",
                vin = null,
                vehicleName = null,
                calId = calId,
            ),
        )

        val details = buildList {
            add("${bytes.size / 1024} KB")
            calId?.let { add(it) }
            when (checksumValid) {
                true -> add("checksum OK")
                false -> add("checksum will be checked/fixed before flash")
                null -> Unit
            }
        }.joinToString(" · ")

        return RomImportResult.Imported(
            file = dest,
            calId = calId,
            checksumValid = checksumValid,
            message = "Imported ${dest.name} ($details).",
        )
    }

    private fun sanitizeFileName(originalName: String?, calId: String?): String {
        val raw = originalName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            .orEmpty()
        val base = raw.removeSuffix(".bin").removeSuffix(".BIN")
            .map { ch -> if (ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.') ch else '_' }
            .joinToString("")
            .trim('.', '_', '-')
            .take(64)
            .ifEmpty { "Imported_${calId ?: "ROM"}" }
        return "$base.bin"
    }

    private fun uniqueFile(dir: File, fileName: String): File {
        val first = File(dir, fileName)
        if (!first.exists()) return first
        val stem = fileName.removeSuffix(".bin")
        var n = 2
        while (true) {
            val candidate = File(dir, "${stem}_$n.bin")
            if (!candidate.exists()) return candidate
            n++
        }
    }
}
