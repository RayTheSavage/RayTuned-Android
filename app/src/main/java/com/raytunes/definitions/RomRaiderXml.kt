package com.raytunes.definitions

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.InputStream
import javax.xml.parsers.SAXParserFactory

/**
 * Reads and writes Jengacat's RomRaider-format definitions (subaru-dit-defs' definitions/romraider/),
 * which RayTuned uses instead of the EcuFlash ones on his recommendation. Unlike EcuFlash's one-file-
 * per-calibration layout, one RomRaider file holds a whole platform's <roms>: a shared, address-bearing
 * "_BASE" entry plus every known calibration, each naming its own base (directly, or another
 * calibration's — chains more than one level deep are normal) with `<rom base="...">`. A calibration's
 * own <table> entries are address-only overrides as often as not; the same base/override merge
 * [DefinitionSet] already does for EcuFlash (via [EcuDefinition.includes]) applies unchanged here.
 *
 * These platform files are large (50+ MB for FA20DIT alone), so parsing is SAX-based ([parseStreaming]):
 * at most one <rom>'s worth of tables is ever held in memory, never the whole document as a DOM tree —
 * that was tried first and used hundreds of MB and minutes on a phone for nothing.
 *
 * [parseOne] reads a single-<rom> document (what RayTuned stores on disk, one per calibration, same
 * convention as EcuFlash). [serialize] writes one definition back out in that same shape, so a
 * split-and-saved file round-trips through [parseOne].
 */
object RomRaiderXml {

    class BadDefinition(message: String) : Exception(message)

    /** A document whose root is <roms> with exactly one <rom> — RayTuned's own on-disk, per-calibration shape. */
    fun parseOne(input: InputStream): EcuDefinition {
        val roms = parseAll(input)
        return roms.singleOrNull() ?: throw BadDefinition("Expected exactly one <rom>, found ${roms.size}")
    }

    /** Every <rom> in a document, collected into a list. Fine for a small file; see [parseStreaming] for a big one. */
    fun parseAll(input: InputStream): List<EcuDefinition> {
        val out = mutableListOf<EcuDefinition>()
        parseStreaming(input) { out += it }
        return out
    }

    /**
     * Calls [onRom] as each <rom> finishes, so a whole platform file can be split and saved one
     * calibration at a time without ever holding the other ~200 in memory too.
     */
    fun parseStreaming(input: InputStream, onRom: (EcuDefinition) -> Unit) {
        val factory = SAXParserFactory.newInstance()
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        val handler = Handler(onRom)
        try {
            factory.newSAXParser().parse(input, handler)
        } catch (e: BadDefinition) {
            throw e
        } catch (e: Exception) {
            throw BadDefinition("Not a readable XML file: ${e.message}")
        }
        if (!handler.sawRoms) throw BadDefinition("Not a RomRaider definition (no <roms>)")
        if (handler.romCount == 0) throw BadDefinition("No <rom> in this file")
    }

    /** One <table>'s attributes and, as its children close, the pieces [buildTableDef] needs. */
    private class TableFrame(
        val name: String,
        val type: String?,
        val category: String?,
        val address: Int?,
        val sizex: Int?,
        val sizey: Int?,
        val storageType: String?,
        val endian: String?,
        val path: String,
        /** FA20DIT's DTC switch scheme: this cell's bit within its byte (see [buildMaskSwitches]). */
        val mask: Int?,
        val skipCells: Int?,
    ) {
        val scalings = mutableListOf<Map<String, String?>>()
        var bitPosition: Int? = null
        var hasBit = false
        var description: String? = null
        val staticData = mutableListOf<String>()
        val axes = mutableListOf<TableDef>()
    }

    private class RomFrame(val base: String?) {
        var xmlId: String? = null
        var internalIdAddress: String? = null
        var internalIdString: String? = null
        var ecuId: String? = null
        var year: String? = null
        var market: String? = null
        var make: String? = null
        var model: String? = null
        var submodel: String? = null
        var transmission: String? = null
        var memModel: String? = null
        var flashMethod: String? = null
        val tables = mutableListOf<TableDef>()
        val scalings = mutableMapOf<String, Scaling>()
    }

