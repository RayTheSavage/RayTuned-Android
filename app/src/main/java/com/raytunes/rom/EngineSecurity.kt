package com.raytunes.rom

import com.raytunes.protocol.SeedKeyAlgorithm
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Engine-ECU SecurityAccess (UDS 0x27) key material, by calibration family. This is the
 * bootloader unlock needed before a protected ROM read, and before any write.
 *
 * Scope: engine ECU only. RayTuned does not implement SecurityAccess for any body-control,
 * keyless/push-start or brake module — those guard the car's anti-theft systems, not tuning,
 * and are out of scope for this app. The 2022+ platform's central gateway (see
 * [com.raytunes.protocol.Rh850Gateway]) is the one exception: it gates ALL diagnostic-bus access
 * to the engine's flash services on that platform, the way SecurityAccess alone did on earlier
 * ECUs — it's a bus gatekeeper this generation added, not the immobilizer.
 */
enum class EngineCipher { FEISTEL, AES_ECB }

enum class EngineProfile(
    /** Calibration ID prefixes this profile applies to, from Subaru's own CalID scheme. */
    val calIdPrefixes: List<String>,
    val cipher: EngineCipher,
    /** 32-byte key material, by SecurityAccess level (1, 3, 5). */
    val keysByLevel: Map<Int, ByteArray>,
) {
    /**
     * 2015–2021 WRX / 2014–2018 Forester XT / 2015–2020 Levorg (Hitachi SH72543R / SH72544R).
     * Seed/key algorithm and key material per FastECU (GPL-3.0,
     * `modules/ecu/flash_ecu_subaru_hitachi_sh72543r_can.cpp`). Levels 3 and 5 share a key.
     */
    WRX_FA20_2015_2021(
        // Covers 2015-2021 WRX (6MT & CVT/S4), 2014-2018 Forester XT, and 2015-2020 Levorg (Hitachi SH72543R/SH72544R).
        calIdPrefixes = listOf("LF75", "LF76", "LF78", "LF79", "LF9C", "LF9D", "LF9E", "LF9F", "LF9G", "LF9H", "LF9J", "LF9K", "LF9L", "LV"),
        cipher = EngineCipher.FEISTEL,
        keysByLevel = mapOf(
            1 to hexKey("794B3CAF30198B5752A0A77C38C9B0B565203B66A09D2877479FB685756884D7"),
            3 to hexKey("78B14625201C9EA5AD6B35F4FD215E71B0467F4A4B7593F9189589613ECC862B"),
            5 to hexKey("78B14625201C9EA5AD6B35F4FD215E71B0467F4A4B7593F9189589613ECC862B"),
        ),
    ),

    /**
     * 2022+ WRX (FA24DIT, RH850 ECU, calibration IDs starting "LHB"). AES-128 SecurityAccess:
     * answer = AES-128-ECB-encrypt(seed, key), seed and key both 16 bytes, no padding.
     *
     * Levels: 5 unlocks ReadMemoryByAddress (0x23, a ROM backup); 1 unlocks flashing. Per FastECU's
     * source notes, both keys were recovered from the engine ROM's own key table and checked against
     * live SecurityAccess seed/answer exchanges — not just cross-referenced against another tool —
     * though RayTuned itself hasn't confirmed either on a real car yet.
     *
     * The RH850 also sits behind a central gateway (CAN 0x763/0x76B) that must be unlocked first —
     * a diagnostic-bus gatekeeper this ECU generation added, not the car's anti-theft/immobilizer
     * system — see [com.raytunes.protocol.Rh850Gateway]. Its own three candidate keys are unconfirmed
     * on a live gateway and live outside this profile (they're not calibration-specific).
     */
    WRX_FA24_2022_PLUS(
        calIdPrefixes = listOf("LHB"),
        cipher = EngineCipher.AES_ECB, // same ECB-of-the-seed scheme; the key here happens to be AES-128-sized
        keysByLevel = mapOf(
            1 to hexKey16("667E3078219976B4EDF3D43BD1D8FFC9"), // engine flash (write)
            5 to hexKey16("E8CC52D5D8F20706424813126FA7ABDD"), // engine read memory
        ),
    ),
    ;

    companion object {
        fun forCalId(calId: String?): EngineProfile? =
            calId?.let { id -> entries.firstOrNull { p -> p.calIdPrefixes.any { id.startsWith(it, ignoreCase = true) } } }
    }
}

