package com.raytunes.definitions

import org.w3c.dom.Element
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory

/** How raw ROM bytes turn into real units (from an EcuFlash <scaling>). */
data class Scaling(
    val name: String,
    val units: String?,
    val toExpr: String?,
    val frExpr: String?,
    val format: String?,
    val min: Double?,
    val max: Double?,
    val storageType: String?,
    val endian: String?,
    /**
     * A "bloblist" (switch) scaling has no formula: the stored bytes are matched against these named
     * values (name, hex bytes), e.g. ("off", "00"), ("on", "80"). Empty for ordinary scalings.
     */
    val blobs: List<Pair<String, String>> = emptyList(),
) {
    val isBlobList: Boolean get() = storageType.equals("bloblist", ignoreCase = true)
}

/** One table (map) or axis. Base files give the meaning; per-ROM files give the address. */
data class TableDef(
    val name: String,
    val category: String? = null,
    val type: String? = null,
    val address: Int? = null,
    val elements: Int? = null,
    val scaling: String? = null,
    val description: String? = null,
    val axes: List<TableDef> = emptyList(),
    /** A static axis's labels, written in the definition (<data> entries) instead of read from the ROM. */
    val staticData: List<String> = emptyList(),
)

/** The <romid> header: which ROM a definition is for. */
data class RomIdInfo(
    val xmlId: String,
    val internalIdAddress: Int? = null,
    val internalIdString: String? = null,
    val ecuId: String? = null,
    val year: String? = null,
    val market: String? = null,
    val make: String? = null,
    val model: String? = null,
    val submodel: String? = null,
    val transmission: String? = null,
    val memModel: String? = null,
    val flashMethod: String? = null,
    val checksumModule: String? = null,
) {
    val summary: String
        get() = listOfNotNull(year, market, make, model, transmission).joinToString(" ")
}

/** One EcuFlash definition file, as written (includes not merged yet). */
class EcuDefinition(
    val romId: RomIdInfo,
    val includes: List<String>,
    val scalings: Map<String, Scaling>,
    val tables: List<TableDef>,
) {
    val xmlId get() = romId.xmlId
    /** A base file (like 32BITBASE) describes tables but doesn't identify a ROM. */
    val isBase get() = romId.internalIdString == null
}

/**
 * Reads EcuFlash XML definition files. Uses the plain Java XML parser, no network,
 * no external entities.
 */
object EcuFlashXml {

    class BadDefinition(message: String) : Exception(message)

    fun parse(input: InputStream): EcuDefinition {
        val factory = DocumentBuilderFactory.newInstance()
        // Don't let a file pull in anything from outside itself.
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.isExpandEntityReferences = false }
        val doc = try {
            factory.newDocumentBuilder().parse(input)
        } catch (e: Exception) {
            throw BadDefinition("Not a readable XML file: ${e.message}")
        }
        val root = doc.documentElement
        if (root.tagName != "rom") throw BadDefinition("Not an EcuFlash definition (no <rom>)")
        val romIdEl = root.children("romid").firstOrNull() ?: throw BadDefinition("Missing <romid>")
        fun id(tag: String) = romIdEl.children(tag).firstOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() }

        val info = RomIdInfo(
            xmlId = id("xmlid") ?: throw BadDefinition("Missing <xmlid>"),
            internalIdAddress = id("internalidaddress")?.let(::hex),
            internalIdString = id("internalidstring"),
            ecuId = id("ecuid"),
            year = id("year"),
            market = id("market"),
            make = id("make"),
            model = id("model"),
            submodel = id("submodel"),
            transmission = id("transmission"),
            memModel = id("memmodel"),
            flashMethod = id("flashmethod"),
            checksumModule = id("checksummodule"),
        )
        val includes = root.children("include").map { it.textContent.trim() }.filter { it.isNotEmpty() }
        val scalings = root.children("scaling").mapNotNull { s ->
            val name = s.attr("name") ?: return@mapNotNull null
            Scaling(
                name, s.attr("units"), s.attr("toexpr"), s.attr("frexpr"), s.attr("format"),
                s.attr("min")?.toDoubleOrNull(), s.attr("max")?.toDoubleOrNull(), s.attr("storagetype"), s.attr("endian"),
                blobs = s.children("data").mapNotNull { d ->
                    val n = d.attr("name") ?: return@mapNotNull null
                    val v = d.attr("value")?.filter { !it.isWhitespace() } ?: return@mapNotNull null
                    n to v.uppercase()
                },
            )
        }.associateBy { it.name }
        val tables = root.children("table").mapNotNull(::table)
        return EcuDefinition(info, includes, scalings, tables)
    }

    private fun table(el: Element): TableDef? {
        val name = el.attr("name") ?: return null
        return TableDef(
            name = name,
            category = el.attr("category"),
            type = el.attr("type"),
            address = el.attr("address")?.let(::hex),
            elements = el.attr("elements")?.toIntOrNull(),
            scaling = el.attr("scaling"),
            description = el.children("description").firstOrNull()?.textContent?.trim(),
            axes = el.children("table").mapNotNull(::table),
            staticData = el.children("data").map { it.textContent.trim() },
        )
    }

    private fun hex(s: String): Int? = s.trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16)

    private fun Element.attr(name: String): String? = getAttribute(name).takeIf { it.isNotEmpty() }

    private fun Element.children(tag: String): List<Element> {
        val out = mutableListOf<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n is Element && n.tagName == tag) out += n
        }
        return out
    }
}

