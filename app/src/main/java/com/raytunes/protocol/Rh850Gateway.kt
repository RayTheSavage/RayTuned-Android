package com.raytunes.protocol

import com.raytunes.rom.AesSeedKey
import com.raytunes.transport.EcuLink
import com.raytunes.transport.toHex
import com.raytunes.transport.u

/**
 * The 2022+ platform's central gateway (CAN 0x763 tester / 0x76B ECU): a diagnostic-bus gatekeeper
 * this generation added, not the car's anti-theft/immobilizer system. It must be disarmed before the
 * engine ECU allows ReadMemoryByAddress (0x23) or flashing — ordinary mode-22 logging reads don't need
 * it (they already work without this, see [SubUds]/[Mode22]).
 *
 * Protocol and the three candidate keys are from FastECU's RH850 module: extended session, AES-128
 * SecurityAccess at level 7 (seed/answer, same scheme as [AesSeedKey]), then RoutineControl START
 * 0x0200 to open the path through. The engine ROM itself doesn't hold this key (it's a separate
 * module), so three candidates from the gateway's own profile data are tried in order; none has been
 * confirmed against a live gateway yet — if one works, note which, so the other two can be dropped.
 */
object Rh850Gateway {
    const val TESTER_ID = 0x763
    const val ECU_ID = 0x76B
    private const val SECURITY_LEVEL = 0x07
    private const val ROUTINE_OPEN_PATH = 0x0200

    /** Three AES-128 keys pulled from the gateway's own profile data (CGW_12265), none yet confirmed live. */
    val CANDIDATE_KEYS: List<ByteArray> = listOf(
        hex16("1BF6344AA6256C70E45D8754CD653FB2"),
        hex16("7692E7932F23A901568DDFA5FF580625"),
        hex16("1B8E5CE1CA38AEB6B4AC07C62FC8D769"),
    )

    /**
     * Disarms the gateway: extended session, try each candidate key until one is accepted, then open
     * the path. Throws [SecurityAccessException] if every candidate is rejected. [onNote] reports which
     * candidate worked (or that all failed), so a confirmed key can be hard-coded later.
     */
    suspend fun disarm(link: EcuLink, onNote: (String) -> Unit = {}) {
        val ecu = EcuClient(link, TESTER_ID, ECU_ID)
        UdsFlash.sessionControl(ecu, UdsFlash.EXTENDED_SESSION)

        var lastError: SecurityAccessException? = null
        var accepted: Int? = null
        for ((i, key) in CANDIDATE_KEYS.withIndex()) {
            try {
                SecurityAccess.unlock(ecu, SECURITY_LEVEL, AesSeedKey(key))
                accepted = i
                break
            } catch (e: SecurityAccessException) {
                lastError = e
                // A lockout/backoff response means further candidates would only dig the hole deeper.
                if (e.message?.contains("locked out", ignoreCase = true) == true || e.message?.contains("delay", ignoreCase = true) == true) break
            }
        }
        if (accepted == null) {
            throw SecurityAccessException("Central gateway SecurityAccess failed on all ${CANDIDATE_KEYS.size} candidate keys: ${lastError?.message}")
        }
        onNote("Central gateway unlocked with candidate key #${accepted + 1}.")

        val resp = ecu.request(byteArrayOf(0x31, 0x01, (ROUTINE_OPEN_PATH shr 8).toByte(), ROUTINE_OPEN_PATH.toByte()), 3000)
        if (resp.isEmpty() || resp.u(0) != 0x71) {
            throw SecurityAccessException("Central gateway wouldn't open the path through (RoutineControl 0x0200): ${resp.toHex()}")
        }
    }

    private fun hex16(hex: String): ByteArray {
        require(hex.length == 32) { "Expected a 16-byte (32 hex char) key, got ${hex.length / 2} bytes" }
        return ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
