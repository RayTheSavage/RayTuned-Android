package com.raytunes.protocol

import com.raytunes.transport.toHex
import com.raytunes.transport.u
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A SUBUDS step the ECU refused. [nrc] is the UDS negative response code (0x31 = address out of range). */
open class SubUdsException(message: String, val nrc: Int? = null) : Exception(message)

/** One RAM range for a dynamic identifier: full 32-bit [address], [length] bytes. */
data class RamRange(val address: Long, val length: Int)

/**
 * How the wanted RAM bytes are spread over dynamic identifiers F300, F301... and where each byte
 * lands in the read reply.
 */
class SubUdsPlan(
    val dids: List<Int>,
    val ranges: List<List<RamRange>>,
    /** For each wanted key, the reply offset of each of its bytes (in address order). */
    private val byteOffsets: Map<String, IntArray>,
    /** Keys whose bytes are in each identifier, to name them if the ECU refuses that identifier. */
    val keysByDid: List<List<String>>,
    /** Expected length of the whole read reply, 0x62 included. */
    val replyLength: Int,
) {
    fun bytesOf(key: String, reply: ByteArray): ByteArray? =
        byteOffsets[key]?.let { offs -> ByteArray(offs.size) { reply[offs[it]] } }
}

/**
 * SUBUDS: Subaru RAM logging over plain UDS (ISO 14229) on CAN, from Jengacat's overview and
 * RomRaider subuds-pr branch. Read-only, no security access, nothing is written to the ECU:
 *
 *   22 F182                         ECU ID (the same 5 bytes as the SSM ROM ID)
 *   10 03                           extended session (needed before 0x2C)
 *   2C 03                           clear dynamic identifiers (always before defining)
 *   2C 02 F3xx 14 {addr4 len1}...   define F300.. by RAM address
 *   22 F300 F301 ...                read them all, every sample
 *
 * If the ECU drops the session (quiet for ~3 s on SH7254x, ~5 s on RH850) it clears the
 * definitions and a read answers 7F 22 31: open the session again, clear, redefine, read.
 * NOT yet tried on a car (only the original author's ECU emulator).
 */
object SubUds {
    /** SH7254x (2015–2021 FA20DIT / FB16DIT / FA24DIT) answers UDS on the usual engine IDs. */
    const val SH_TESTER_ID = 0x7E0
    const val SH_ECU_ID = 0x7E8
    /** RH850 (2022+) answers UDS only on its physical IDs, not 0x7E0 (that's OBD only there). */
    const val RH850_TESTER_ID = 0x7A2
    const val RH850_ECU_ID = 0x7AA

    const val FIRST_DID = 0xF300
    const val MAX_DIDS = 20
    const val MAX_RANGES_PER_DID = 10
    const val MAX_BYTES_PER_DID = 0x3FE
    const val MAX_RANGE_BYTES = 100
    const val MAX_REPLY_BYTES = 0xFFF
    /** Unused bytes bridged to keep two needs in one range (cheaper than a new range). */
    const val MAX_GAP = 2

    /** One value to log: [key] names it, [length] bytes from [address]. */
    data class Need(val key: String, val address: Long, val length: Int)

    /**
     * Packs [needs] into ranges and identifiers within the ECU's limits. Throws if they don't fit
     * (too many values for one read), so the caller can log fewer.
     */
    fun plan(needs: List<Need>, maxDids: Int = MAX_DIDS): SubUdsPlan {
        require(needs.isNotEmpty()) { "Nothing to log" }
        var last: SubUdsException? = null
        // Bridge small gaps first; if that needs more identifiers than allowed (e.g. an ELM adapter that
        // keeps reads to one frame), bridge bigger gaps: fewer, longer ranges, a few unused bytes read.
        for (gap in listOf(MAX_GAP, 8, 32, MAX_RANGE_BYTES)) {
            try {
                return planWithGap(needs, gap, maxDids.coerceIn(1, MAX_DIDS))
            } catch (e: SubUdsException) {
                last = e
            }
        }
        throw last!!
    }

    private fun planWithGap(needs: List<Need>, maxGap: Int, maxDids: Int): SubUdsPlan {
        val wanted = sortedSetOf<Long>()
        needs.forEach { n ->
            require(n.length in 1..MAX_RANGE_BYTES) { "${n.key}: length ${n.length} not supported" }
            for (i in 0 until n.length) wanted += n.address + i
        }

        // Merge the wanted bytes into ranges: bridge gaps of up to MAX_GAP, cap each range's length.
        val ranges = mutableListOf<RamRange>()
        var start = wanted.first()
        var end = start
        for (b in wanted.drop(1)) {
            if (b - end - 1 <= maxGap && b - start + 1 <= MAX_RANGE_BYTES) {
                end = b
            } else {
                ranges += RamRange(start, (end - start + 1).toInt())
                start = b; end = b
            }
        }
        ranges += RamRange(start, (end - start + 1).toInt())

        // Fill F300, F301... in order.
        val perDid = mutableListOf<MutableList<RamRange>>()
        for (r in ranges) {
            val cur = perDid.lastOrNull()
            if (cur == null || cur.size >= MAX_RANGES_PER_DID || cur.sumOf { it.length } + r.length > MAX_BYTES_PER_DID) {
                perDid += mutableListOf(r)
            } else cur += r
        }
        if (perDid.size > maxDids) throw SubUdsException("Too many values for one read (${perDid.size} identifiers needed, $maxDids allowed on this connection). Log fewer.")

        // Lay out the reply: 0x62, then per identifier its 2-byte echo and its data.
        val offsetOfAddress = HashMap<Long, Int>()
        var pos = 1
        val dids = perDid.indices.map { FIRST_DID + it }
        perDid.forEach { rs ->
            pos += 2
            rs.forEach { r -> for (i in 0 until r.length) offsetOfAddress[r.address + i] = pos + i; pos += r.length }
        }
        if (pos > MAX_REPLY_BYTES) throw SubUdsException("Too many values for one read ($pos reply bytes, the ECU allows $MAX_REPLY_BYTES). Log fewer.")

        val byteOffsets = needs.associate { n -> n.key to IntArray(n.length) { offsetOfAddress.getValue(n.address + it) } }
        val keysByDid = perDid.map { rs ->
            needs.filter { n -> rs.any { r -> n.address < r.address + r.length && r.address < n.address + n.length } }.map { it.key }
        }
        return SubUdsPlan(dids, perDid, byteOffsets, keysByDid, pos)
    }