/** A definition with all its includes merged: every table has its meaning and its address. */
class ResolvedDefinition(
    val romId: RomIdInfo,
    val scalings: Map<String, Scaling>,
    /** Tables with an address in this ROM (the ones you can actually read and edit). */
    val tables: List<TableDef>,
    /** Includes that weren't imported (e.g. 32BITBASE missing). Tables may lack scaling info. */
    val missingIncludes: List<String>,
) {
    val categories: List<String> get() = tables.mapNotNull { it.category }.distinct().sorted()
    fun table(name: String) = tables.firstOrNull { it.name == name }
}

/** All imported definitions. Finds the right one for a ROM and merges its includes. */
class DefinitionSet(val definitions: List<EcuDefinition>) {
    private val byId = definitions.associateBy { it.xmlId.uppercase() }

    val romDefinitions get() = definitions.filter { !it.isBase }
    val bases get() = definitions.filter { it.isBase }

    operator fun get(xmlId: String) = byId[xmlId.uppercase()]

    /** The definition whose ID string is found inside [rom] at its ID address. */
    fun identify(rom: ByteArray): EcuDefinition? = romDefinitions.firstOrNull { d ->
        val addr = d.romId.internalIdAddress ?: return@firstOrNull false
        val idStr = d.romId.internalIdString ?: return@firstOrNull false
        addr >= 0 && addr + idStr.length <= rom.size &&
            String(rom, addr, idStr.length, Charsets.US_ASCII) == idStr
    }

    fun resolve(xmlId: String): ResolvedDefinition? = this[xmlId]?.let(::resolve)

    fun resolve(def: EcuDefinition): ResolvedDefinition {
        val missing = mutableListOf<String>()
        val scalings = mutableMapOf<String, Scaling>()
        val tables = LinkedHashMap<String, TableDef>()

        fun apply(d: EcuDefinition, seen: Set<String>) {
            // Includes first, so this file's entries override them.
            d.includes.forEach { inc ->
                val included = this[inc]
                when {
                    included == null -> missing += inc
                    inc.uppercase() in seen -> Unit // include loop: ignore
                    else -> apply(included, seen + inc.uppercase())
                }
            }
            scalings += d.scalings
            d.tables.forEach { t -> tables[t.name] = tables[t.name]?.let { merge(it, t) } ?: t }
        }
        apply(def, setOf(def.xmlId.uppercase()))

        return ResolvedDefinition(
            romId = def.romId,
            scalings = scalings,
            tables = tables.values.filter { it.address != null },
            missingIncludes = missing.distinct(),
        )
    }

    companion object {
        /** [over] fills in or replaces what [base] says. Per-ROM axes named "X"/"Y" match the base's X/Y Axis. */
        fun merge(base: TableDef, over: TableDef): TableDef {
            val axes = base.axes.toMutableList()
            over.axes.forEach { a ->
                val i = axes.indexOfFirst { b -> b.name == a.name || axisSlot(b) != null && axisSlot(b) == axisSlot(a) }
                if (i >= 0) axes[i] = merge(axes[i], a.copy(name = axes[i].name)) else axes += a
            }
            return TableDef(
                name = base.name,
                category = over.category ?: base.category,
                type = over.type ?: base.type,
                address = over.address ?: base.address,
                elements = over.elements ?: base.elements,
                scaling = over.scaling ?: base.scaling,
                description = over.description ?: base.description,
                axes = axes,
                staticData = over.staticData.ifEmpty { base.staticData },
            )
        }

        private fun axisSlot(t: TableDef): String? = when {
            t.name == "X" || t.type?.startsWith("X Axis") == true -> "X"
            t.name == "Y" || t.type?.startsWith("Y Axis") == true || t.type == "Static Y Axis" -> "Y"
            else -> null
        }
    }
}