    private class Handler(private val onRom: (EcuDefinition) -> Unit) : DefaultHandler() {
        var sawRoms = false
        var romCount = 0
        private var rom: RomFrame? = null
        private val tableStack = ArrayDeque<TableFrame>()
        private val text = StringBuilder()

        override fun startElement(uri: String?, localName: String?, qName: String, attrs: Attributes) {
            text.setLength(0)
            when (qName) {
                "roms" -> sawRoms = true
                "rom" -> rom = RomFrame(attrs.value("base"))
                "table" -> {
                    val type = attrs.value("type")
                    // An axis is very often left unnamed (it's the same RPM/load/etc. axis shared by
                    // countless tables); its type ("X Axis"/"Y Axis") is distinctive enough on its own.
                    // A top-level table always has a real name in practice.
                    val name = attrs.value("name") ?: type ?: throw BadDefinition("<table> with no name or type")
                    val parentPath = tableStack.lastOrNull()?.path ?: rom?.xmlId ?: "?"
                    tableStack.addLast(
                        TableFrame(
                            name = name,
                            type = type,
                            category = attrs.value("category"),
                            address = attrs.value("storageaddress")?.let(::hex),
                            sizex = attrs.value("sizex")?.toIntOrNull(),
                            sizey = attrs.value("sizey")?.toIntOrNull(),
                            storageType = attrs.value("storagetype"),
                            endian = attrs.value("endian"),
                            path = "$parentPath/$name",
                            mask = attrs.value("mask")?.toIntOrNull(16),
                            skipCells = attrs.value("skipCells")?.toIntOrNull(),
                        ),
                    )
                }
                "scaling" -> tableStack.lastOrNull()?.scalings?.add(
                    mapOf(
                        "category" to attrs.value("category"),
                        "units" to attrs.value("units"),
                        "expression" to attrs.value("expression"),
                        "to_byte" to attrs.value("to_byte"),
                        "format" to attrs.value("format"),
                    ),
                )
                "bit" -> tableStack.lastOrNull()?.let {
                    it.hasBit = true
                    it.bitPosition = attrs.value("position")?.toIntOrNull()
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            text.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String) {
            val t = text.toString().trim().takeIf { it.isNotEmpty() }
            text.setLength(0)
            val r = rom
            when (qName) {
                "xmlid" -> r?.xmlId = t
                "internalidaddress" -> r?.internalIdAddress = t
                "internalidstring" -> r?.internalIdString = t
                "ecuid" -> r?.ecuId = t
                "year" -> r?.year = t
                "market" -> r?.market = t
                "make" -> r?.make = t
                "model" -> r?.model = t
                "submodel" -> r?.submodel = t
                "transmission" -> r?.transmission = t
                "memmodel" -> r?.memModel = t
                "flashmethod" -> r?.flashMethod = t
                "description" -> tableStack.lastOrNull()?.description = t
                "data" -> tableStack.lastOrNull()?.staticData?.add(t.orEmpty())
                "table" -> {
                    val frame = tableStack.removeLast()
                    val parent = tableStack.lastOrNull()
                    val split = if (parent == null) buildMaskSwitches(frame, r?.scalings ?: mutableMapOf()) else null
                    if (split != null) {
                        r?.tables?.addAll(split)
                    } else {
                        val inherited = when {
                            frame.type?.contains("X") == true -> parent?.sizex
                            frame.type?.contains("Y") == true -> parent?.sizey
                            else -> null
                        }
                        val def = buildTableDef(frame, inherited, r?.scalings ?: mutableMapOf())
                        if (parent != null) parent.axes += def else r?.tables?.add(def)
                    }
                }
                "rom" -> {
                    val def = buildEcuDefinition(r ?: return)
                    romCount++
                    onRom(def)
                    rom = null
                }
            }
        }

        private fun buildEcuDefinition(r: RomFrame): EcuDefinition {
            val info = RomIdInfo(
                xmlId = r.xmlId ?: throw BadDefinition("Missing <xmlid>"),
                internalIdAddress = r.internalIdAddress?.let(::hex),
                internalIdString = r.internalIdString,
                ecuId = r.ecuId,
                year = r.year,
                market = r.market,
                make = r.make,
                model = r.model,
                submodel = r.submodel,
                transmission = r.transmission,
                memModel = r.memModel,
                flashMethod = r.flashMethod,
                checksumModule = null,
            )
            return EcuDefinition(info, listOfNotNull(r.base), r.scalings, r.tables)
        }

        /**
         * [TableFrame] to [TableDef]: picks "Default" among more than one <scaling>, or — for a switch
         * (`<bit>`) — synthesizes a "DTC enabled bN ..." bloblist scaling so [RomTable.dtcBit] still
         * finds it the way it would from an EcuFlash file.
         */
        private fun buildTableDef(frame: TableFrame, inheritedElements: Int?, scalings: MutableMap<String, Scaling>): TableDef {
            val scalingName: String?
            if (frame.hasBit) {
                val position = frame.bitPosition
                scalingName = if (position != null) "DTC enabled b$position ${frame.path}" else frame.path
                scalings[scalingName] = Scaling(
                    name = scalingName, units = null, toExpr = null, frExpr = null, format = null,
                    min = null, max = null, storageType = "bloblist", endian = null,
                    blobs = listOf("Enabled" to "01", "Disabled" to "00"),
                )
            } else {
                val chosen = frame.scalings.firstOrNull { it["category"].equals("Default", true) } ?: frame.scalings.firstOrNull()
                scalingName = if (chosen != null) frame.path else null
                if (chosen != null) {
                    scalings[frame.path] = Scaling(
                        name = frame.path,
                        units = chosen["units"],
                        toExpr = chosen["expression"],
                        frExpr = chosen["to_byte"],
                        format = chosen["format"],
                        min = null,
                        max = null,
                        storageType = frame.storageType,
                        endian = frame.endian,
                    )
                }
            }
            return TableDef(
                name = frame.name,
                category = frame.category,
                // A BitwiseSwitch reads as a single byte, same as any other 1D table — TableReader only
                // knows 1D/2D/3D; what makes it a switch is its scaling (isBlobList), not its table type.
                type = if (frame.type == "BitwiseSwitch") "1D" else frame.type,
                address = frame.address,
                elements = frame.sizex ?: frame.sizey ?: inheritedElements,
                scaling = scalingName,
                description = frame.description,
                axes = frame.axes,
                staticData = frame.staticData,
            )
        }

        /**
         * 2015-2021 WRX (FA20DIT) DTC switches aren't a single bit like 2022+'s [buildTableDef] path:
         * they're a `type="3D"` table whose cells are each an independent one-bit flag at a DIFFERENT
         * address, `mask` picking the same bit in every cell's byte and `skipCells` the byte distance
         * between them (one cell's address is the table's `storageaddress`, the next is that plus
         * `skipCells`, and so on) — e.g. one cell is "this code can set" at one address, the next is
         * "a failed test of it also triggers fail-safe" hundreds of KB away, same bit in both.
         * Splits them into one clean single-bit switch per cell (named from the cell's "Static X Axis"
         * label), so each reuses the same "DTC enabled bN ..." scheme [buildTableDef] gives a BitwiseSwitch
         * and gets the same Enabled/Disabled toggle UI. Null (not this scheme, or missing a piece it
         * needs) falls back to the ordinary single-table path.
         */
        private fun buildMaskSwitches(frame: TableFrame, scalings: MutableMap<String, Scaling>): List<TableDef>? {
            val mask = frame.mask ?: return null
            val skip = frame.skipCells ?: return null
            val address = frame.address ?: return null
            val bit = maskToBit(mask) ?: return null
            val labels = frame.axes.firstOrNull { it.type == "Static X Axis" }?.staticData?.takeIf { it.isNotEmpty() }
                ?: return null
            return labels.mapIndexed { i, label ->
                val scalingName = "DTC enabled b$bit ${frame.path}#$label"
                scalings[scalingName] = Scaling(
                    name = scalingName, units = null, toExpr = null, frExpr = null, format = null,
                    min = null, max = null, storageType = "bloblist", endian = null,
                    blobs = listOf("Enabled" to "01", "Disabled" to "00"),
                )
                TableDef(
                    name = "${frame.name} — $label",
                    category = frame.category,
                    type = "1D",
                    address = address + i * skip,
                    elements = 1,
                    scaling = scalingName,
                    description = frame.description,
                )
            }
        }

        private fun maskToBit(mask: Int): Int? =
            if (mask > 0 && (mask and (mask - 1)) == 0) Integer.numberOfTrailingZeros(mask) else null
    }

    private fun Attributes.value(name: String): String? = getValue(name)?.takeIf { it.isNotEmpty() }

    private fun hex(s: String): Int? = s.trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16)

