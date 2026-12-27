package com.raytunes

import com.raytunes.protocol.LaunchControlKind
import com.raytunes.protocol.LaunchRpm
import com.raytunes.protocol.LaunchRpmBrz
import com.raytunes.protocol.LaunchRpmException
import com.raytunes.protocol.LaunchRpmMaps
import com.raytunes.sim.LaunchControlMode
import com.raytunes.sim.SimulatedEcu
import com.raytunes.vehicle.Platform
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [LaunchRpm] (Kind A), [LaunchRpmMaps] (Kind B), [LaunchControlKind.detect],
 * and [SimulatedEcu] against every emulator test case in Section 11.
 */
class LaunchRpmTest {

    @Test
    fun `Kind B matches every 4-map emulator truth-table row on SimulatedEcu`() = runBlocking {
        val ecu = SimulatedEcu(launchMode = LaunchControlMode.PER_MAP, launchMapCount = 4, activeLaunchMap = 1)
        val written = mutableListOf<Int>()
        val req: suspend (ByteArray) -> ByteArray = { r ->
            if ((r[0].toInt() and 0xFF) == 0xB8) {
                written += ((r[1].toInt() and 0xFF) shl 16) or ((r[2].toInt() and 0xFF) shl 8) or (r[3].toInt() and 0xFF)
            }
            ecu.handle(r)
        }
        val lc = LaunchRpmMaps(request = req, pauseMs = {})

        // Auto-detect picks Kind B (never Kind A).
        assertTrue(LaunchControlKind.detect(req, pauseMs = {}) is LaunchControlKind.PerMap)

        // 1. Nothing set, map 1 -> 04 01 50 28 78, ROMs 50 54 58 5C.
        val s1 = lc.read()
        assertTrue(s1.supported)
        assertEquals("04 01 50 28 78", s1.headerHex())
        assertEquals(listOf(4000, 4200, 4400, 4600), (1..4).map { s1.romRpm(it) })
        assertEquals(4000, s1.nowRpm)

        // 2. Driver changes to map 2 -> 04 02 54 28 78.
        ecu.activeLaunchMap = 2
        val s2 = lc.read()
        assertEquals("04 02 54 28 78", s2.headerHex())
        assertEquals(4200, s2.nowRpm)

        // 3. Partial write to map 2 (B8 00 03 42 5A, not yet 43) -> still 4,200.
        ecu.handle(byteArrayOf(0xB8.toByte(), 0x00, 0x03, 0x42, 0x5A))
        val sPartial = lc.read()
        assertEquals("04 02 54 28 78", sPartial.headerHex())
        assertNull(sPartial.phoneRpm(2))
        assertEquals(4200, sPartial.nowRpm)

        // 4. Complete write on map 2 to 4,500 RPM (5A A5) -> 04 02 5A 28 78.
        val sMap2 = lc.set(2, 4500)
        assertEquals("04 02 5A 28 78", sMap2.headerHex())
        assertEquals(4500, sMap2.phoneRpm(2))
        assertEquals(4500, sMap2.nowRpm)

        // 5. Driver changes back to map 1 -> 04 01 50 28 78 (map 1 keeps its own 4,000).
        ecu.activeLaunchMap = 1
        val sBackTo1 = lc.read()
        assertEquals("04 01 50 28 78", sBackTo1.headerHex())
        assertEquals(4000, sBackTo1.nowRpm)
        assertEquals(4500, sBackTo1.phoneRpm(2))

        // 6. Set all 4 maps: 3,000, 3,200, 5,000, 5,500 -> header 04 01 3C 28 78.
        lc.set(1, 3000)
        lc.set(2, 3200)
        lc.set(3, 5000)
        val sAll = lc.set(4, 5500)
        assertEquals("04 01 3C 28 78", sAll.headerHex())
        assertEquals(listOf(3000, 3200, 5000, 5500), (1..4).map { sAll.phoneRpm(it) })

        // 7. Out-of-range bytes written directly to map 2 (27 D8 too low, 79 86 too high) -> ECU falls back to 4,200 (0x54).
        ecu.activeLaunchMap = 2
        ecu.handle(byteArrayOf(0xB8.toByte(), 0x00, 0x03, 0x42, 0x27))
        ecu.handle(byteArrayOf(0xB8.toByte(), 0x00, 0x03, 0x43, 0xD8.toByte()))
        val sLow = lc.read()
        assertEquals(0x54, sLow.now)
        assertNull(sLow.phoneRpm(2))
        assertEquals(4200, sLow.rpm(2))

        ecu.handle(byteArrayOf(0xB8.toByte(), 0x00, 0x03, 0x42, 0x79))
        ecu.handle(byteArrayOf(0xB8.toByte(), 0x00, 0x03, 0x43, 0x86.toByte()))
        val sHigh = lc.read()
        assertEquals(0x54, sHigh.now)
        assertNull(sHigh.phoneRpm(2))

        // 8. Launch control off on map 1 (rom1 = FF), even with 3,000 stored there -> stays off (now = FF).
        ecu.launchMapRom[0] = 0xFF
        ecu.activeLaunchMap = 1
        val sOff = lc.read()
        assertEquals("04 01 FF 28 78", sOff.headerHex())
        assertTrue(sOff.off(1))
        assertNull(sOff.nowRpm)
        assertNull(sOff.rpm(1))

        // 9. Reset all maps -> all phone overrides cleared.
        ecu.launchMapRom[0] = 0x50
        val sReset = lc.resetAll()
        assertEquals(listOf(null, null, null, null), (1..4).map { sReset.phoneRpm(it) })

        // Verify Kind B NEVER wrote to Kind A addresses (00 03 48 or 00 03 49).
        assertTrue("Kind B must only write 00 03 40..47", written.all { it in 0x000340..0x000347 })
    }