private fun hexKey(hex: String): ByteArray {
    val clean = hex.replace(" ", "")
    require(clean.length == 64) { "Expected a 32-byte (64 hex char) key, got ${clean.length / 2} bytes" }
    return ByteArray(32) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

private fun hexKey16(hex: String): ByteArray {
    val clean = hex.replace(" ", "")
    require(clean.length == 32) { "Expected a 16-byte (32 hex char) key, got ${clean.length / 2} bytes" }
    return ByteArray(16) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/**
 * 16-round Feistel seed/key cipher used by Subaru Hitachi SH72543R/SH72544R bootloaders
 * (per FastECU, GPL-3.0). [level] selects which seed/cipher-output permutation applies
 * (1, 3 or 5) — the round function and key schedule are the same for all three; only the
 * 4-byte seed/key byte ordering differs.
 */
class FeistelCipher(private val masterKey: ByteArray, private val level: Int) : SeedKeyAlgorithm {
    init {
        require(masterKey.size == 32) { "Feistel master key must be 32 bytes, got ${masterKey.size}" }
    }

    override fun computeKey(seed: ByteArray): ByteArray {
        require(seed.size == 4) { "Expected a 4-byte seed, got ${seed.size}" }
        val levelIdx = levelIndex(level)

        // 16 big-endian 16-bit round keys from the 32-byte master key.
        val rk = ShortArray(16) {
            (((masterKey[it * 2].toInt() and 0xFF) shl 8) or (masterKey[it * 2 + 1].toInt() and 0xFF)).toShort()
        }

        val permutedSeed = permute(seed, O_PERM[levelIdx])
        val plaintext = beToInt(permutedSeed)
        val cipherOut = feistel(rk, plaintext)
        val cipherBytes = beFromInt(cipherOut)
        return permute(cipherBytes, W_PERM[levelIdx])
    }

    private companion object {
        // S-box, 32 nibble entries.
        val S = intArrayOf(
            5, 6, 7, 1, 9, 12, 13, 8, 10, 13, 2, 11, 15, 4, 0, 3,
            11, 4, 6, 0, 15, 2, 13, 9, 5, 12, 1, 10, 3, 13, 14, 8,
        )
        val O_PERM = arrayOf(intArrayOf(0, 1, 2, 3), intArrayOf(2, 0, 1, 3), intArrayOf(2, 1, 3, 0))
        val W_PERM = arrayOf(intArrayOf(2, 3, 0, 1), intArrayOf(1, 3, 0, 2), intArrayOf(0, 2, 1, 3))

        fun levelIndex(level: Int) = when (level) {
            1 -> 0; 3 -> 1; 5 -> 2
            else -> throw IllegalArgumentException("level must be 1, 3 or 5, got $level")
        }

        /** Round sub-function: mixes s3 (right half) with the round key, through the S-box. */
        fun k(s3: Int, s4: Int): Int {
            val v = (s3 xor s4) and 0xFFFF
            val idx0 = v and 0x1F
            val idx1 = (v shr 4) and 0x1F
            val idx2 = (v shr 8) and 0x1F
            val idx3 = ((v shr 12) and 0xF) or ((v and 1) shl 4)

            val result = (S[idx0] and 0xF) or
                ((S[idx1] and 0xF) shl 4) or
                ((S[idx2] and 0xF) shl 8) or
                ((S[idx3] and 0xF) shl 12)

            // rotate left 3 bits in 16 bits
            return ((result and 7) shl 13) or (result ushr 3)
        }

        fun feistel(rk: ShortArray, pt: Int): Int {
            var s2 = (pt ushr 16) and 0xFFFF
            var s3 = pt and 0xFFFF
            for (i in 0 until 16) {
                val s4 = rk[15 - i].toInt() and 0xFFFF
                val s5 = k(s3, s4) and 0xFFFF
                val s6 = (s5 xor s2) and 0xFFFF
                s2 = s3
                s3 = s6
            }
            return (s2 shl 16) or s3
        }

        fun permute(b: ByteArray, p: IntArray) = ByteArray(4) { b[p[it]] }
        fun beToInt(b: ByteArray) =
            ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or
                ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
        fun beFromInt(n: Int) = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }
}

/**
 * AES-ECB based seed/key: answer = AES-encrypt(seed, key), single block, no padding. [masterKey]
 * sets which AES variant (16 bytes = AES-128, the 2022+ engine profile; 32 = AES-256) the same way
 * Java's [SecretKeySpec] always has.
 *
 * Used by [EngineProfile.WRX_FA24_2022_PLUS] (AES-128): per FastECU's source notes, this scheme and
 * these keys were checked against live SecurityAccess seed/answer exchanges on a real 2022-2024 WRX —
 * not just a guess at the format — though RayTuned hasn't confirmed it independently yet.
 */
class AesSeedKey(private val masterKey: ByteArray) : SeedKeyAlgorithm {
    init {
        require(masterKey.size == 16 || masterKey.size == 32) { "AES key must be 16 or 32 bytes, got ${masterKey.size}" }
    }

    override fun computeKey(seed: ByteArray): ByteArray {
        val block = ByteArray(16)
        seed.copyInto(block, 0, 0, minOf(seed.size, 16))
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(masterKey, "AES"))
        return cipher.doFinal(block)
    }
}

/**
 * 2013–2020 Subaru BRZ / Scion FR-S / Toyota 86 (Denso SH72531, 1.25 MB) SecurityAccess (0x27 0x61 / 0x62)
 * seed/key algorithm, directly matching FastECU's `FlashEcuSubaruDensoSH72531Can::generate_can_seed_key()`.
 *
 * Uses the same 16-round Feistel network, S-box, and key schedule (`78B1 4625 ... 862B`) as
 * [EngineProfile.WRX_FA20_2015_2021] level 3, with straight big-endian 32-bit input and a final 16-bit
 * half-swap (equivalent to [FeistelCipher] level 1).
 */
object DensoSh72531SeedKey : SeedKeyAlgorithm {
    private val MASTER_KEY = hexKey("78B14625201C9EA5AD6B35F4FD215E71B0467F4A4B7593F9189589613ECC862B")
    private val cipher = FeistelCipher(MASTER_KEY, level = 1)

    override fun computeKey(seed: ByteArray): ByteArray = cipher.computeKey(seed)
}