    // ---- writing ----------------------------------------------------------------------------

    /** Writes [def] back out as a single-<rom> RomRaider document, the shape [parseOne] reads. */
    fun serialize(def: EcuDefinition): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<roms>\n".toByteArray(Charsets.UTF_8))
        out.write(serializeRom(def).toByteArray(Charsets.UTF_8))
        out.write("</roms>\n".toByteArray(Charsets.UTF_8))
        return out.toByteArray()
    }

    private fun serializeRom(def: EcuDefinition): String = buildString {
        val base = def.includes.firstOrNull()
        append(" <rom").append(if (base != null) " base=\"${escape(base)}\"" else "").append(">\n")
        append("  <romid>\n")
        fun field(tag: String, value: String?) { if (value != null) append("   <$tag>${escape(value)}</$tag>\n") }
        field("xmlid", def.romId.xmlId)
        field("internalidaddress", def.romId.internalIdAddress?.let { "0x%x".format(it) })
        field("internalidstring", def.romId.internalIdString)
        field("ecuid", def.romId.ecuId)
        field("year", def.romId.year)
        field("market", def.romId.market)
        field("make", def.romId.make)
        field("model", def.romId.model)
        field("submodel", def.romId.submodel)
        field("transmission", def.romId.transmission)
        field("memmodel", def.romId.memModel)
        field("flashmethod", def.romId.flashMethod)
        append("  </romid>\n")
        def.tables.forEach { append(serializeTable(it, def.scalings)) }
        append(" </rom>\n")
    }

