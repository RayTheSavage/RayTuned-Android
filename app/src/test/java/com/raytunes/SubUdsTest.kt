package com.raytunes

import com.raytunes.definitions.ScalingExpr
import com.raytunes.params.ParamSource
import com.raytunes.params.SubUdsDefinitions
import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.SubUds
import com.raytunes.protocol.SubUdsException
import com.raytunes.protocol.SubUdsReader
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/** SUBUDS RAM logging, against a fake ECU that follows the rules in Jengacat's overview. */
class SubUdsTest {

    /**
     * SH7254x-like ECU: RAM FFF80000-FFF9FFFF (last byte excluded), flash below needs security,
     * 2C 03 required before redefining, reads answer 7F 22 31 once the session dropped.
     */
    internal class FakeUdsEcu(val id: String = "A629A07407") : EcuLink {
        override val displayName = "fake uds"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null
        val ram = ByteArray(0x20000) { (it * 7 + 3).toByte() }
        var extended = false
        val defs = LinkedHashMap<Int, List<Pair<Long, Int>>>()
        var defineRequests = 0
        var maxRequestSeen = 0
        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)

        fun dropSession() { extended = false; defs.clear() }
        private fun ramAt(a: Long) = ram[(a - 0xFFF80000L).toInt()]
        private fun neg(sid: Int, nrc: Int) = byteArrayOf(0x7F, sid.toByte(), nrc.toByte())

        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
            maxRequestSeen = maxOf(maxRequestSeen, payload.size)
            return when (payload.u(0)) {
                0x10 -> { extended = payload.u(1) == 0x03; if (!extended) defs.clear(); byteArrayOf(0x50, payload[1], 0, 0x32, 0x01, 0xF4.toByte()) }
                0x22 -> read(payload)
                0x2C -> define(payload)
                else -> neg(payload.u(0), 0x11)
            }
        }

        private fun read(p: ByteArray): ByteArray {
            if (p.size == 3 && p.u(1) == 0xF1 && p.u(2) == 0x82) return byteArrayOf(0x62, 0xF1.toByte(), 0x82.toByte()) + id.chunked(2).map { it.toInt(16).toByte() }
            val out = mutableListOf<Byte>(0x62)
            for (i in 1 until p.size step 2) {
                val did = (p.u(i) shl 8) or p.u(i + 1)
                val ranges = defs[did] ?: return neg(0x22, 0x31)
                out += p[i]; out += p[i + 1]
                ranges.forEach { (a, n) -> for (k in 0 until n) out += ramAt(a + k) }
            }
            if (out.size > SubUds.MAX_REPLY_BYTES) return neg(0x22, 0x14)
            return out.toByteArray()
        }

        private fun define(p: ByteArray): ByteArray {
            if (!extended) return neg(0x2C, 0x7F)
            if (p.u(1) == 0x03) { defs.clear(); return byteArrayOf(0x6C, 0x03) }
            defineRequests++
            val did = (p.u(2) shl 8) or p.u(3)
            if (p.u(4) != 0x14 || (p.size - 5) % 5 != 0) return neg(0x2C, 0x13)
            if (did in defs) return neg(0x2C, 0x22)
            val ranges = (5 until p.size step 5).map { i ->
                val a = (p.u(i).toLong() shl 24) or (p.u(i + 1).toLong() shl 16) or (p.u(i + 2).toLong() shl 8) or p.u(i + 3).toLong()
                a to p.u(i + 4)
            }
            if (ranges.size > SubUds.MAX_RANGES_PER_DID || ranges.sumOf { it.second } > SubUds.MAX_BYTES_PER_DID) return neg(0x2C, 0x31)
            for ((a, n) in ranges) {
                if (a < 0xFFF80000L) return neg(0x2C, 0x33)
                if (n > SubUds.MAX_RANGE_BYTES || a + n > 0xFFF9FFFFL) return neg(0x2C, 0x31)
            }
            defs[did] = ranges
            return byteArrayOf(0x6C, 0x02, p[2], p[3])
        }

        fun expected(a: Long, n: Int) = ByteArray(n) { ramAt(a + it) }
    }

    private fun need(key: String, a: Long, n: Int) = SubUds.Need(key, a, n)

    // ---- packing ----

    @Test
    fun nearbyValuesShareARangeAcrossSmallGaps() {
        val p = SubUds.plan(listOf(need("a", 0xFFF8CD54, 2), need("b", 0xFFF8CD58, 1), need("c", 0xFFF8D000, 1)))
        assertEquals(listOf(0xF300), p.dids)
        assertEquals(2, p.ranges[0].size)                   // a+b merged (2-byte gap bridged), c separate
        assertEquals(0xFFF8CD54, p.ranges[0][0].address)
        assertEquals(5, p.ranges[0][0].length)
    }

    @Test
    fun aGapOfThreeBytesStartsANewRange() {
        val p = SubUds.plan(listOf(need("a", 0xFFF80000, 1), need("b", 0xFFF80004, 1)))
        assertEquals(2, p.ranges[0].size)
    }

    @Test
    fun limitsAreRespected() {
        // 150 single bytes 4 apart: 150 ranges -> 15 identifiers of 10.
        val needs = (0 until 150).map { need("v$it", 0xFFF80000L + it * 4, 1) }
        val p = SubUds.plan(needs)
        assertEquals(15, p.dids.size)
        assertTrue(p.ranges.all { it.size <= SubUds.MAX_RANGES_PER_DID })
        assertEquals(0xF30E, p.dids.last())
        // One long run is split at 100 bytes per range.
        val long = SubUds.plan(listOf(need("x", 0xFFF81000, 100), need("y", 0xFFF81064, 50)))
        assertTrue(long.ranges.flatten().all { it.length <= SubUds.MAX_RANGE_BYTES })
    }

    @Test
    fun tooManyValuesIsRefusedClearly() {
        // 250 values too far apart to merge (200 bytes): 250 ranges = 25 identifiers, over the 20 allowed.
        val needs = (0 until 250).map { need("v$it", 0xFFF80000L + it * 200, 1) }
        try { SubUds.plan(needs); fail("should refuse") } catch (e: SubUdsException) { assertTrue(e.message!!.contains("Log fewer")) }
    }

    @Test
    fun defineRequestFormat() {
        val req = SubUds.defineRequest(0xF301, listOf(com.raytunes.protocol.RamRange(0xFFF8CD54, 2)))
        assertArrayEquals(byteArrayOf(0x2C, 0x02, 0xF3.toByte(), 0x01, 0x14, 0xFF.toByte(), 0xF8.toByte(), 0xCD.toByte(), 0x54, 0x02), req)
        assertArrayEquals(byteArrayOf(0x22, 0xF3.toByte(), 0x00, 0xF3.toByte(), 0x01), SubUds.readRequest(listOf(0xF300, 0xF301)))
    }

    // ---- talking to the ECU ----

    @Test
    fun identifiesTheEcu() = runBlocking {
        assertEquals("A629A07407", SubUds.identify(EcuClient(FakeUdsEcu())))
    }

    @Test
    fun readsTheRightBytesForEveryValue() = runBlocking {
        val ecu = FakeUdsEcu()
        val needs = listOf(need("rpm", 0xFFF8CD54, 2), need("ect", 0xFFF8CD65, 1), need("far", 0xFFF9F000, 2)) +
            (0 until 40).map { need("k$it", 0xFFF88000L + it * 8, 1) }
        val got = SubUdsReader(EcuClient(ecu)).read(needs)
        needs.forEach { n -> assertArrayEquals(n.key, ecu.expected(n.address, n.length), got[n.key]) }
    }

    @Test
    fun definesOnceThenOnlyReads() = runBlocking {
        val ecu = FakeUdsEcu()
        val reader = SubUdsReader(EcuClient(ecu))
        val needs = listOf(need("rpm", 0xFFF8CD54, 2))
        repeat(5) { reader.read(needs) }
        assertEquals(1, ecu.defineRequests)
    }

    @Test
    fun recoversWhenTheEcuDropsTheSession() = runBlocking {
        val ecu = FakeUdsEcu()
        val reader = SubUdsReader(EcuClient(ecu))
        val needs = listOf(need("rpm", 0xFFF8CD54, 2))
        reader.read(needs)
        ecu.dropSession()                                   // quiet too long: definitions gone, reads answer 7F 22 31
        assertArrayEquals(ecu.expected(0xFFF8CD54, 2), reader.read(needs)["rpm"])
        assertEquals(2, ecu.defineRequests)
    }

    @Test
    fun anAddressOutsideRamIsReportedByNameAndNotRetriedEverySample() = runBlocking {
        val ecu = FakeUdsEcu()
        val reader = SubUdsReader(EcuClient(ecu))
        val needs = listOf(need("Feedback Knock", 0xFFFA0000, 1))
        repeat(3) {
            try { reader.read(needs); fail("should refuse") } catch (e: SubUdsException) { assertTrue(e.message!!.contains("Feedback Knock")) }
        }
        assertEquals(1, ecu.defineRequests)
    }

    // ---- the bundled definition file ----

    private val asset = File("src/main/assets/DIT_Logger_SUBUDS.xml")

    @Test
    fun theBundledDefinitionLoadsAndEveryFormulaWorks() {
        val defs = asset.inputStream().use(SubUdsDefinitions::parse)
        assertEquals(175, defs.size)                                    // 78 SH7254x + 97 RH850 (2022+)
        defs.forEach { d -> ScalingExpr(d.expr).eval(100.0) }   // throws on anything it can't read
        val ids = defs.flatMap { it.addresses.keys }.toSet()
        assertTrue("ECU IDs: ${ids.size}", ids.size >= 138)
        // Every address is in a RAM window its ECU accepts (overview section 7): SH7254x, or one of the RH850's.
        fun inRam(a: Long, n: Int) = (a >= 0xFFF80000L && a + n <= 0xFFF9FFFFL) ||
            (a >= 0xFEBF0000L && a + n <= 0xFEBFFFFFL) || (a >= 0xFEDF0000L && a + n <= 0xFEDFFFFFL) ||
            (a >= 0xFEEE0000L && a + n <= 0xFEF1FFFFL)
        defs.forEach { d -> d.addresses.values.forEach { (a, n) -> assertTrue("${d.name} %08X".format(a), inRam(a, n)) } }
        // RH850 values never share a parameter with SH7254x ones, and only RH850 values are low byte first.
        defs.forEach { d ->
            val rh = d.addresses.values.map { com.raytunes.params.isRh850Address(it.first) }.toSet()
            assertEquals(d.name, 1, rh.size)
            if (d.littleEndian) assertTrue(d.name, rh.single())
        }
    }

    @Test
    fun a2022EcuGetsItsRh850ValuesDecodedLowByteFirst() {
        val defs = asset.inputStream().use(SubUdsDefinitions::parse)
        val params = SubUdsDefinitions.forEcu(defs, "E52CA07007")
        assertTrue("RH850 values for E52CA07007: ${params.size}", params.size > 50)
        assertTrue(params.all { com.raytunes.params.isRh850Address((it.source as ParamSource.SubUds).address) })
        val maf = params.first { it.name == "Mass Airflow Sensor Voltage" }
        assertEquals(0xFEF06899L, (maf.source as ParamSource.SubUds).address)
        val le = defs.first { it.littleEndian && it.storageType == "uint16" && it.expr == "x*0.25" }
        val p = SubUdsDefinitions.forEcu(defs, le.addresses.keys.first()).first { it.id == "subuds_${le.id}" }
        assertEquals(3000.0, p.decode(byteArrayOf(0xE0.toByte(), 0x2E)), 1e-9)      // 0x2EE0 = 12000, x 0.25
    }

    @Test
    fun parametersForOneEcuDecodeLikeTheDefinitionSays() {
        val defs = asset.inputStream().use(SubUdsDefinitions::parse)
        val id = defs.first { it.name == "Engine Speed" }.addresses.keys.first()
        val params = SubUdsDefinitions.forEcu(defs, id)
        assertTrue(params.size > 40)
        val rpm = params.first { it.name == "Engine Speed" }
        assertTrue(rpm.source is ParamSource.SubUds)
        assertEquals(3000.0, rpm.decode(byteArrayOf(0x2E, 0xE0.toByte())), 1e-9)          // 12000 / 4
        val ect = params.first { it.name == "Coolant Temperature" }
        assertEquals(212.0, ect.decode(byteArrayOf((100 + 40).toByte())), 1e-9)           // 100 C in F
        assertTrue(SubUdsDefinitions.forEcu(defs, "0000000000").isEmpty())
        assertTrue(SubUdsDefinitions.forEcu(defs, null).isEmpty())
    }

    @Test
    fun signedFormulasUseTheRemainderOperator() {
        // ((x+128)%256-128)/2 turns the byte 0xFE (254) into -1.
        assertEquals(-1.0, ScalingExpr("((x+128)%256-128)/2").eval(254.0), 1e-9)
        assertNotNull(ScalingExpr("x%3").eval(7.0))
    }

    @Test
    fun retryAndPlanStatsAreRecordedOnTransientIsoTpFailure() = runBlocking {
        var failOnce = true
        val inner = FakeUdsEcu()
        val flaky = object : EcuLink by inner {
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
                if (payload.u(0) == 0x22 && payload.u(1) == 0xF3 && failOnce) {
                    failOnce = false
                    throw com.raytunes.protocol.IsoTpException("ECU stopped mid-message")
                }
                return inner.request(txId, rxId, payload, timeoutMs)
            }
        }
        val reader = SubUdsReader(EcuClient(flaky))
        val got = reader.read(listOf(need("rpm", 0xFFF8CD54, 2)))
        assertArrayEquals(inner.expected(0xFFF8CD54, 2), got["rpm"])
        assertEquals(1, reader.lastReadRetries)
        assertEquals("ECU stopped mid-message", reader.lastRetryReason)
        assertEquals("1 DID/5B", reader.lastPlanSummary)
    }

    @Test
    fun derivedParamsUseSubUdsInputsWithZeroObdRoundTrips() = runBlocking {
        val inner = FakeUdsEcu("CD29B07087")
        val link = object : EcuLink by inner {
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray = when (payload.u(0)) {
                0x01 -> byteArrayOf(0x41, payload[1], 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
                0x09 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1VA1A60L9812345".toByteArray()
                0xBF -> byteArrayOf(0xFF.toByte(), 0, 0, 0) + "CD29B07087".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                else -> inner.request(txId, rxId, payload, timeoutMs)
            }
        }
        val session = com.raytunes.session.EcuSession(link)
        session.subUdsDefinitions = asset.inputStream().use(SubUdsDefinitions::parse)
        session.connect()
        val avail = session.availableParams()
        val afr = avail.first { it.id == "afr" }
        val trimTotal = avail.first { it.id == "trimTotal" }
        val values = session.sample(listOf(afr, trimTotal))
        assertNotNull(values["afr"])
        assertNotNull(values["trimTotal"])
        val stats = session.lastSampleStats
        assertNotNull(stats)
        assertEquals(0, stats!!.obdPids)
        assertTrue(stats.subUdsParams >= 3)
    }

    @Test
    fun probeFastLoggingReportsUnsupported2AAndMeasuresSingleFrameSpeed() = runBlocking {
        val ecu = FakeUdsEcu()
        val lines = SubUds.probeFastLogging(EcuClient(ecu), ecu, 0xFFF8CD54, 2)
        assertTrue("Expected 0x2A line: $lines", lines.any { it.contains("Probe 0x2A: unsupported") })
        assertTrue("Expected 1-frame line: $lines", lines.any { it.contains("Probe 1-frame SUBUDS (5B):") })
        assertTrue("Probe must clean up dynamic DIDs", ecu.defs.isEmpty())
    }

    @Test
    fun probeFastLoggingUnlocksSecurityFor2AAndStopsCleanly() = runBlocking {
        val inner = FakeUdsEcu()
        var unlockedLevel = 0
        var periodicRunning = false
        var returnedToDefault = false
        var sniffOpen = false
        var sawSniffOn = false
        val baselineFrames = ArrayDeque(listOf(com.raytunes.transport.CanFrame(0x140, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))))
        val pushedFrames = ArrayDeque(
            listOf(
                com.raytunes.transport.CanFrame(0x6A8, byteArrayOf(0x00, 0x12, 0x34, 0, 0, 0, 0, 0)),
                com.raytunes.transport.CanFrame(0x6A8, byteArrayOf(0x00, 0x12, 0x35, 0, 0, 0, 0, 0)),
            ),
        )
        val link = object : EcuLink by inner {
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray = when (payload.u(0)) {
                0x10 -> {
                    if (payload.u(1) == 0x01) { returnedToDefault = true; unlockedLevel = 0; periodicRunning = false }
                    inner.request(txId, rxId, payload, timeoutMs)
                }
                0x2A -> when {
                    unlockedLevel != 1 -> byteArrayOf(0x7F, 0x2A, 0x33)
                    payload.u(1) == 0x03 -> { periodicRunning = true; byteArrayOf(0x6A) }
                    payload.u(1) == 0x04 -> { periodicRunning = false; byteArrayOf(0x6A) }
                    else -> byteArrayOf(0x7F, 0x2A, 0x12)
                }
                else -> inner.request(txId, rxId, payload, timeoutMs)
            }
            override suspend fun setSniffAll(enabled: Boolean) {
                sniffOpen = enabled
                if (enabled) sawSniffOn = true
            }
            override suspend fun receiveSniffedFrame(timeoutMs: Long) = when {
                !sniffOpen -> null
                periodicRunning -> pushedFrames.removeFirstOrNull()
                else -> baselineFrames.removeFirstOrNull()
            }
        }
        val triedLevels = mutableListOf<Int>()
        val lines = SubUds.probeFastLogging(EcuClient(link), link, 0xFFF8CD54, 2) { level ->
            triedLevels += level
            if (level == 1) { unlockedLevel = 1; null } else "NRC 0x12"
        }
        assertEquals(listOf(5, 3, 1), triedLevels)
        assertTrue("Expected 6A + NEW 0x6A8: $lines", lines.any { it.contains("27(L1):OK") && it.contains("2A0300->6A") && it.contains("NEW: 0x6A8:2") })
        assertTrue("Sniff must have been turned on and then restored off", sawSniffOn && !sniffOpen)
        assertTrue("Must stop periodic stream", !periodicRunning)
        assertTrue("Must return to default session after unlock", returnedToDefault)
    }

    @Test
    fun probeFastLoggingStopsImmediatelyOnInvalidKey() = runBlocking {
        val inner = FakeUdsEcu()
        val link = object : EcuLink by inner {
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray =
                if (payload.u(0) == 0x2A) byteArrayOf(0x7F, 0x2A, 0x33) else inner.request(txId, rxId, payload, timeoutMs)
        }
        val triedLevels = mutableListOf<Int>()
        SubUds.probeFastLogging(EcuClient(link), link, 0xFFF8CD54, 2) { level ->
            triedLevels += level
            "SecurityAccess failed while sending the key: the ECU rejected the key"
        }
        assertEquals(listOf(5), triedLevels)
    }

    @Test
    fun transportIoExceptionPropagatesOutOfSampleInsteadOfSpinning() = runBlocking {
        val inner = FakeUdsEcu("CD29B07087")
        var unplugged = false
        val link = object : EcuLink by inner {
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray {
                if (unplugged) throw java.io.IOException("Error writing 15 bytes, rc=-1")
                return when (payload.u(0)) {
                    0x01 -> byteArrayOf(0x41, payload[1], 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
                    0x09 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1VA1A60L9812345".toByteArray()
                    0xBF -> byteArrayOf(0xFF.toByte(), 0, 0, 0) + "CD29B07087".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    else -> inner.request(txId, rxId, payload, timeoutMs)
                }
            }
        }
        val session = com.raytunes.session.EcuSession(link)
        session.subUdsDefinitions = asset.inputStream().use(SubUdsDefinitions::parse)
        session.connect()
        val rpm = session.availableParams().first { it.id == "subuds_J01" }
        session.sample(listOf(rpm))
        unplugged = true
        try {
            session.sample(listOf(rpm))
            fail("Expected IOException to propagate on unplug")
        } catch (_: java.io.IOException) {
            // expected
        }
    }

    @Test
    fun periodicPlanPacksNearbyParamsIntoSingleContiguousSevenByteWindows() {
        // Mirrors the real 2020 WRX (CD29B07087) addresses: RPM + MAF are 4B apart (6B window),
        // Coolant + MAF V + Battery V are within 4B (4B window), distant params get their own PDID.
        val needs = listOf(
            need("dam", 0xFFF81130, 1),
            need("rail", 0xFFF88F34, 2),
            need("coolant", 0xFFF8B452, 1),
            need("mafV", 0xFFF8B454, 1),
            need("volts", 0xFFF8B455, 1),
            need("rpm", 0xFFF8C0F8, 2),
            need("maf", 0xFFF8C0FC, 2),
        )
        val plan = com.raytunes.protocol.SubUdsPeriodicPlan.build(needs)
        // 7 params pack into 4 single-range PDIDs: [dam 1B], [rail 2B], [coolant..volts 4B], [rpm..maf 6B].
        assertEquals(listOf(0xF200, 0xF201, 0xF202, 0xF203), plan.pdids)
        assertTrue("Every PDID must have exactly 1 contiguous RamRange", plan.ranges.all { it.size == 1 })
        assertArrayEquals(intArrayOf(1, 2, 4, 6), plan.dataBytesPerPdid)
        // Verify decoding extracts non-adjacent bytes at exact offsets inside a merged 6B window.
        val rpmMafFrame = byteArrayOf(0x03, 0x10, 0xAC.toByte(), 0x99.toByte(), 0x88.toByte(), 0x01, 0x85.toByte(), 0x00)
        val decoded = plan.decodeAll(arrayOf(null, null, null, rpmMafFrame))
        assertArrayEquals(byteArrayOf(0x10, 0xAC.toByte()), decoded["rpm"])
        assertArrayEquals(byteArrayOf(0x01, 0x85.toByte()), decoded["maf"])
    }

    @Test
    fun periodicReaderStreamsMultiPdidFramesHandlesDropAndStopsCleanly() = runBlocking {
        val inner = FakeUdsEcu()
        var unlocked = false
        var stopped = false
        var returnedDefault = false
        val startedPdids = mutableListOf<Int>()
        val needs = listOf(
            need("a", 0xFFF80000, 2),
            need("b", 0xFFF80004, 2), // shares 6B window with 'a' (gap bridged cleanly)
            need("c", 0xFFF80020, 2), // separate PDID 1
        )
        val plan = com.raytunes.protocol.SubUdsPeriodicPlan.build(needs)
        assertEquals(2, plan.pdids.size)
        fun frameFor(pdidIdx: Int): com.raytunes.transport.CanFrame {
            val out = ByteArray(8)
            out[0] = pdidIdx.toByte()
            val r = plan.ranges[pdidIdx].single()
            inner.expected(r.address, r.length).copyInto(out, 1)
            return com.raytunes.transport.CanFrame(0x771 + pdidIdx, out)
        }
        // Cycle 1: PDID 0 + PDID 1 (complete). Cycle 2: PDID 0 repeated (simulates dropped PDID 1 over BT).
        val stream = ArrayDeque(listOf(frameFor(0), frameFor(1), frameFor(0), frameFor(0)))
        val link = object : EcuLink by inner {
            override val supportsPeriodicStream = true
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray = when (payload.u(0)) {
                0x10 -> {
                    if (payload.u(1) == 0x01) returnedDefault = true
                    inner.request(txId, rxId, payload, timeoutMs)
                }
                0x2A -> when (payload.u(1)) {
                    0x03 -> {
                        if (!unlocked) byteArrayOf(0x7F, 0x2A, 0x33)
                        else if (payload.size != 3) byteArrayOf(0x7F, 0x2A, 0x31) // single PDID per 2A 03
                        else { startedPdids += payload.u(2); byteArrayOf(0x6A) }
                    }
                    0x04 -> { stopped = true; byteArrayOf(0x6A) }
                    else -> byteArrayOf(0x7F, 0x2A, 0x12)
                }
                else -> inner.request(txId, rxId, payload, timeoutMs)
            }
            override suspend fun receivePeriodicFrame(timeoutMs: Long) = stream.removeFirstOrNull()
        }
        val reader = com.raytunes.protocol.SubUdsPeriodicReader(EcuClient(link), link) { unlocked = true }
        val first = reader.read(needs)
        needs.forEach { n -> assertArrayEquals(n.key, inner.expected(n.address, n.length), first[n.key]) }
        assertEquals(listOf(0, 1), startedPdids)

        // Second cycle: PDID 0 arrives twice with PDID 1 dropped -> still emits without stalling.
        val second = reader.read(needs)
        needs.forEach { n -> assertArrayEquals(n.key, inner.expected(n.address, n.length), second[n.key]) }

        stopped = false
        reader.stop()
        assertTrue("stop() must send 2A 04", stopped)
        assertTrue("stop() must return to default session 10 01", returnedDefault)
    }

    @Test
    fun ecuSessionFallsBackToMode22WhenPeriodicRefused() = runBlocking {
        val inner = FakeUdsEcu("CD29B07087")
        val link = object : EcuLink by inner {
            override val supportsPeriodicStream = true
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray = when (payload.u(0)) {
                0x01 -> byteArrayOf(0x41, payload[1], 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
                0x09 -> when (payload.u(1)) {
                    0x02 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1VA1C63L9825173".toByteArray()
                    0x04 -> byteArrayOf(0x49, 0x04, 0x01) + "LF9G002T".toByteArray()
                    else -> byteArrayOf(0x7F, 0x09, 0x12)
                }
                0xBF -> byteArrayOf(0xFF.toByte(), 0, 0, 0) + "CD29B07087".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                0x27 -> byteArrayOf(0x7F, 0x27, 0x22) // refuse SecurityAccess (e.g. conditionsNotCorrect)
                else -> inner.request(txId, rxId, payload, timeoutMs)
            }
        }
        val session = com.raytunes.session.EcuSession(link)
        session.subUdsDefinitions = asset.inputStream().use(SubUdsDefinitions::parse)
        session.connect()
        val rpm = session.availableParams().first { it.id == "subuds_J01" }
        val values = session.sample(listOf(rpm))
        assertNotNull("Must seamlessly fall back to 0x22 polling", values["subuds_J01"])
        assertTrue(session.fastLoggingStatus?.contains("using 0x22 polling") == true)
    }

    @Test
    fun periodicReaderThrowsTransientInterruptedExceptionAfterStreamingStops() = runBlocking {
        val inner = FakeUdsEcu()
        var unlocked = false
        val needs = listOf(need("rpm", 0xFFF8C0F8, 2))
        val frame = com.raytunes.transport.CanFrame(0x771, byteArrayOf(0x00, 0x10, 0xAC.toByte(), 0, 0, 0, 0, 0))
        val queue = ArrayDeque(listOf(frame))
        val link = object : EcuLink by inner {
            override val supportsPeriodicStream = true
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray = when (payload.u(0)) {
                0x2A -> if (payload.u(1) == 0x03 && !unlocked) byteArrayOf(0x7F, 0x2A, 0x33) else byteArrayOf(0x6A)
                else -> inner.request(txId, rxId, payload, timeoutMs)
            }
            override suspend fun receivePeriodicFrame(timeoutMs: Long) = queue.removeFirstOrNull()
        }
        val reader = com.raytunes.protocol.SubUdsPeriodicReader(EcuClient(link), link) { unlocked = true }
        // First read succeeds -> hasStreamed = true.
        assertNotNull(reader.read(needs)["rpm"])
        // Next read sees no frames (simulating background pause) -> throws transient PeriodicStreamInterruptedException.
        try {
            reader.read(needs)
            fail("Expected PeriodicStreamInterruptedException when stream pauses")
        } catch (_: com.raytunes.protocol.PeriodicStreamInterruptedException) {
            // expected
        }
    }

    @Test
    fun hybridPeriodicCapsAtFivePdidsAndReadsOverflowViaMode22() = runBlocking {
        val inner = FakeUdsEcu()
        var unlocked = false
        // 8 distant parameters -> 5 highest-priority go to 0x2A (F200..F204), 3 overflow go to 0x22 (F300).
        val needs = listOf(
            need("subuds_J01", 0xFFF8C0F8, 2), // RPM (fast)
            need("subuds_J08", 0xFFF8B3F5, 1), // Boost (fast)
            need("subuds_L04", 0xFFF8B252, 1), // FBK (fast)
            need("subuds_J04", 0xFFF8B3EB, 1), // Timing (fast)
            need("subuds_J15", 0xFFF8B3E9, 1), // Throttle (shares 3B window with Timing!)
            need("subuds_L09", 0xFFF88F34, 2), // Rail (fast)
            need("subuds_J02", 0xFFF8B452, 1), // Coolant (overflow)
            need("subuds_J14", 0xFFF81130, 1), // DAM (overflow)
            need("subuds_J28", 0xFFF8B418, 1), // LTFT (overflow)
        )
        val plan = com.raytunes.protocol.SubUdsPeriodicPlan.build(needs)
        assertEquals(5, plan.pdids.size)
        assertEquals(3, plan.overflowNeeds.size)
        assertNotNull(plan.overflowPlan)
        assertTrue(plan.ranges.all { it.size == 1 })

        val frames = ArrayDeque(
            plan.pdids.indices.map { idx ->
                val out = ByteArray(8)
                out[0] = idx.toByte()
                val r = plan.ranges[idx].single()
                inner.expected(r.address, r.length).copyInto(out, 1)
                com.raytunes.transport.CanFrame(0x771 + idx, out)
            },
        )
        val link = object : EcuLink by inner {
            override val supportsPeriodicStream = true
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray = when (payload.u(0)) {
                0x2A -> when (payload.u(1)) {
                    0x03 -> if (!unlocked) byteArrayOf(0x7F, 0x2A, 0x33) else if (payload.u(2) >= 5) byteArrayOf(0x7F, 0x2A, 0x22) else byteArrayOf(0x6A)
                    0x04 -> byteArrayOf(0x6A)
                    else -> byteArrayOf(0x7F, 0x2A, 0x12)
                }
                else -> inner.request(txId, rxId, payload, timeoutMs)
            }
            override suspend fun receivePeriodicFrame(timeoutMs: Long) = frames.removeFirstOrNull()
        }
        val reader = com.raytunes.protocol.SubUdsPeriodicReader(EcuClient(link), link) { unlocked = true }
        val got = reader.read(needs)
        // Every single parameter (both the 6 fast 0x2A ones and the 3 overflow 0x22 ones) must decode accurately!
        needs.forEach { n -> assertArrayEquals(n.key, inner.expected(n.address, n.length), got[n.key]) }
        reader.stop()
    }

    @Test
    fun udsOnly2020WrxIdentifiesWithoutSsmTimeouts() = runBlocking {
        val inner = FakeUdsEcu("CD29B07087")
        var ssmInitCalls = 0
        var ssmReadBlockCalls = 0
        val link = object : EcuLink by inner {
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray = when (payload.u(0)) {
                0x01 -> if (payload.size == 2 && payload.u(1) == 0x00) byteArrayOf(0x41, 0x00, 0x18, 0, 0, 0) else byteArrayOf(0x7F, 0x01, 0x12)
                0x09 -> when (payload.u(1)) {
                    0x02 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1VA1C63L9825173".toByteArray(Charsets.US_ASCII)
                    0x04 -> byteArrayOf(0x49, 0x04, 0x01) + "LF9G002T".toByteArray(Charsets.US_ASCII)
                    else -> byteArrayOf(0x7F, 0x09, 0x12)
                }
                0xBF -> { ssmInitCalls++; throw com.raytunes.protocol.IsoTpException("No response from ECU (timeout)") }
                0xA0 -> { ssmReadBlockCalls++; throw com.raytunes.protocol.IsoTpException("No response from ECU (timeout)") }
                else -> inner.request(txId, rxId, payload, timeoutMs)
            }
        }
        val session = com.raytunes.session.EcuSession(link)
        session.subUdsDefinitions = asset.inputStream().use(SubUdsDefinitions::parse)
        val info = session.connect()
        assertEquals("LF9G002T", info.calId)
        assertEquals("CD29B07087", info.udsEcuId)
        assertEquals(null, info.romId)
        assertTrue(info.isSubaruEcu)
        assertTrue(session.canReadRom)
        assertEquals("Should skip SSM 0xBF when UDS 22 F182 answered", 0, ssmInitCalls)
        assertEquals("Should skip SSM 0xA0 when OBD2 09 04 answered", 0, ssmReadBlockCalls)
        assertTrue(session.availableParams().any { it.source is ParamSource.SubUds })
    }

    @Test
    fun udsOnlyEcuWithoutObdCalIdStopsAfterFirstSsmReadTimeout() = runBlocking {
        val inner = FakeUdsEcu("CD29B07087")
        var ssmInitCalls = 0
        var ssmReadBlockCalls = 0
        var lastSsmTimeoutMs = Long.MAX_VALUE
        val link = object : EcuLink by inner {
            override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray = when (payload.u(0)) {
                0x01 -> if (payload.size == 2 && payload.u(1) == 0x00) byteArrayOf(0x41, 0x00, 0x18, 0, 0, 0) else byteArrayOf(0x7F, 0x01, 0x12)
                0x09 -> when (payload.u(1)) {
                    0x02 -> byteArrayOf(0x49, 0x02, 0x01) + "JF1VA1C63L9825173".toByteArray(Charsets.US_ASCII)
                    else -> byteArrayOf(0x7F, 0x09, 0x12)
                }
                0xBF -> { ssmInitCalls++; throw com.raytunes.protocol.IsoTpException("No response from ECU (timeout)") }
                0xA0 -> {
                    ssmReadBlockCalls++
                    lastSsmTimeoutMs = timeoutMs
                    throw com.raytunes.protocol.IsoTpException("No response from ECU (timeout)")
                }
                else -> inner.request(txId, rxId, payload, timeoutMs)
            }
        }
        val session = com.raytunes.session.EcuSession(link)
        val info = session.connect()
        assertEquals("CD29B07087", info.udsEcuId)
        assertEquals(null, info.calId)
        assertTrue(info.isSubaruEcu)
        assertEquals("Should skip SSM 0xBF when UDS 22 F182 answered", 0, ssmInitCalls)
        assertEquals("Should break immediately on first SSM 0xA0 timeout instead of trying all 6 addresses", 1, ssmReadBlockCalls)
        assertTrue("Identify should use shorter SSM timeout (<=500ms), got $lastSsmTimeoutMs", lastSsmTimeoutMs <= 500L)
    }
}