    @Test
    fun `Kind A matches every single-number emulator truth-table row and never writes Kind B addresses`() = runBlocking {
        val ecu = SimulatedEcu(launchMode = LaunchControlMode.SINGLE)
        val written = mutableListOf<Int>()
        val req: suspend (ByteArray) -> ByteArray = { r ->
            if ((r[0].toInt() and 0xFF) == 0xB8) {
                written += ((r[1].toInt() and 0xFF) shl 16) or ((r[2].toInt() and 0xFF) shl 8) or (r[3].toInt() and 0xFF)
            }
            ecu.handle(r)
        }
        val lc = LaunchRpm(request = req, pauseMs = {})

        // Auto-detect falls back from Kind B (all FF) to Kind A.
        assertTrue(LaunchControlKind.detect(req, pauseMs = {}) is LaunchControlKind.Single)

        // Nothing written yet -> 00 00 50 50 28 78.
        val initial = lc.read()
        assertTrue(initial.supported)
        assertEquals("00 00 50 50 28 78", initial.rawHex())
        assertEquals(4000, initial.nowRpm)

        // Partial write: 5A written, check still 00 -> still 4,000.
        ecu.handle(byteArrayOf(0xB8.toByte(), 0x00, 0x03, 0x48, 0x5A))
        assertEquals("5A 00 50 50 28 78", lc.read().rawHex())

        // Set 4,500 -> 5A A5 5A 50 28 78.
        assertEquals("5A A5 5A 50 28 78", lc.set(4500).rawHex())

        // Too low (27 D8) -> falls back to 4,000.
        ecu.handle(byteArrayOf(0xB8.toByte(), 0x00, 0x03, 0x48, 0x27))
        ecu.handle(byteArrayOf(0xB8.toByte(), 0x00, 0x03, 0x49, 0xD8.toByte()))
        assertEquals("27 D8 50 50 28 78", lc.read().rawHex())

        // Reset -> 00 00 50 50 28 78.
        assertEquals("00 00 50 50 28 78", lc.set(null).rawHex())

        // Verify Kind A NEVER wrote to Kind B addresses (00 03 40..47).
        assertTrue("Kind A must only write 00 03 48..49", written.all { it == 0x000348 || it == 0x000349 })
    }

    @Test
    fun `Neither mode returns Unsupported with all FF and refuses all writes`() = runBlocking {
        val ecu = SimulatedEcu(launchMode = LaunchControlMode.NONE)
        var writeAttempted = false
        val req: suspend (ByteArray) -> ByteArray = { r ->
            if ((r[0].toInt() and 0xFF) == 0xB8) writeAttempted = true
            ecu.handle(r)
        }

        val detected = LaunchControlKind.detect(req, pauseMs = {})
        assertTrue(detected is LaunchControlKind.Unsupported)
        assertEquals("FF FF FF FF FF FF", (detected as LaunchControlKind.Unsupported).rawHex)

        try {
            LaunchRpm(req, pauseMs = {}).set(4000)
            error("Expected LaunchRpmException")
        } catch (_: LaunchRpmException) {
            // expected
        }
        try {
            LaunchRpmMaps(req, pauseMs = {}).set(1, 4000)
            error("Expected LaunchRpmException")
        } catch (_: LaunchRpmException) {
            // expected
        }
        assertFalse("Must never send 0xB8 when ROM has neither kind", writeAttempted)
    }