    private fun serializeTable(t: TableDef, scalings: Map<String, Scaling>): String = buildString {
        append("  <table")
        append(" name=\"${escape(t.name)}\"")
        t.type?.let { append(" type=\"${escape(it)}\"") }
        t.category?.let { append(" category=\"${escape(it)}\"") }
        t.address?.let { append(" storageaddress=\"0x%x\"".format(it)) }
        t.elements?.let { n ->
            if (t.type?.contains("Y") == true) append(" sizey=\"$n\"") else append(" sizex=\"$n\"")
        }
        val scaling = t.scaling?.let { scalings[it] }
        if (scaling != null) {
            scaling.storageType?.let { append(" storagetype=\"${escape(it)}\"") }
            scaling.endian?.let { append(" endian=\"${escape(it)}\"") }
        }
        append(">\n")
        val bit = scaling?.takeIf { it.isBlobList }?.let { Regex("""^DTC enabled b(\d+)\b""").find(it.name) }
        if (bit != null) {
            append("   <bit position=\"${bit.groupValues[1]}\" name=\"DTC Enabled\" />\n")
        } else if (scaling != null) {
            append("   <scaling")
            scaling.units?.let { append(" units=\"${escape(it)}\"") }
            scaling.toExpr?.let { append(" expression=\"${escape(it)}\"") }
            scaling.frExpr?.let { append(" to_byte=\"${escape(it)}\"") }
            scaling.format?.let { append(" format=\"${escape(it)}\"") }
            append(" />\n")
        }
        t.description?.let { append("   <description>${escape(it)}</description>\n") }
        t.staticData.forEach { append("   <data>${escape(it)}</data>\n") }
        t.axes.forEach { append(serializeTable(it, scalings).replaceIndent("  ")) }
        append("  </table>\n")
    }

    private fun escape(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;")
}
