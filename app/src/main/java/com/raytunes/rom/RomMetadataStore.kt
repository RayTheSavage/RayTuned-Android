package com.raytunes.rom

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * User-editable label/notes and car identity stored in a sidecar file (`rom_metadata.json`) —
 * NEVER written into or modifying the `.bin` ROM image itself.
 */
data class RomMetadata(
    val label: String = "",
    val notes: String = "",
    val vin: String? = null,
    val vehicleName: String? = null,
    val calId: String? = null,
)

/** A group of saved ROM files belonging to one car (by VIN), or unassigned/imported ROMs. */
data class RomCarGroup(
    val vin: String?,
    val title: String,
    val isCurrentCar: Boolean,
    val files: List<File>,
)

/**
 * Persists [RomMetadata] keyed by ROM filename in a tiny sidecar file next to saved ROMs.
 * Uses a zero-dependency line-delimited format (escaped key/value pairs) so it works identically
 * on Android and in pure JVM unit tests with atomic writes (temp file + move).
 */
class RomMetadataStore(private val metaFile: File) {

    @Synchronized
    fun loadAll(): Map<String, RomMetadata> {
        if (!metaFile.exists()) return emptyMap()
        val out = LinkedHashMap<String, RomMetadata>()
        val lines = runCatching { metaFile.readLines(Charsets.UTF_8) }.getOrNull() ?: return emptyMap()
        for (line in lines) {
            if (line.isBlank() || line.startsWith("#")) continue
            val parts = splitEscaped(line)
            if (parts.size < 6) continue
            val name = unescape(parts[0])
            if (name.isEmpty()) continue
            out[name] = RomMetadata(
                label = unescape(parts[1]),
                notes = unescape(parts[2]),
                vin = unescape(parts[3]).ifEmpty { null },
                vehicleName = unescape(parts[4]).ifEmpty { null },
                calId = unescape(parts[5]).ifEmpty { null },
            )
        }
        return out
    }

    @Synchronized
    fun save(fileName: String, meta: RomMetadata) {
        val all = loadAll().toMutableMap()
        all[fileName] = meta
        writeAll(all)
    }

    @Synchronized
    fun updateLabelAndNotes(fileName: String, label: String, notes: String): Map<String, RomMetadata> {
        val all = loadAll().toMutableMap()
        val existing = all[fileName] ?: RomMetadata()
        all[fileName] = existing.copy(label = label.trim(), notes = notes.trim())
        writeAll(all)
        return all
    }

    @Synchronized
    fun remove(fileName: String): Map<String, RomMetadata> {
        val all = loadAll().toMutableMap()
        if (all.remove(fileName) != null) writeAll(all)
        return all
    }

    private fun writeAll(all: Map<String, RomMetadata>) {
        metaFile.parentFile?.mkdirs()
        val tmp = File(metaFile.parentFile, "${metaFile.name}.tmp")
        val sb = StringBuilder("# RayTuned ROM sidecar metadata (never modifies .bin files)\n")
        for ((name, m) in all) {
            sb.append(escape(name)).append('\t')
                .append(escape(m.label)).append('\t')
                .append(escape(m.notes)).append('\t')
                .append(escape(m.vin.orEmpty())).append('\t')
                .append(escape(m.vehicleName.orEmpty())).append('\t')
                .append(escape(m.calId.orEmpty())).append('\n')
        }
        tmp.writeText(sb.toString(), Charsets.UTF_8)
        try {
            Files.move(tmp.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        val PRESET_LABELS = listOf("Stock Backup", "Stage 1", "93 Oct", "E30", "Testing")

        /**
         * Groups [files] by their recorded VIN (preserving newest-first order within each group).
         * The currently connected car's VIN group is always placed first, followed by other VINs,
         * followed by unassigned/imported ROMs.
         */
        fun groupByCar(
            files: List<File>,
            meta: Map<String, RomMetadata>,
            connectedVin: String?,
        ): List<RomCarGroup> {
            if (files.isEmpty()) return emptyList()
            val normConnected = connectedVin?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
            val byVin = LinkedHashMap<String?, MutableList<File>>()
            for (f in files) {
                val vin = meta[f.name]?.vin?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
                byVin.getOrPut(vin) { mutableListOf() }.add(f)
            }
            val groups = byVin.entries.map { (vin, list) ->
                val isCurrent = vin != null && vin == normConnected
                val carName = list.firstNotNullOfOrNull { meta[it.name]?.vehicleName?.takeIf { s -> s.isNotBlank() } }
                val title = when {
                    vin != null && carName != null -> "$carName · …${vin.takeLast(6)}"
                    vin != null -> "VIN …${vin.takeLast(6)}"
                    else -> "Unassigned / Imported ROMs"
                }
                RomCarGroup(vin = vin, title = title, isCurrentCar = isCurrent, files = list)
            }
            return groups.sortedWith(
                compareByDescending<RomCarGroup> { it.isCurrentCar }
                    .thenBy { it.vin == null },
            )
        }

        private fun escape(s: String): String = buildString(s.length) {
            for (ch in s) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '\t' -> append("\\t")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    else -> append(ch)
                }
            }
        }

        private fun unescape(s: String): String = buildString(s.length) {
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (ch == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        '\\' -> append('\\')
                        't' -> append('\t')
                        'n' -> append('\n')
                        'r' -> append('\r')
                        else -> append(s[i + 1])
                    }
                    i += 2
                } else {
                    append(ch)
                    i++
                }
            }
        }

        private fun splitEscaped(line: String): List<String> = line.split('\t')
    }
}