    /** The ECU's 5-byte ID from 22 F182 as hex (e.g. "A629A07407"), or null if it doesn't answer. */
    suspend fun identify(ecu: EcuClient, timeoutMs: Long = 1000): String? {
        val resp = runCatching { ecu.request(byteArrayOf(0x22, 0xF1.toByte(), 0x82.toByte()), timeoutMs) }.getOrNull() ?: return null
        if (resp.size < 8 || resp.u(0) != 0x62 || resp.u(1) != 0xF1 || resp.u(2) != 0x82) return null
        return resp.copyOfRange(3, 8).toHex("")
    }

    suspend fun startSession(ecu: EcuClient) = expect(ecu, byteArrayOf(0x10, 0x03), 0x50, "opening the diagnostic session")

    suspend fun clear(ecu: EcuClient) = expect(ecu, byteArrayOf(0x2C, 0x03), 0x6C, "clearing the logging identifiers")

    /** 2C 02 <did> 14 {addr4 len1}... Addresses are always sent big-endian, 4 bytes. */
    fun defineRequest(did: Int, ranges: List<RamRange>): ByteArray {
        val out = mutableListOf<Byte>(0x2C, 0x02, (did shr 8).toByte(), did.toByte(), 0x14)
        ranges.forEach { r ->
            out += (r.address shr 24).toByte(); out += (r.address shr 16).toByte()
            out += (r.address shr 8).toByte(); out += r.address.toByte(); out += r.length.toByte()
        }
        return out.toByteArray()
    }

    suspend fun define(ecu: EcuClient, did: Int, ranges: List<RamRange>, names: List<String>) {
        val resp = ecu.request(defineRequest(did, ranges), 1000)
        if (resp.size >= 3 && resp.u(0) == 0x7F) {
            val nrc = resp.u(2)
            val why = when (nrc) {
                0x31 -> "an address is outside the RAM this ECU lets you log"
                0x33 -> "an address is in flash, which can't be logged without unlocking"
                0x22 -> "the ECU wasn't ready (identifier already defined)"
                else -> "NRC 0x%02X".format(nrc)
            }
            throw SubUdsException("The ECU refused to log ${names.joinToString()}: $why.", nrc)
        }
        if (resp.size < 4 || resp.u(0) != 0x6C || resp.u(1) != 0x02 || resp.u(2) != (did shr 8 and 0xFF) || resp.u(3) != (did and 0xFF)) {
            throw SubUdsException("Unexpected answer defining %04X: %s".format(did, resp.toHex()))
        }
    }

    fun readRequest(dids: List<Int>): ByteArray =
        byteArrayOf(0x22) + ByteArray(dids.size * 2) { i -> (dids[i / 2] shr (if (i % 2 == 0) 8 else 0)).toByte() }

    /** Checks a read reply against [plan]: 0x62, each identifier echoed in order, right length. */
    fun replyMatches(reply: ByteArray, plan: SubUdsPlan): Boolean {
        if (reply.size != plan.replyLength || reply.u(0) != 0x62) return false
        var pos = 1
        plan.dids.forEachIndexed { i, did ->
            if (reply.u(pos) != (did shr 8 and 0xFF) || reply.u(pos + 1) != (did and 0xFF)) return false
            pos += 2 + plan.ranges[i].sumOf { it.length }
        }
        return true
    }

    private suspend fun expect(ecu: EcuClient, req: ByteArray, positive: Int, doing: String) {
        val resp = ecu.request(req, 1000)
        if (resp.isEmpty() || resp.u(0) != positive) {
            throw SubUdsException("The ECU refused $doing: ${resp.toHex()}", if (resp.size >= 3 && resp.u(0) == 0x7F) resp.u(2) else null)
        }
    }