    @Test
    fun `2-map Kind B ROM refuses map 3 and out-of-range RPM before writing`() = runBlocking {
        val ecu = SimulatedEcu(launchMode = LaunchControlMode.PER_MAP, launchMapCount = 2)
        val written = mutableListOf<Int>()
        val lc = LaunchRpmMaps(
            request = { r ->
                if ((r[0].toInt() and 0xFF) == 0xB8) {
                    written += ((r[1].toInt() and 0xFF) shl 16) or ((r[2].toInt() and 0xFF) shl 8) or (r[3].toInt() and 0xFF)
                }
                ecu.handle(r)
            },
            pauseMs = {},
        )

        val st = lc.read()
        assertEquals(2, st.maps)
        assertEquals(2, st.each.size)

        // Map 3 must be refused on a 2-map ROM.
        try {
            lc.set(3, 4000)
            error("Expected refusal for map 3 on 2-map ROM")
        } catch (_: LaunchRpmException) {
            // expected
        }
        // Out of range RPM must be refused.
        for (bad in listOf(1950, 6050)) {
            try {
                lc.set(1, bad)
                error("Expected refusal for $bad RPM")
            } catch (_: LaunchRpmException) {
                // expected
            }
        }
        assertTrue("Must not write on invalid map or out-of-range RPM", written.isEmpty())
    }

    @Test
    fun `Kind C BRZ matches every Section 10 emulator truth-table row and alternate KEPT addresses`() = runBlocking {
        val ecu = SimulatedEcu(
            launchMode = LaunchControlMode.BRZ_PER_MAP,
            launchMapCount = 4,
            activeLaunchMap = 1,
            brzKeptAddr = 0xFFF81D70L,
            brzEngineRunning = true,
            brzStartsOnLastMap = true,
        )
        val sidsSent = mutableSetOf<Int>()
        val writtenAddrs = mutableListOf<Long>()
        val req: suspend (ByteArray) -> ByteArray = { r ->
            val sid = r[0].toInt() and 0xFF
            sidsSent += sid
            if (sid == 0x3D) {
                writtenAddrs += ((r[2].toLong() and 0xFF) shl 24) or
                    ((r[3].toLong() and 0xFF) shl 16) or
                    ((r[4].toLong() and 0xFF) shl 8) or
                    (r[5].toLong() and 0xFF)
            }
            ecu.handle(r)
        }
        val lc = LaunchRpmBrz(request = req, pauseMs = {})

        // Auto-detect on BRZ_GEN1 / ZA1* picks Kind C ONLY and NEVER sends 0xA8 or 0xB8.
        val detected = LaunchControlKind.detect(req, pauseMs = {}, platform = Platform.BRZ_GEN1, calId = "ZA1JV00C")
        assertTrue(detected is LaunchControlKind.BrzPerMap)
        assertFalse("BRZ must never receive 0xA8", 0xA8 in sidsSent)
        assertFalse("BRZ must never receive 0xB8", 0xB8 in sidsSent)

        // 1. Nothing set, map 1 -> 4,000 RPM, ROMs 4000/4200/4400/4600, startsOnLastMap = true.
        val f1 = lc.read()!!
        assertEquals(0xFFF81D70L, f1.kept)
        assertTrue(f1.startsOnLastMap)
        assertEquals(1, f1.state.map)
        assertEquals(4000, f1.state.nowRpm)
        assertEquals(listOf(4000, 4200, 4400, 4600), (1..4).map { f1.state.romRpm(it) })

        // 2. Driver switches to map 2 -> 4,200 RPM.
        ecu.activeLaunchMap = 2
        val f2 = lc.read()!!
        assertEquals(2, f2.state.map)
        assertEquals(4200, f2.state.nowRpm)

        // 3. Set map 2 to 4,500 RPM (writes FFF81D76 len 2 = 5A A5) -> 4,500 on map 2.
        val fSet2 = lc.set(2, 4500)
        assertEquals(4500, fSet2.state.phoneRpm(2))
        assertEquals(4500, fSet2.state.nowRpm)
        assertEquals(0xFFF81D76L, writtenAddrs.last())

        // 4. Switch back to map 1 -> 4,000, map 2 keeps 4,500.
        ecu.activeLaunchMap = 1
        val fBack1 = lc.read()!!
        assertEquals(4000, fBack1.state.nowRpm)
        assertEquals(4500, fBack1.state.phoneRpm(2))

        // 5. Set all 4 maps: 3,000, 3,200, 5,000, 5,500.
        lc.set(1, 3000)
        lc.set(2, 3200)
        lc.set(3, 5000)
        val fAll = lc.set(4, 5500)
        assertEquals(listOf(3000, 3200, 5000, 5500), (1..4).map { fAll.state.phoneRpm(it) })
        assertEquals(3000, fAll.state.nowRpm)

        // 6. Direct out-of-range (27 D8, 79 86) and wrong check (46 01) on map 2 -> ECU falls back to 4,200.
        ecu.activeLaunchMap = 2
        for ((v, c) in listOf(0x27 to 0xD8, 0x79 to 0x86, 0x46 to 0x01)) {
            ecu.handle(byteArrayOf(0x3D, 0x14, 0xFF.toByte(), 0xF8.toByte(), 0x1D, 0x76, 0x02, v.toByte(), c.toByte()))
            val r = lc.read()!!
            assertNull(r.state.phoneRpm(2))
            assertEquals(4200, r.state.nowRpm)
        }

        // 7. Engine off -> now = 0, map = 0; phone values stay.
        ecu.brzEngineRunning = false
        val fOff = lc.read()!!
        assertEquals(0, fOff.state.map)
        assertEquals(0, fOff.state.now)
        assertEquals(3000, fOff.state.phoneRpm(1))
        ecu.brzEngineRunning = true

        // 8. 8,000 RPM (>= 0x9500) in ROM on map 1 -> off even with 3,000 stored there.
        ecu.brzMapRomRaw[0] = 0xA000 // 8,000 * 5.12
        ecu.activeLaunchMap = 1
        val fMapOff = lc.read()!!
        assertTrue(fMapOff.state.off(1))
        assertNull(fMapOff.state.nowRpm)
        assertNull(fMapOff.state.rpm(1))
        ecu.brzMapRomRaw[0] = 0x5000

        // 9. Attempt to write ECU's own mark at FFF81D7C -> refused (7F 3D 33).
        val markRefusal = ecu.handle(byteArrayOf(0x3D, 0x14, 0xFF.toByte(), 0xF8.toByte(), 0x1D, 0x7C, 0x01, 0x00))
        assertEquals(0x7F, markRefusal[0].toInt() and 0xFF)
        assertEquals(0x3D, markRefusal[1].toInt() and 0xFF)
        assertEquals(0x33, markRefusal[2].toInt() and 0xFF)

        // 10. Reset all maps -> all phone overrides cleared.
        val fReset = lc.resetAll()
        assertEquals(listOf(null, null, null, null), (1..4).map { fReset.state.phoneRpm(it) })

        // Every write sent by LaunchRpmBrz was strictly inside KEPT + 4..KEPT + 10.
        assertTrue(writtenAddrs.all { it in 0xFFF81D74L..0xFFF81D7AL })

        // 11. Alternate KEPT addresses (2015-2017: FFF820B0, 2013-2014: FFF81EB0) work identically.
        for (altKept in listOf(0xFFF820B0L, 0xFFF81EB0L)) {
            val altEcu = SimulatedEcu(launchMode = LaunchControlMode.BRZ_PER_MAP, brzKeptAddr = altKept, brzStartsOnLastMap = false)
            val altLc = LaunchRpmBrz(request = { altEcu.handle(it) }, pauseMs = {})
            val res = altLc.set(1, 3500)
            assertEquals(altKept, res.kept)
            assertFalse(res.startsOnLastMap)
            assertEquals(3500, res.state.phoneRpm(1))
        }
    }

