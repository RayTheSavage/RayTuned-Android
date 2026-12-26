package com.raytunes.protocol

import com.raytunes.transport.toHex
import com.raytunes.transport.u

/** Thrown when the ECU rejects a SecurityAccess attempt (wrong key, locked out, wrong state). */
class SecurityAccessException(message: String) : Exception(message)

/**
 * Computes the key for a SecurityAccess seed. Implementations are per ECU family/profile
 * (see [com.raytunes.rom.EngineSecurity]); the UDS exchange itself never changes.
 */
fun interface SeedKeyAlgorithm {
    fun computeKey(seed: ByteArray): ByteArray
}

/**
 * UDS SecurityAccess (service 0x27), as used to unlock the ECU bootloader before reading
 * or writing flash. Odd sub-function = request seed, even = send key (ISO 14229-1).
 *
 * This only runs the handshake; it has no opinion on which [level] or [SeedKeyAlgorithm] to use
 * for a given car — that mapping lives in [com.raytunes.rom.EngineSecurity].
 */
object SecurityAccess {
    private const val SID_REQUEST = 0x27
    private const val SID_POSITIVE = 0x67
    private const val NEGATIVE_RESPONSE = 0x7F

    // Negative-response codes worth calling out specifically (ISO 14229-1 Annex A).
    private const val NRC_INVALID_KEY = 0x35
    private const val NRC_EXCEEDED_ATTEMPTS = 0x36
    private const val NRC_REQUIRED_TIME_DELAY = 0x37

    /**
     * Runs one full seed/key exchange at [level] (1, 3, 5, ... — the request sub-function is
     * `2*level - 1`, the key sub-function is `2*level`). Returns normally once the ECU accepts
     * the key; throws [SecurityAccessException] otherwise.
     *
     * If the ECU is already unlocked at this level it answers the seed request with an
     * all-zero seed and no key is sent (ISO 14229-1 behaviour) — handled below.
     */
    suspend fun unlock(ecu: EcuClient, level: Int, algorithm: SeedKeyAlgorithm) {
        require(level % 2 == 1) { "SecurityAccess level must be odd (1, 3, 5, ...), got $level" }
        val requestSub = level
        val keySub = level + 1

        val seedResp = ecu.request(byteArrayOf(SID_REQUEST.toByte(), requestSub.toByte()), 2000)
        checkNotNegative(seedResp, "requesting the seed")
        if (seedResp.size < 2 || seedResp.u(0) != SID_POSITIVE || seedResp.u(1) != requestSub) {
            throw SecurityAccessException("Unexpected answer to seed request: ${seedResp.toHex()}")
        }
        val seed = seedResp.copyOfRange(2, seedResp.size)
        if (seed.isEmpty()) {
            throw SecurityAccessException("ECU returned an empty seed: ${seedResp.toHex()}")
        }
        if (seed.all { it == 0.toByte() }) return // already unlocked at this level

        val key = algorithm.computeKey(seed)
        val keyResp = ecu.request(byteArrayOf(SID_REQUEST.toByte(), keySub.toByte(), *key), 2000)
        checkNotNegative(keyResp, "sending the key")
        if (keyResp.size < 2 || keyResp.u(0) != SID_POSITIVE || keyResp.u(1) != keySub) {
            throw SecurityAccessException("Unexpected answer to key: ${keyResp.toHex()}")
        }
    }

    private fun checkNotNegative(resp: ByteArray, doing: String) {
        if (resp.size < 3 || resp.u(0) != NEGATIVE_RESPONSE) return
        val nrc = resp.u(2)
        val reason = when (nrc) {
            NRC_INVALID_KEY -> "the ECU rejected the key (wrong algorithm or keyset for this ECU)"
            NRC_EXCEEDED_ATTEMPTS -> "too many wrong attempts; the ECU is temporarily locked out"
            NRC_REQUIRED_TIME_DELAY -> "the ECU wants a delay before trying again"
            else -> "NRC 0x%02X".format(nrc)
        }
        throw SecurityAccessException("SecurityAccess failed while $doing: $reason")
    }
}
