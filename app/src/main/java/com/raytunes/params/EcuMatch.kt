package com.raytunes.params

/** How a car was found in the SUBUDS logger files, or why it wasn't. */
enum class EcuMatchKind {
    /** Not in the files. */
    NONE,
    /** The files list this ECU ID directly. */
    EXACT,
    /** A tune changed the ECU ID, or the ECU didn't give one. The calibration ID says which it is. */
    CALIBRATION,
    /** A tune changed the ECU ID, and every ID it can have been uses the same addresses. */
    SAME_ADDRESSES,
    /** A tune changed the ECU ID, and the IDs it can have been don't agree (or aren't known), so nothing is used. */
    UNSURE,
}

/**
 * Calibration ID -> stock ECU ID table loaded from `assets/ecu-ids.csv` (GPL-3.0).
 * Capitals matter: `LF9C000A` and `LF9C000a` are two distinct calibrations.
 */
class EcuIdTable(
    val calibrations: Map<String, String>,
    val allIds: Set<String>,
) {
    /** The calibration's stock ECU ID, `""` when the logger files cover it but its ID isn't known, or `null`. */
    fun forCalibration(calId: String): String? = calibrations[calId]

    companion object {
        val EMPTY = EcuIdTable(emptyMap(), emptySet())

        fun parse(csv: String): EcuIdTable {
            val byCal = LinkedHashMap<String, String>()
            val all = LinkedHashSet<String>()
            csv.lineSequence().forEach { raw ->
                val line = raw.trimEnd('\r')
                if (line.startsWith("#")) return@forEach
                val comma = line.indexOf(',')
                if (comma < 0) return@forEach
                val cal = line.substring(0, comma).trim()
                val id = line.substring(comma + 1).trim().uppercase()
                if (cal.isNotEmpty()) byCal[cal] = id
                if (id.isNotEmpty()) all.add(id)
            }
            return EcuIdTable(byCal, all)
        }
    }
}

/**
 * The ID to look a car up by in the SUBUDS logger files.
 * No ID means standard OBD-II is all that's safe — a wrong match would log another calibration's
 * RAM addresses and show wrong knock or timing without any sign of it.
 */
data class EcuMatch(
    val kind: EcuMatchKind,
    val ecuId: String?,
) {
    val found: Boolean get() = ecuId != null

    /** Short note next to the car when matched indirectly; empty for an exact match or no match. */
    val note: String
        get() = when (kind) {
            EcuMatchKind.CALIBRATION -> "matched by calibration"
            EcuMatchKind.SAME_ADDRESSES -> "matched by similar ID"
            else -> ""
        }

    /** Short sentence explaining why only standard OBD-II values are available. */
    val whyStandard: String
        get() = if (kind == EcuMatchKind.UNSURE) {
            "A tune changed this ECU's ID, so knock isn't available."
        } else {
            "No logger definition matches this ECU, so knock isn't available."
        }

    companion object {
        /**
         * Finds the car in [defs] using [table].
         * Never picks an ID only because it looks similar: a stock ID that isn't listed matches
         * nothing, and a tuned one must match its calibration (or every candidate ID must share
         * identical addresses across [defs]).
         */
        fun find(
            defs: List<SubUdsParam>,
            table: EcuIdTable,
            ecuId: String?,
            calId: String?,
        ): EcuMatch {
            fun listed(x: String): Boolean = defs.any { x in it.addresses }

            val id = ecuId?.trim()?.uppercase()?.ifEmpty { null }
            if (id != null && listed(id)) return EcuMatch(EcuMatchKind.EXACT, id)

            val tuned = id != null && isTuned(id)
            if (id != null && !tuned) return EcuMatch(EcuMatchKind.NONE, null)

            // Capitals matter for calibration IDs: do not uppercase calId.
            val known = calId?.trim()?.ifEmpty { null }?.let { table.forCalibration(it) }
            if (!known.isNullOrEmpty()) {
                // First 3 bytes (6 hex chars) stay the same in a tune; if they differ, ID and cal aren't from the same ROM.
                val fits = id == null || (id.length >= 6 && known.length >= 6 && id.substring(0, 6) == known.substring(0, 6))
                if (fits && listed(known)) return EcuMatch(EcuMatchKind.CALIBRATION, known)
                return EcuMatch(if (tuned) EcuMatchKind.UNSURE else EcuMatchKind.NONE, null)
            }
            if (!tuned) return EcuMatch(EcuMatchKind.NONE, null)
            if (known == null) return EcuMatch(EcuMatchKind.UNSURE, null)

            // Rule 6: calibration is in the table without a known ID.
            // A nearby ID may be used only if every ID it can have been shares identical addresses.
            val a = id!!.substring(0, 7)
            val b = raised(id).substring(0, 7)
            fun near(x: String): Boolean = x.length == 10 && (x.startsWith(a) || x.startsWith(b))
            val nearIds = defs.asSequence()
                .flatMap { it.addresses.keys.asSequence() }
                .filter(::near)
                .distinct()
                .sorted()
                .toList()
            val complete = nearIds.isNotEmpty() && table.allIds.filter(::near).all { it in nearIds }
            val same = complete && defs.all { d ->
                val first = d.addresses[nearIds[0]]
                nearIds.all { x -> d.addresses[x] == first }
            }
            return if (same) EcuMatch(EcuMatchKind.SAME_ADDRESSES, nearIds[0]) else EcuMatch(EcuMatchKind.UNSURE, null)
        }

        /** Every stock ID in the logger files ends in `07`. A tune sets the top bit (`>= 0x80`). */
        fun isTuned(id: String): Boolean =
            id.length == 10 && id.substring(8).toIntOrNull(16)?.let { it >= 0x80 } == true

        /** Adds `0x80` to the last two bytes (undoes the `-0x80` shift seen on tuned ECUs). */
        fun raised(id: String): String {
            if (id.length != 10) return id
            val v = id.substring(6).toIntOrNull(16) ?: return id
            return id.substring(0, 6) + "%04X".format((v + 0x80) and 0xFFFF)
        }
    }
}
