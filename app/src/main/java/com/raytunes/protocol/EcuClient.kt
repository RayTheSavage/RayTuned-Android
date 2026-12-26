package com.raytunes.protocol

import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Request/response channel to the engine ECU.
 * Subaru engine ECU: requests go to CAN id 0x7E0, answers come back on 0x7E8.
 */
class EcuClient(
    private val link: EcuLink,
    val requestId: Int = 0x7E0,
    val responseId: Int = 0x7E8,
) {
    private val mutex = Mutex()

    private companion object {
        /** TesterPresent with "suppress positive response": keeps the session alive, the ECU answers nothing. */
        val TESTER_PRESENT_QUIET = byteArrayOf(0x3E, 0x80.toByte())
        const val RESPONSE_PENDING_WAIT_MS = 5500L
        const val RESPONSE_PENDING_DEADLINE_MS = 60_000L
    }

    /**
     * Sends [payload] and returns the ECU's answer. With [keepAliveMs] above 0, a keep-alive (3E 80)
     * goes out that often while the answer is awaited — a flash erase takes 5–30 s and the original tool
     * keeps the session alive every ~2 s meanwhile.
     */
    suspend fun request(payload: ByteArray, timeoutMs: Long = 1000, keepAliveMs: Long = 0): ByteArray = mutex.withLock {
        if (keepAliveMs <= 0) {
            exchange(payload, timeoutMs)
        } else coroutineScope {
            val keepAlive = launch {
                while (true) {
                    delay(keepAliveMs)
                    try {
                        link.sendUnacknowledged(requestId, responseId, TESTER_PRESENT_QUIET)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // A missed keep-alive isn't fatal: the real answer (or its timeout) decides.
                    }
                }
            }
            try {
                exchange(payload, timeoutMs)
            } finally {
                keepAlive.cancel()
            }
        }
    }

    private suspend fun exchange(payload: ByteArray, timeoutMs: Long): ByteArray {
        var response = link.request(requestId, responseId, payload, timeoutMs)
        val deadline = System.currentTimeMillis() + RESPONSE_PENDING_DEADLINE_MS
        // 7F <sid> 78 = "busy, answer coming" (common during flashing)
        while (isResponsePending(response, payload)) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) {
                throw IsoTpException("ECU stayed busy too long (NRC 0x78)")
            }
            response = link.receive(requestId, responseId, minOf(RESPONSE_PENDING_WAIT_MS, remaining))
        }
        return response
    }

    private fun isResponsePending(r: ByteArray, payload: ByteArray): Boolean =
        payload.isNotEmpty() && r.size >= 3 && r.u(0) == 0x7F && r.u(1) == payload.u(0) && r.u(2) == 0x78
}