    /**
     * Read-only startup diagnostic probe for high-speed logging capabilities:
     *  1. Checks whether the ECU implements UDS 0x2A (ReadDataByPeriodicIdentifier) via `2A 04`,
     *     defines `0xF200`, and tests `2A 03 00` (fast rate). If the ECU answers `7F 2A 33`
     *     (securityAccessDenied) and [tryUnlock] is provided, tries SecurityAccess levels (5 -> 3 -> 1)
     *     in the normal extended session (10 03, read-only, never programming mode), stopping immediately
     *     on any invalid-key/lockout response. If `2A 03 00` succeeds (`6A`), listens for 400 ms to measure
     *     the push rate and capture sample frame hex, then stops (`2A 04`).
     *  2. Benchmarks 3 single-frame `22 F300` reads (5-byte reply, no Flow Control / Consecutive Frames).
     *
     * Always clears periodic/dynamic identifiers and returns to the default session (10 01) if security
     * was unlocked. Returns human-readable lines for the Console.
     */
    suspend fun probeFastLogging(
        ecu: EcuClient,
        link: com.raytunes.transport.EcuLink,
        sampleAddress: Long,
        sampleLength: Int,
        unlockLevels: List<Int> = listOf(5, 3, 1),
        tryUnlock: (suspend (level: Int) -> String?)? = null,
    ): List<String> {
        val lines = mutableListOf<String>()
        val len = sampleLength.coerceIn(1, 2)
        var unlockedAny = false

        suspend fun testStartPeriodic(sb: StringBuilder): ByteArray? {
            runCatching { clear(ecu) }
            val defReq = defineRequest(0xF200, listOf(RamRange(sampleAddress, len)))
            val defResp = runCatching { ecu.request(defReq, 500) }.getOrNull()
            sb.append(", 2C(F200)->${defResp?.toHex("") ?: "timeout"}")
            if (defResp == null || defResp.isEmpty() || defResp.u(0) != 0x6C) return null

            val baselineCounts = HashMap<Int, Int>()
            var baselineTotal = 0
            val activeFrames = HashMap<Int, MutableList<Pair<Long, ByteArray>>>()
            var activeTotal = 0
            var startResp: ByteArray? = null

            link.setSniffAll(true)
            try {
                // 1. Short baseline BEFORE 2A 03 00 so normal car broadcast IDs are separated out.
                val baseDeadline = System.currentTimeMillis() + 250
                while (true) {
                    val rem = baseDeadline - System.currentTimeMillis()
                    if (rem <= 0) break
                    val f = link.receiveSniffedFrame(rem) ?: break
                    baselineTotal++
                    baselineCounts[f.id] = (baselineCounts[f.id] ?: 0) + 1
                }

                // 2. Start fast periodic streaming (0x2A 0x03 0x00) and record everything for 500 ms.
                startResp = runCatching { ecu.request(byteArrayOf(0x2A, 0x03, 0x00), 500) }.getOrNull()
                sb.append(", 2A0300->${startResp?.toHex("") ?: "timeout"}")
                if (startResp != null && startResp.isNotEmpty() && startResp.u(0) == 0x6A) {
                    val actDeadline = System.currentTimeMillis() + 500
                    while (true) {
                        val rem = actDeadline - System.currentTimeMillis()
                        if (rem <= 0) break
                        val f = link.receiveSniffedFrame(rem) ?: link.receiveRawFrame(ecu.responseId, rem) ?: break
                        // Ignore the 0x6A positive response itself if it echoed into the sniff channel.
                        if (f.id == ecu.responseId && f.data.size >= 2 && f.data.u(0) == 0x01 && f.data.u(1) == 0x6A) continue
                        activeTotal++
                        activeFrames.getOrPut(f.id) { mutableListOf() }.add(System.nanoTime() to f.data)
                    }
                    runCatching { ecu.request(byteArrayOf(0x2A, 0x04), 400) }
                }
            } finally {
                runCatching { link.setSniffAll(false) }
            }

            if (startResp != null && startResp.isNotEmpty() && startResp.u(0) == 0x6A) {
                fun fmtId(id: Int, list: List<Pair<Long, ByteArray>>): String {
                    val hz = list.size / 0.5
                    val dt = if (list.size >= 2) (list.last().first - list.first().first) / 1e6 / (list.size - 1) else null
                    val ex = list.take(2).joinToString("/") { it.second.toHex("") }
                    return String.format(
                        java.util.Locale.US,
                        "0x%03X:%d(~%.0fHz%s,ex=%s)",
                        id,
                        list.size,
                        hz,
                        dt?.let { String.format(java.util.Locale.US, ",dt=%.1fms", it) } ?: "",
                        ex,
                    )
                }
                sb.append(" | sniff base=$baselineTotal(${baselineCounts.size}IDs) act=$activeTotal(${activeFrames.size}IDs)")
                val newIds = activeFrames.entries.filter { it.key !in baselineCounts }.sortedByDescending { it.value.size }
                if (newIds.isNotEmpty()) {
                    sb.append(" | NEW: ").append(newIds.take(5).joinToString(", ") { fmtId(it.key, it.value) })
                }
                // Baseline was 250 ms, active was 500 ms (expected ~2x count); flag anything jumping > 3.2x + >= 4 frames.
                val boosted = activeFrames.entries.filter { (id, list) ->
                    val b = baselineCounts[id] ?: return@filter false
                    list.size >= 4 && list.size > b * 3.2
                }.sortedByDescending { it.value.size }
                if (boosted.isNotEmpty()) {
                    sb.append(" | BOOSTED: ").append(boosted.take(5).joinToString(", ") { fmtId(it.key, it.value) })
                }
                if (newIds.isEmpty() && boosted.isEmpty() && activeFrames.isNotEmpty()) {
                    val sampleIds = activeFrames.entries.sortedByDescending { it.value.size }.take(5)
                        .joinToString(", ") { "0x%03X:%d(base=%d)".format(it.key, it.value.size, baselineCounts[it.key] ?: 0) }
                    sb.append(" | TOP: $sampleIds")
                }
            }
            return startResp
        }

        try {
            startSession(ecu)

            // 1. UDS 0x2A ReadDataByPeriodicIdentifier probe
            val stopResp = runCatching { ecu.request(byteArrayOf(0x2A, 0x04), 400) }.getOrNull()
            val unsupported = stopResp != null && stopResp.size >= 3 && stopResp.u(0) == 0x7F && stopResp.u(2) == 0x11
            if (stopResp == null) {
                lines += "Probe 0x2A: no answer to 2A 04 (timeout)"
            } else if (unsupported) {
                lines += "Probe 0x2A: unsupported on this ECU (2A 04 -> ${stopResp.toHex()})"
            } else {
                val sb = StringBuilder("Probe 0x2A: 2A04->${stopResp.toHex("")}")
                var startResp = testStartPeriodic(sb)
                val needsSecurity = (stopResp.size >= 3 && stopResp.u(0) == 0x7F && stopResp.u(2) == 0x33) ||
                    (startResp != null && startResp.size >= 3 && startResp.u(0) == 0x7F && startResp.u(2) == 0x33)
                if (needsSecurity && tryUnlock != null) {
                    for (level in unlockLevels) {
                        val tag = if (level < 16) "L$level" else "0x%02X".format(java.util.Locale.US, level)
                        val err = tryUnlock(level)
                        if (err != null) {
                            sb.append(" | 27($tag):$err")
                            // Never burn attempts if the ECU rejected a key or is locked out.
                            if (err.contains("rejected", true) || err.contains("locked", true) || err.contains("delay", true)) break
                            continue
                        }
                        unlockedAny = true
                        sb.append(" | 27($tag):OK")
                        startResp = testStartPeriodic(sb)
                        if (startResp == null || startResp.isEmpty() || startResp.u(0) == 0x6A || !(startResp.size >= 3 && startResp.u(0) == 0x7F && startResp.u(2) == 0x33)) {
                            break
                        }
                    }
                }
                lines += sb.toString()
            }

            // 2. Single-frame 22 F300 speed benchmark (no Flow Control / no Consecutive Frames)
            runCatching { clear(ecu) }
            val defF300 = runCatching {
                define(ecu, FIRST_DID, listOf(RamRange(sampleAddress, len)), listOf("probe"))
                true
            }.getOrDefault(false)
            if (defF300) {
                val req = readRequest(listOf(FIRST_DID))
                val ok = runCatching { ecu.request(req, 500) }.isSuccess
                if (ok) {
                    val samplesMs = mutableListOf<Double>()
                    repeat(3) {
                        val t0 = System.nanoTime()
                        val r = runCatching { ecu.request(req, 500) }.getOrNull()
                        if (r != null && r.isNotEmpty() && r.u(0) == 0x62) {
                            samplesMs += (System.nanoTime() - t0) / 1e6
                        }
                    }
                    if (samplesMs.isNotEmpty()) {
                        val avg = samplesMs.average()
                        val hz = if (avg > 0.0) 1000.0 / avg else 0.0
                        lines += String.format(java.util.Locale.US, "Probe 1-frame SUBUDS (%dB): %.1f ms (~%.1f Hz)", 3 + len, avg, hz)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            lines += "Probe fast logging skipped: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            runCatching { ecu.request(byteArrayOf(0x2A, 0x04), 300) }
            runCatching { clear(ecu) }
            if (unlockedAny) {
                // Return to default session so security is cleanly re-locked before normal logging begins.
                runCatching { ecu.request(byteArrayOf(0x10, 0x01), 400) }
            }
        }
        return lines
    }
}

/**
 * Keeps one SUBUDS logging setup on [ecu]: defines the identifiers when the wanted values change,
 * then reads them each sample. If the ECU dropped the session (a read answers 7F 22 ...), it opens
 * it again, redefines and reads once more.
 */
class SubUdsReader(
    private val ecu: EcuClient,
    private val maxDids: Int = SubUds.MAX_DIDS,
    private val readTimeoutMs: Long = READ_TIMEOUT_MS,
) {
    private var plannedFor: List<SubUds.Need>? = null
    private var plan: SubUdsPlan? = null
    private var defined = false
    /** A selection the ECU refused to set up (e.g. an address outside its RAM): don't retry it every sample. */
    private var refused: Pair<List<SubUds.Need>, SubUdsException>? = null
    /** Compact summary of the active plan (e.g. "1 DID, 18B"), for timing diagnostics. */
    @Volatile var lastPlanSummary: String? = null
        private set
    /** Retries performed on the most recent [read] call (non-zero = dropped or out-of-order frames). */
    @Volatile var lastReadRetries: Int = 0
        private set
    @Volatile var lastRetryReason: String? = null
        private set

    suspend fun read(needs: List<SubUds.Need>): Map<String, ByteArray> {
        if (needs.isEmpty()) return emptyMap()
        lastReadRetries = 0
        lastRetryReason = null
        refused?.let { (forNeeds, why) -> if (forNeeds == needs) throw why }
        if (needs != plannedFor) {
            plannedFor = needs
            defined = false
            plan = try {
                SubUds.plan(needs, maxDids)
            } catch (e: SubUdsException) {
                refused = needs to e
                throw e
            }
        }
        val p = plan!!
        lastPlanSummary = "${p.dids.size} DID${if (p.dids.size == 1) "" else "s"}/${p.replyLength}B"
        if (!defined) {
            try {
                define(p)
            } catch (e: SubUdsException) {
                if (e.nrc == 0x31 || e.nrc == 0x33) refused = needs to e // the addresses themselves are wrong
                throw e
            }
        }
        var reply = readOnce(p)
        if (reply.isNotEmpty() && reply.u(0) == 0x7F) {
            // Session timed out and the ECU forgot the identifiers: normal, rebuild them.
            defined = false
            define(p)
            reply = readOnce(p)
        }
        if (!SubUds.replyMatches(reply, p)) throw SubUdsException("Unexpected logging answer: ${reply.toHex()}")
        return needs.associate { n -> n.key to p.bytesOf(n.key, reply)!! }
    }

    /**
     * Read the identifiers once, retrying a transport hiccup. Over Bluetooth we reassemble the ECU's
     * multi-frame reply ourselves, so an occasional consecutive frame is lost in transit ("ECU stopped
     * mid-message"). The session is still up, so just read again — a fresh read almost always lands.
     * Uses a tight per-frame timeout ([READ_TIMEOUT_MS]) so a single dropped frame recovers quickly
     * instead of stalling logging for a full second.
     */
    private suspend fun readOnce(p: SubUdsPlan): ByteArray {
        var attempt = 0
        while (true) {
            try {
                return ecu.request(SubUds.readRequest(p.dids), readTimeoutMs)
            } catch (e: IsoTpException) {
                if (++attempt >= READ_ATTEMPTS) throw e
                lastReadRetries++
                lastRetryReason = e.message
            }
        }
    }

    /** Forget the definitions (e.g. after something else changed the ECU's session). */
    fun reset() { defined = false }

    private suspend fun define(p: SubUdsPlan) {
        SubUds.startSession(ecu)
        SubUds.clear(ecu)
        p.dids.forEachIndexed { i, did -> SubUds.define(ecu, did, p.ranges[i], p.keysByDid[i]) }
        defined = true
    }

    private companion object {
        /** Read attempts before giving up — covers a consecutive frame lost over Bluetooth. */
        const val READ_ATTEMPTS = 3
        /** Per-frame timeout for live SUBUDS reads: fast recovery on a dropped frame, plenty for healthy BT/USB. */
        const val READ_TIMEOUT_MS = 250L
    }
}

/**
 * How wanted RAM values are packed for hybrid UDS 0x2A + 0x22 fast logging:
 *  - Up to [MAX_PDIDS] (5) contiguous `<= 7`-byte RAM windows go into 0x2A periodic DIDs
 *    (`0xF200..0xF204` -> CAN IDs `0x771..0x775` at 100 Hz), prioritizing fast transient channels.
 *  - Any remaining overflow parameters (temps, trims, DAM, etc.) go into [overflowPlan] (`0xF300..`)
 *    and are refreshed concurrently on `0x7E8` every ~150 ms inside the same diagnostic session.
 */
class SubUdsPeriodicPlan(
    val pdids: List<Int>,
    val ranges: List<List<RamRange>>,
    val keysByPdid: List<List<String>>,
    val dataBytesPerPdid: IntArray,
    private val locations: Map<String, Location>,
    val overflowNeeds: List<SubUds.Need> = emptyList(),
    val overflowPlan: SubUdsPlan? = null,
) {
    data class Location(val pdidIndex: Int, val frameOffset: Int, val length: Int)

    val totalDataBytes: Int get() = dataBytesPerPdid.sum()

    fun decodePeriodic(frames: Array<ByteArray?>): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>((locations.size + overflowNeeds.size) * 2)
        for ((key, loc) in locations) {
            val f = frames[loc.pdidIndex] ?: continue
            if (loc.frameOffset + loc.length <= f.size) {
                out[key] = f.copyOfRange(loc.frameOffset, loc.frameOffset + loc.length)
            }
        }
        return out
    }

    /** Backwards-compatible helper used by unit tests (decodes periodic entries). */
    fun decodeAll(frames: Array<ByteArray?>): Map<String, ByteArray> = decodePeriodic(frames)

    companion object {
        const val FIRST_PDID = 0xF200
        const val MAX_BYTES_PER_PDID = 7
        /** Confirmed on 2020 WRX (LF9G002T): ECU has exactly 5 simultaneous 0x2A fast slots (0xF200..0xF204; slot 5 returns 7F 2A 22). */
        const val MAX_PDIDS = 5

        /** Fast transient channels prioritized for the 5 x 100 Hz 0x2A slots when > 5 windows are needed. */
        private val FAST_PRIORITY_WEIGHTS: Map<String, Int> = mapOf(
            // Legacy built-in J*/L* IDs
            "subuds_J01" to 100, // Engine Speed (RPM)
            "subuds_J08" to 95,  // Manifold Relative Pressure (Boost)
            "subuds_L04" to 90,  // Feedback Knock Correction
            "subuds_J04" to 85,  // Ignition Timing
            "subuds_J15" to 80,  // Throttle Position
            "subuds_J05" to 75,  // Mass Airflow
            "subuds_L09" to 70,  // Fuel Rail Pressure
            "subuds_J19" to 65,  // Closed Loop Lambda (AFR)
            "subuds_J35" to 60,  // A/F Sensor Lambda
            "subuds_L05" to 55,  // Fine Learning Knock Correction
            "subuds_J10" to 50,  // Wastegate Duty
            "subuds_L11" to 45,  // Target Boost
            "subuds_J21" to 40,  // Fuel Correction (STFT)
            // Updated GitHub P*/E* IDs
            "subuds_P8" to 100,  // Engine Speed (RPM)
            "subuds_P25" to 95,  // Manifold Relative Pressure (Boost)
            "subuds_E10" to 90,  // Feedback Knock Correction
            "subuds_P10" to 85,  // Ignition Timing
            "subuds_P74" to 80,  // Throttle Position
            "subuds_P12" to 75,  // Mass Airflow
            "subuds_P78" to 70,  // Fuel Rail Pressure
            "subuds_P66" to 65,  // Closed Loop Lambda (AFR)
            "subuds_P58" to 60,  // A/F Sensor Lambda
            "subuds_E12" to 55,  // Fine Learning Knock Correction
            "subuds_P36" to 50,  // Wastegate Duty
            "subuds_L13" to 50,  // Wastegate Duty (Full Resolution)
            "subuds_E6" to 45,   // Target Boost
            "subuds_P3" to 40,   // Fuel Correction (STFT)
            // Flex fuel RAM block (6 bytes at FFF95048): weight -15 so the 6-byte window scores 0
            // and stays on the slower F300 overflow poll (~6-20 Hz) instead of taking a 100 Hz slot.
            "flex_ethanol" to -15,
            "flex_status" to -15,
            "flex_mix" to -15,
            "flex_volts" to -15,
            "flex_fuel" to -15,
            "flex_slot" to -15,
        )

        /**
         * Pack [needs] into up to [maxPdids] single-range contiguous `<= 7`-byte periodic DIDs (`0xF200..`)
         * plus an optional [overflowPlan] (`0xF300..`) for any remaining parameters.
         *
         * Confirmed on a real 2020 WRX (`LF9G002T`):
         *  1. The Hitachi SH7254x `0x2A` periodic transmitter reads ONE contiguous block starting at
         *     `range[0].address` (up to 7 bytes) and ignores extra disjoint ranges in the same `0xF2xx`.
         *  2. The ECU allows up to 5 simultaneous `0x2A` fast slots (`0xF200..0xF204` -> `0x771..0x775`).
         */
        fun build(needs: List<SubUds.Need>, maxPdids: Int = MAX_PDIDS): SubUdsPeriodicPlan {
            require(needs.isNotEmpty()) { "Nothing to log" }
            val eligible = needs.filter { it.length in 1..MAX_BYTES_PER_PDID }
            val oversized = needs.filter { it.length !in 1..MAX_BYTES_PER_PDID }
            if (eligible.isEmpty()) {
                throw SubUdsException("No parameters fit within the 7-byte periodic CAN frame limit.")
            }

            // Build all minimal contiguous <= 7-byte windows across eligible needs.
            val sorted = eligible.sortedWith(compareBy<SubUds.Need> { it.address }.thenByDescending { it.length })
            val allWindows = mutableListOf<RamRange>()
            var curStart = sorted[0].address
            var curEnd = curStart + sorted[0].length - 1
            for (n in sorted.drop(1)) {
                val nEnd = n.address + n.length - 1
                val combinedEnd = maxOf(curEnd, nEnd)
                if ((combinedEnd - curStart + 1) <= MAX_BYTES_PER_PDID) {
                    curEnd = combinedEnd
                } else {
                    allWindows += RamRange(curStart, (curEnd - curStart + 1).toInt())
                    curStart = n.address
                    curEnd = nEnd
                }
            }
            allWindows += RamRange(curStart, (curEnd - curStart + 1).toInt())

            val membersOf: Map<RamRange, List<SubUds.Need>> = allWindows.associateWith { w ->
                eligible.filter { n -> n.address >= w.address && n.address + n.length <= w.address + w.length }
            }

            // Select up to [maxPdids] highest-value windows for 100 Hz 0x2A; the rest go to 0x22 F300.
            val cap = maxPdids.coerceIn(1, 15)
            val chosenWindows = if (allWindows.size <= cap) {
                allWindows
            } else {
                allWindows.sortedByDescending { w ->
                    val members = membersOf.getValue(w)
                    val prioritySum = members.sumOf { FAST_PRIORITY_WEIGHTS[it.key] ?: 10 }
                    prioritySum + members.size * 15
                }.take(cap).sortedBy { it.address }
            }
            val chosenSet = chosenWindows.toSet()
            val fastNeeds = chosenWindows.flatMap { membersOf.getValue(it) }
            val overflowNeeds = allWindows.filter { it !in chosenSet }.flatMap { membersOf.getValue(it) } + oversized
            val overflowPlan = if (overflowNeeds.isNotEmpty()) SubUds.plan(overflowNeeds, maxDids = 10) else null

            val locations = HashMap<String, Location>(fastNeeds.size * 2)
            chosenWindows.forEachIndexed { pdidIdx, w ->
                for (n in membersOf.getValue(w)) {
                    // Byte 0 of the 8-byte 0x77x CAN frame is the PDID low byte; RAM window starts at byte 1.
                    locations[n.key] = Location(pdidIdx, 1 + (n.address - w.address).toInt(), n.length)
                }
            }
            val keysByPdid = chosenWindows.map { w -> membersOf.getValue(w).map { it.key } }
            return SubUdsPeriodicPlan(
                pdids = chosenWindows.indices.map { FIRST_PDID + it },
                ranges = chosenWindows.map { listOf(it) },
                keysByPdid = keysByPdid,
                dataBytesPerPdid = IntArray(chosenWindows.size) { chosenWindows[it].length },
                locations = locations,
                overflowNeeds = overflowNeeds,
                overflowPlan = overflowPlan,
            )
        }
    }
}

/** Transient interruption in an active 0x2A periodic stream (e.g. app backgrounded / session timed out). */
class PeriodicStreamInterruptedException(message: String) : SubUdsException(message)

/**
 * High-speed hybrid UDS 0x2A + 0x22 streamer for Subaru FA20DIT ECUs (100 Hz on CAN IDs 0x771..0x775).
 * Unlocks read-only SecurityAccess Level 5 in Extended Session (10 03), defines up to 5 contiguous
 * 7-byte periodic DIDs (`0xF200..0xF204`), and — when more parameters are selected — defines `0xF300..`
 * for the remaining slower parameters and refreshes them concurrently on `0x7E8` every ~150 ms.
 */
class SubUdsPeriodicReader(
    private val ecu: EcuClient,
    private val link: com.raytunes.transport.EcuLink,
    private val unlockLevel5: suspend () -> Unit,
) {
    private var plannedFor: List<SubUds.Need>? = null
    private var plan: SubUdsPeriodicPlan? = null
    private var active = false
    private var hasStreamed = false
    private var latestFrames: Array<ByteArray?> = emptyArray()
    private var seenMask: Long = 0L
    private var allMask: Long = 0L
    private var lastKeepAliveMs: Long = 0L

    private val overflowScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var overflowJob: Job? = null
    @Volatile private var latestOverflow: Map<String, ByteArray> = emptyMap()
    @Volatile private var overflowIoError: java.io.IOException? = null
    @Volatile private var overflowFatalError: SubUdsException? = null

    /** Active plan summary for the Console Perf line (e.g. "2A:5P/17B+22:12v@77x"). */
    @Volatile var lastPlanSummary: String? = null
        private set

    val isActive: Boolean get() = active

    suspend fun read(needs: List<SubUds.Need>): Map<String, ByteArray> {
        if (needs.isEmpty()) return emptyMap()
        if (needs != plannedFor) {
            if (active) stop()
            plannedFor = needs
            hasStreamed = false
            plan = SubUdsPeriodicPlan.build(needs)
            val p = plan!!
            lastPlanSummary = if (p.overflowNeeds.isEmpty()) {
                "2A:${p.pdids.size}P/${p.totalDataBytes}B@77x"
            } else {
                "2A:${p.pdids.size}P/${p.totalDataBytes}B+22:${p.overflowNeeds.size}v@77x"
            }
        }
        val p = plan!!
        if (!active) start(p)

        var restarted = false
        var deadlineMs = System.currentTimeMillis() + SAMPLE_DEADLINE_MS
        val seenIds = HashSet<Int>()
        while (true) {
            overflowIoError?.let { err ->
                overflowIoError = null
                stop()
                throw err
            }
            overflowFatalError?.let { err ->
                overflowFatalError = null
                stop()
                throw err
            }
            val now = System.currentTimeMillis()
            // When overflow 0x22 polling is running every 150 ms, it already keeps 10 03 alive;
            // only send 3E 80 when running pure 0x2A with no overflow job.
            if (p.overflowPlan == null && now - lastKeepAliveMs >= KEEP_ALIVE_MS) {
                try {
                    link.sendUnacknowledged(ecu.requestId, ecu.responseId, TESTER_PRESENT_QUIET)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: java.io.IOException) {
                    cancelOverflow()
                    throw e
                } catch (_: Exception) {
                    // Transient keep-alive miss: if the session actually dropped, the deadline below restarts it.
                }
                lastKeepAliveMs = now
            }
            val remaining = (deadlineMs - now).coerceAtMost(FRAME_TIMEOUT_MS)
            val frame = if (remaining > 0) link.receivePeriodicFrame(remaining) else null
            if (frame == null) {
                val gotPdids = latestFrames.indices.filter { latestFrames[it] != null }
                val missingPdids = latestFrames.indices.filter { latestFrames[it] == null }
                // If some PDIDs arrived on startup while others never arrived within 1 s, do a quick
                // 250 ms pass-all sniff to reveal where the missing PDIDs went, then fall back to 0x22.
                if (!hasStreamed && gotPdids.isNotEmpty() && missingPdids.isNotEmpty()) {
                    val sniffSummary = sniffActiveIds()
                    stop()
                    throw SubUdsException(
                        "0x2A missing PDIDs $missingPdids (got $gotPdids on ${seenIds.joinToString { "0x%03X".format(it) }})$sniffSummary",
                    )
                }
                if (restarted) {
                    stop()
                    throw PeriodicStreamInterruptedException("Periodic stream (0x77x) paused or timed out")
                }
                restarted = true
                stop()
                start(p)
                deadlineMs = System.currentTimeMillis() + SAMPLE_DEADLINE_MS
                continue
            }
            if (frame.data.isEmpty()) continue
            seenIds += frame.id
            val pdidIdx = frame.data.u(0)
            if (pdidIdx !in p.pdids.indices) continue
            if (frame.data.size < 1 + p.dataBytesPerPdid[pdidIdx]) continue

            val bit = 1L shl pdidIdx
            val alreadySeen = (seenMask and bit) != 0L
            latestFrames[pdidIdx] = frame.data
            if (alreadySeen && latestFrames.all { it != null }) {
                hasStreamed = true
                seenMask = bit
                return mergeSample(p)
            }
            seenMask = seenMask or bit
            if (seenMask == allMask) {
                hasStreamed = true
                seenMask = 0L
                return mergeSample(p)
            }
        }
    }

    private fun mergeSample(p: SubUdsPeriodicPlan): Map<String, ByteArray> {
        val out = p.decodePeriodic(latestFrames)
        if (p.overflowNeeds.isNotEmpty()) {
            val snap = latestOverflow
            if (snap.isNotEmpty()) {
                val combined = HashMap<String, ByteArray>(out.size + snap.size)
                combined.putAll(snap)
                combined.putAll(out)
                return combined
            }
        }
        return out
    }

    /** Quick 250 ms pass-all sniff when some PDIDs arrive and others don't, to spot other periodic CAN IDs. */
    private suspend fun sniffActiveIds(): String {
        val counts = HashMap<Int, Int>()
        val sample = HashMap<Int, String>()
        return try {
            link.setSniffAll(true)
            val end = System.currentTimeMillis() + 250
            while (true) {
                val rem = end - System.currentTimeMillis()
                if (rem <= 0) break
                val f = link.receiveSniffedFrame(rem) ?: break
                counts[f.id] = (counts[f.id] ?: 0) + 1
                if (f.id !in sample) sample[f.id] = f.data.toHex("")
            }
            if (counts.isEmpty()) "" else " | bus: " + counts.entries.sortedByDescending { it.value }.take(6)
                .joinToString(", ") { "0x%03X:%d(%s)".format(it.key, it.value, sample[it.key] ?: "") }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        } finally {
            runCatching { link.setSniffAll(false) }
        }
    }

    private suspend fun start(p: SubUdsPeriodicPlan) {
        overflowIoError = null
        overflowFatalError = null
        latestOverflow = emptyMap()
        try {
            SubUds.startSession(ecu)
            unlockLevel5()
            runCatching { ecu.request(byteArrayOf(0x2A, 0x04), 500) }
            SubUds.clear(ecu)
            // Define the up-to-5 periodic DIDs (0xF200..0xF204), each a single contiguous <= 7B window.
            p.pdids.forEachIndexed { i, did -> SubUds.define(ecu, did, p.ranges[i], p.keysByPdid[i]) }
            // Define any overflow parameters in 0xF300.. and grab one initial snapshot so sample #1 is complete.
            val ovPlan = p.overflowPlan
            if (ovPlan != null) {
                ovPlan.dids.forEachIndexed { i, did -> SubUds.define(ecu, did, ovPlan.ranges[i], ovPlan.keysByDid[i]) }
                val initReply = ecu.request(SubUds.readRequest(ovPlan.dids), 500)
                if (!SubUds.replyMatches(initReply, ovPlan)) {
                    val nrc = if (initReply.size >= 3 && initReply.u(0) == 0x7F) initReply.u(2) else null
                    throw SubUdsException("ECU refused overflow 0x22 F300 read: ${initReply.toHex()}", nrc)
                }
                latestOverflow = p.overflowNeeds.associate { n -> n.key to ovPlan.bytesOf(n.key, initReply)!! }
            }
            link.clearPeriodicFrames()

            // Start fast periodic transmission (0x2A 0x03) one PDID at a time (Hitachi SH7254x rejects
            // multi-PDID 2A 03 with NRC 0x31, and accepts individual `2A 03 <pdid>` calls).
            val trace = mutableListOf<String>()
            for (pdid in p.pdids.indices) {
                val resp = ecu.request(startPeriodicRequest(listOf(pdid)), 500)
                val tag = "%02X(%dB)->%s".format(pdid, p.dataBytesPerPdid[pdid], resp.toHex(""))
                trace += tag
                if (resp.isEmpty() || resp.u(0) != 0x6A) {
                    val nrc = if (resp.size >= 3 && resp.u(0) == 0x7F) resp.u(2) else null
                    throw SubUdsException("ECU refused 0x2A [${trace.joinToString(", ")}]", nrc)
                }
            }
            latestFrames = arrayOfNulls(p.pdids.size)
            seenMask = 0L
            allMask = (1L shl p.pdids.size) - 1L
            lastKeepAliveMs = System.currentTimeMillis()
            active = true

            // Launch concurrent background refresher for overflow 0xF300 params on 0x7E8 (isolated from 0x77x).
            if (ovPlan != null) {
                val req = SubUds.readRequest(ovPlan.dids)
                overflowJob = overflowScope.launch {
                    var consecutiveErrors = 0
                    while (isActive) {
                        delay(OVERFLOW_POLL_MS)
                        try {
                            val reply = ecu.request(req, 400)
                            if (SubUds.replyMatches(reply, ovPlan)) {
                                latestOverflow = p.overflowNeeds.associate { n -> n.key to ovPlan.bytesOf(n.key, reply)!! }
                                consecutiveErrors = 0
                            } else if (reply.isNotEmpty() && reply.u(0) == 0x7F) {
                                val nrc = if (reply.size >= 3) reply.u(2) else null
                                // 0x31 means session timed out and cleared F300 -> let main loop restart cleanly.
                                if (nrc == 0x31) {
                                    overflowFatalError = PeriodicStreamInterruptedException("Session cleared overflow F300")
                                } else {
                                    overflowFatalError = SubUdsException("Overflow 0x22 refused while 0x2A active: ${reply.toHex()}", nrc)
                                }
                                break
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: java.io.IOException) {
                            overflowIoError = e
                            break
                        } catch (_: Exception) {
                            if (++consecutiveErrors >= 5) {
                                overflowFatalError = PeriodicStreamInterruptedException("Overflow 0x22 refresh stalled")
                                break
                            }
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            overflowJob?.cancel()
            overflowJob = null
            // Never leave a half-configured periodic stream or unlocked security session behind on error.
            if (e !is java.io.IOException) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(1500L) {
                        runCatching { ecu.request(byteArrayOf(0x2A, 0x04), 400) }
                        runCatching { SubUds.clear(ecu) }
                        runCatching { ecu.request(byteArrayOf(0x10, 0x01), 400) }
                    }
                }
            }
            link.clearPeriodicFrames()
            throw e
        }
    }

    /** Immediately cancel background overflow polling without sending bus teardown (for IOException / disconnect). */
    fun cancelOverflow() {
        overflowJob?.cancel()
        overflowJob = null
        active = false
        latestFrames = emptyArray()
        seenMask = 0L
        latestOverflow = emptyMap()
        overflowIoError = null
        overflowFatalError = null
        link.clearPeriodicFrames()
    }

    /** Cleanly stop overflow polling + periodic streaming and return to default session (re-locking SecurityAccess). */
    suspend fun stop() {
        val job = overflowJob
        overflowJob = null
        withContext(NonCancellable) {
            job?.cancelAndJoin()
            val wasActive = active
            active = false
            latestFrames = emptyArray()
            seenMask = 0L
            if (wasActive) {
                withTimeoutOrNull(1500L) {
                    runCatching { ecu.request(byteArrayOf(0x2A, 0x04), 400) }
                    runCatching { SubUds.clear(ecu) }
                    runCatching { ecu.request(byteArrayOf(0x10, 0x01), 400) }
                }
            }
            link.clearPeriodicFrames()
        }
    }

    private fun startPeriodicRequest(pdidIndices: List<Int>): ByteArray =
        byteArrayOf(0x2A, 0x03) + ByteArray(pdidIndices.size) { pdidIndices[it].toByte() }

    private companion object {
        val TESTER_PRESENT_QUIET = byteArrayOf(0x3E, 0x80.toByte())
        /** Send TesterPresent every 1.0 s (well inside the ~3 s ECU S3 timeout) to survive brief background pauses. */
        const val KEEP_ALIVE_MS = 1000L
        const val FRAME_TIMEOUT_MS = 600L
        const val SAMPLE_DEADLINE_MS = 1000L
        /** Background 0x22 F300 refresh cadence for overflow params (~16-20 Hz) while 0x2A streams at 100 Hz. */
        const val OVERFLOW_POLL_MS = 50L
    }
}