    @Test
    fun `Kind C BRZ without option (locked or unlocked) returns null and never writes, and WRX never gets 23 or 3D`() = runBlocking {
        // Locked BRZ without option (7F 23 33) AND unlocked BRZ without option (all FF at 000E5700).
        for (unlocked in listOf(false, true)) {
            val brzNoOpt = SimulatedEcu(launchMode = LaunchControlMode.BRZ_NONE, brzUnlockedWithoutOption = unlocked)
            var wrote = false
            val req: suspend (ByteArray) -> ByteArray = { r ->
                if ((r[0].toInt() and 0xFF) == 0x3D) wrote = true
                brzNoOpt.handle(r)
            }
            val detected = LaunchControlKind.detect(req, pauseMs = {}, platform = Platform.BRZ_GEN1, calId = "ZA1JB01C")
            assertTrue(detected is LaunchControlKind.Unsupported)
            try {
                LaunchRpmBrz(req, pauseMs = {}).set(1, 4000)
                error("Expected LaunchRpmException")
            } catch (_: LaunchRpmException) {
                // expected
            }
            assertFalse("Must never write 0x3D on BRZ without option (unlocked=$unlocked)", wrote)
        }

        // WRX must NEVER receive 0x23 or 0x3D from LaunchControlKind.detect.
        val wrxEcu = SimulatedEcu(launchMode = LaunchControlMode.PER_MAP)
        val wrxSids = mutableSetOf<Int>()
        LaunchControlKind.detect(
            request = { r -> wrxSids += (r[0].toInt() and 0xFF); wrxEcu.handle(r) },
            pauseMs = {},
            platform = Platform.WRX_VA_LATE,
            calId = "LF9G002T",
        )
        assertFalse("WRX must never receive 0x23", 0x23 in wrxSids)
        assertFalse("WRX must never receive 0x3D", 0x3D in wrxSids)
    }
}
