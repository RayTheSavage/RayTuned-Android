package com.raytunes.protocol

import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.CancellationException

/**
 * UDS ReadDataByIdentifier (0x22) for the 2022+ WRX (RH850): `22 <did> [<did> ...]` answered
 * `62 <did> <data> [<did> <data> ...]`, in request order. No session change, no unlock.
 */
object Mode22 {
    fun request(dids: List<Int>): ByteArray =
        byteArrayOf(0x22) + ByteArray(dids.size * 2) { i -> (dids[i / 2] shr (if (i % 2 == 0) 8 else 0)).toByte() }

    /** Splits a reply by the known lengths ([wanted] = did to length). Null if it doesn't match exactly. */
    fun parse(reply: ByteArray, wanted: List<Pair<Int, Int>>): Map<Int, ByteArray>? {
        if (reply.isEmpty() || reply.u(0) != 0x62) return null
        val out = LinkedHashMap<Int, ByteArray>()
        var pos = 1
        for ((did, len) in wanted) {
            if (pos + 2 + len > reply.size) return null
            if (reply.u(pos) != (did shr 8 and 0xFF) || reply.u(pos + 1) != (did and 0xFF)) return null
            out[did] = reply.copyOfRange(pos + 2, pos + 2 + len)
            pos += 2 + len
        }
        return if (pos == reply.size) out else null
    }
}

/**
 * Reads Subaru mode-22 values. Two routes, tried in this order the first time:
 *  - [primaryTester]/[primaryEcu]: where this ECU takes its UDS services — the RH850 (2022+) on its own
 *    address 0x7A2/0x7AA (the default), or the SH7254x (2015-2021) on its usual engine address 0x7E0/0x7E8.
 *    Several identifiers per request (multi-frame answers flow-controlled back to that address).
 *  - functional (0x7DF, answer on 0x7E8): what Torque-style apps use. Kept to one identifier per request
 *    so every answer is a single frame (a multi-frame answer would need flow control sent to the ECU's
 *    own address, not 0x7DF).
 * If several identifiers in one request are refused, it falls back to one at a time.
 * Whether the car's gateway passes 0x7A2 through is the open question on a real 2022+ car.
 */
class Mode22Reader(link: EcuLink, primaryTester: Int = SubUds.RH850_TESTER_ID, primaryEcu: Int = SubUds.RH850_ECU_ID) {
    private val primaryName = "0x%X".format(primaryTester)
    private val physical = EcuClient(link, primaryTester, primaryEcu)
    private val functional = EcuClient(link, 0x7DF, 0x7E8)
    private var route: EcuClient? = null
    private var perRequest = if (link.singleFrameReadsOnly) 3 else 8

    /** Which route answers (the primary address, or "0x7DF"), once known. */
    val routeName: String? get() = when (route) { null -> null; physical -> primaryName; else -> "0x7DF" }

    suspend fun read(wanted: List<Pair<Int, Int>>): Map<Int, ByteArray> {
        if (wanted.isEmpty()) return emptyMap()
        val r = route ?: pickRoute(wanted.first())
            ?: throw SubUdsException("The ECU didn't answer mode-22 reads on $primaryName or 0x7DF.")
        val n = if (r === functional) 1 else perRequest
        val out = HashMap<Int, ByteArray>()
        for (group in wanted.chunked(n)) {
            val got = readGroup(r, group)
            if (got == null && group.size > 1) {
                perRequest = 1 // this ECU wants one identifier per request
                group.forEach { one -> readGroup(r, listOf(one))?.let(out::putAll) }
            } else if (got != null) out.putAll(got)
        }
        return out
    }

    private suspend fun pickRoute(first: Pair<Int, Int>): EcuClient? {
        for (c in listOf(physical, functional)) if (readGroup(c, listOf(first)) != null) { route = c; return c }
        return null
    }

    private suspend fun readGroup(c: EcuClient, group: List<Pair<Int, Int>>): Map<Int, ByteArray>? = try {
        Mode22.parse(c.request(Mode22.request(group.map { it.first }), 500), group)
    } catch (e: CancellationException) {
        throw e
    } catch (e: java.io.IOException) {
        throw e
    } catch (e: Exception) {
        null
    }
}
