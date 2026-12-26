package com.raytunes.rom

import java.security.MessageDigest

object RomFingerprint {
    /** SHA-256 of [rom], with [excluded] areas treated as erased flash (0xFF). */
    fun sha256(rom: ByteArray, excluded: List<IntRange> = emptyList()): ByteArray {
        val copy = if (excluded.isEmpty()) rom else rom.copyOf().also { c ->
            excluded.forEach { r -> for (i in r) if (i in c.indices) c[i] = 0xFF.toByte() }
        }
        return MessageDigest.getInstance("SHA-256").digest(copy)
    }

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

/** How sure we are a stock-list entry is a real factory ROM. */
enum class StockTrust {
    /** Read from a car by RayTuned or a trusted source, and checked. */
    Verified,
    /** Shared by the community (forum uploads). Checksums pass, but nobody has proven it's untouched. */
    Community,
}

/** One known factory ROM. */
data class StockRom(
    val romId: String,
    val sha256Hex: String,
    val description: String,
    val trust: StockTrust = StockTrust.Verified,
)

/**
 * The built-in list of factory ROM fingerprints (assets/stock_roms.csv). Free, offline,
 * shipped with the app, and grows with each update. Only fingerprints, never Subaru's ROM files.
 */
class StockRomList(val entries: List<StockRom>) {
    private val bySha = entries.associateBy { it.sha256Hex.lowercase() }

    fun find(sha256: ByteArray): StockRom? = bySha[RomFingerprint.hex(sha256)]

    companion object {
        /**
         * CSV: romId,sha256,[trust,]description. trust is "verified" or "community" (default verified).
         * Lines starting with # are comments.
         */
        fun parse(csv: String): StockRomList = StockRomList(
            csv.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("romId") }
                .mapNotNull { line ->
                    val parts = line.split(',', limit = 4).map { it.trim() }
                    if (parts.size < 2 || parts[1].length != 64) return@mapNotNull null
                    val trust = StockTrust.entries.firstOrNull { it.name.equals(parts.getOrNull(2), ignoreCase = true) }
                    val description = if (trust != null) parts.getOrElse(3) { "" } else parts.drop(2).joinToString(",")
                    StockRom(parts[0], parts[1].lowercase(), description, trust ?: StockTrust.Verified)
                }
                .toList(),
        )
    }
}

/**
 * What RayTuned found when it checked a ROM read from the car.
 *
 * RayTuned embeds NO signature or marking of its own in a ROM — an open-source decision: a tune
 * written to a car carries nothing that identifies it as RayTuned's. So a ROM is either a factory
 * ROM we recognise or simply unverified; there is no "this is a RayTune" state. Returning a car to
 * stock is done by reflashing the full backup RayTuned takes before any write.
 */
sealed interface RomStatus {
    /** Factory ROM, confirmed by the built-in stock list. */
    data class VerifiedStock(val stock: StockRom) : RomStatus

    /** Not on the stock list: another tuner's ROM, a RayTune, or a factory ROM we don't know yet. */
    data class Unverified(val romId: String?, val sha256Hex: String) : RomStatus

    /** Damaged ROM or bad checksums. Never write onto this. */
    data class Damaged(val reason: String) : RomStatus
}

/**
 * Classifies a ROM read from the car. ROM-specific details (where the checksum table is,
 * how to fix checksums) come from the ROM definition once real ROMs are supported.
 */
class RomVerifier(private val stockList: StockRomList) {

    /** Check a ROM using what RayTuned knows about its ECU (checksums, where they live). */
    fun classify(rom: ByteArray, layout: RomLayout): RomStatus {
        if (rom.size != layout.size) return RomStatus.Damaged("Wrong size for ${layout.name}: ${rom.size} bytes")
        return classify(rom, layout.calId(rom), layout.checksum.isValid(rom))
    }

    fun classify(
        rom: ByteArray,
        romId: String?,
        checksumsValid: Boolean? = null,
    ): RomStatus {
        if (checksumsValid == false) return RomStatus.Damaged("The ROM's checksums are wrong. It's corrupt or was badly modified.")

        val sha = RomFingerprint.sha256(rom)
        stockList.find(sha)?.let { return RomStatus.VerifiedStock(it) }
        return RomStatus.Unverified(romId, RomFingerprint.hex(sha))
    }
}

/** A change RayTuned makes: put [bytes] at [address]. */
class RomChange(val address: Int, val bytes: ByteArray)
