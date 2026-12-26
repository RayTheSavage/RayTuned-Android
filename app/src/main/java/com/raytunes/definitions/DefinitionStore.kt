package com.raytunes.definitions

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.raytunes.rom.RomLayout
import com.raytunes.rom.RomLayouts
import java.io.File

/**
 * Definition files the user imported, kept in the app's private storage (definitions/<xmlid>.xml).
 * They stay on the phone; nothing is uploaded.
 */
class DefinitionStore(context: Context) {
    private val resolver = context.contentResolver
    private val dir = File(context.filesDir, "definitions").apply { mkdirs() }

    sealed interface ImportResult {
        val fileName: String
        data class Added(override val fileName: String, val xmlId: String, val replaced: Boolean) : ImportResult
        data class Rejected(override val fileName: String, val reason: String) : ImportResult
    }

    fun load(): DefinitionSet = DefinitionSet(
        dir.listFiles { f -> f.extension.equals("xml", true) }.orEmpty().sortedBy { it.name }.mapNotNull { f ->
            runCatching { parseAnyFormat(f.readBytes()) }.getOrNull()
        },
    )

    fun import(uris: List<Uri>): List<ImportResult> = uris.map { uri ->
        val name = displayName(uri) ?: uri.lastPathSegment ?: "file"
        val bytes = try {
            resolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return@map ImportResult.Rejected(name, "Couldn't open the file")
        } catch (e: Exception) {
            return@map ImportResult.Rejected(name, e.message ?: e.javaClass.simpleName)
        }
        importBytes(name, bytes)
    }

    /** Validates and saves one definition's bytes, whatever they came from (a picked file, a download). */
    fun importBytes(name: String, bytes: ByteArray): ImportResult = try {
        if (bytes.size > MAX_BYTES) {
            ImportResult.Rejected(name, "Too big for a definition file")
        } else {
            val def = parseAnyFormat(bytes)
            val safeId = def.xmlId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            if (safeId.isEmpty()) {
                ImportResult.Rejected(name, "Definition has no usable ID")
            } else {
                val target = File(dir, "$safeId.xml")
                val replaced = target.exists()
                target.writeBytes(bytes)
                ImportResult.Added(name, def.xmlId, replaced)
            }
        }
    } catch (e: Exception) {
        ImportResult.Rejected(name, e.message ?: e.javaClass.simpleName)
    }

    /**
     * RomRaider format is what RayTuned downloads and recommends, so it's tried first; a plain EcuFlash
     * file (hand-picked, or from some other source) still imports fine as a fallback.
     */
    private fun parseAnyFormat(bytes: ByteArray): EcuDefinition {
        val romRaiderError = runCatching { return bytes.inputStream().use(RomRaiderXml::parseOne) }.exceptionOrNull()
        return try {
            bytes.inputStream().use(EcuFlashXml::parse)
        } catch (e: Exception) {
            throw romRaiderError ?: e
        }
    }

    fun deleteAll() {
        dir.listFiles().orEmpty().forEach { it.delete() }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    companion object {
        private const val MAX_BYTES = 8 * 1024 * 1024
    }
}

/** Which ROM layout (checksums, protected areas) a definition's ECU uses, if RayTuned knows it. */
fun RomIdInfo.layout(): RomLayout? = when {
    memModel?.startsWith("SH72543", ignoreCase = true) == true -> RomLayouts.FA20DIT_HITACHI_2MB
    memModel?.startsWith("SH72544", ignoreCase = true) == true -> RomLayouts.FA20DIT_HITACHI_2_5MB
    memModel?.startsWith("RH850", ignoreCase = true) == true -> RomLayouts.FA24DIT_RH850
    // EcuFlash's own naming, kept for an imported EcuFlash file.
    memModel.equals("Generic3072K", true) && xmlId.startsWith("LHB", ignoreCase = true) -> RomLayouts.FA24DIT_RH850
    else -> null
}
