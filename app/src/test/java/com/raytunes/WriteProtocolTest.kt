package com.raytunes

import com.raytunes.protocol.EcuClient
import com.raytunes.protocol.FlashException
import com.raytunes.protocol.UdsFlash
import com.raytunes.rom.FlashRegion
import com.raytunes.rom.RomFiles
import com.raytunes.rom.RomLayouts
import com.raytunes.rom.SUBARU_SH72543_ID_BYTES
import com.raytunes.rom.SUBARU_SH72543_ID_PLAINTEXT
import com.raytunes.rom.Ssm4Cipher
import com.raytunes.session.SubaruEcuFlasher
import com.raytunes.transport.EcuLink
import com.raytunes.transport.u
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/** The fixes taken from the capture notes: identity bytes, 0xF6 acks, keep-alive, A1 layout, 2.5 MB files. */
class WriteProtocolTest {

    /** A link whose answers come from [handler]; records unanswered sends. */
    private class ScriptLink(val handler: suspend (ByteArray) -> ByteArray) : EcuLink {
        override val displayName = "script"
        override val wired = true
        override val canWriteTunes = true
        override var trafficListener: ((String) -> Unit)? = null
        val unanswered = mutableListOf<ByteArray>()
        override suspend fun open() {}
        override suspend fun close() {}
        override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long) = ByteArray(0)
        override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long) = handler(payload)
        override suspend fun sendUnacknowledged(txId: Int, rxId: Int, payload: ByteArray) { unanswered += payload }
    }

    // ---- ECU identity: the flash holds 55 55 FF FF, F1 35 FA 11 is its encrypted form ----

    private fun memoryAt6000(head: ByteArray) = ScriptLink { req ->
        // SSM block read (0xA0): serve 4 bytes at 0x6000, refuse everything else.
        val addr = (req.u(2) shl 16) or (req.u(3) shl 8) or req.u(4)
        if (req.u(0) == 0xA0 && addr == 0x6000) byteArrayOf(0xE0.toByte()) + head else byteArrayOf(0x7F, 0xA0.toByte(), 0x31)
    }

    @Test
    fun encryptedFormOfTheIdentityBytesIsTheDocumentedConstant() {
        val enc = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY).encrypt(SUBARU_SH72543_ID_PLAINTEXT, 0)
        assertArrayEquals(SUBARU_SH72543_ID_BYTES, enc)
    }

    @Test
    fun aRealEcuReturnsPlaintextAtOffset6000AndIsAccepted() = runBlocking {
        assertTrue(SubaruEcuFlasher.confirmEcuIdentity(EcuClient(memoryAt6000(SUBARU_SH72543_ID_PLAINTEXT))))
    }

    @Test
    fun theEncryptedFormIsAlsoAccepted() = runBlocking {
        assertTrue(SubaruEcuFlasher.confirmEcuIdentity(EcuClient(memoryAt6000(SUBARU_SH72543_ID_BYTES))))
    }

    @Test
    fun anythingElseIsRefused() = runBlocking {
        assertFalse(SubaruEcuFlasher.confirmEcuIdentity(EcuClient(memoryAt6000(byteArrayOf(0x00, 0x00, 0x00, 0x00)))))
        assertFalse(SubaruEcuFlasher.confirmEcuIdentity(EcuClient(memoryAt6000(byteArrayOf(0x55, 0x55, 0x00, 0xFF.toByte())))))
    }

    // ---- block writes must be acknowledged with F6 ----

    private fun blockWith(answer: ByteArray) = runBlocking {
        UdsFlash.subaruTransferRequest(EcuClient(ScriptLink { answer }), 0xFFF8A000.toInt(), ByteArray(16))
    }

    @Test
    fun aBlockAcknowledgedWithF6IsAccepted() {
        assertArrayEquals(byteArrayOf(0xF6.toByte(), 0x00), blockWith(byteArrayOf(0xF6.toByte(), 0x00)))
    }

    @Test
    fun aBlockWithAnyOtherAnswerStopsTheWrite() {
        for (bad in listOf(byteArrayOf(), byteArrayOf(0x00), byteArrayOf(0x77), byteArrayOf(0x7F, 0xB6.toByte(), 0x22))) {
            try {
                blockWith(bad)
                fail("Answer ${bad.joinToString { "%02X".format(it) }} must not count as written")
            } catch (e: FlashException) {
                // expected
            }
        }
    }

    // ---- keep-alive during the erase ----

    @Test
    fun aKeepAliveGoesOutWhileALongRequestWaits() = runBlocking {
        val link = ScriptLink { delay(450); byteArrayOf(0x71, 0x01, 0xFF.toByte(), 0x00) }
        val answer = EcuClient(link).request(byteArrayOf(0x31, 0x01, 0xFF.toByte(), 0x00), 5000, keepAliveMs = 100)
        assertEquals(0x71, answer.u(0))
        assertTrue("keep-alives sent: ${link.unanswered.size}", link.unanswered.size >= 3)
        link.unanswered.forEach { assertArrayEquals(byteArrayOf(0x3E, 0x80.toByte()), it) }
    }

    @Test
    fun noKeepAliveUnlessAskedFor() = runBlocking {
        val link = ScriptLink { delay(250); byteArrayOf(0x50, 0x01) }
        EcuClient(link).request(byteArrayOf(0x10, 0x01), 5000)
        assertTrue(link.unanswered.isEmpty())
    }

    @Test
    fun theKeepAliveStopsWhenTheAnswerArrives() = runBlocking {
        val link = ScriptLink { delay(250); byteArrayOf(0x50, 0x01) }
        EcuClient(link).request(byteArrayOf(0x10, 0x01), 5000, keepAliveMs = 100)
        val atAnswer = link.unanswered.size
        delay(400)
        assertEquals(atAnswer, link.unanswered.size)
    }

    // ---- A1 flash layout reply ----

    @Test
    fun parsesTheFlashLayoutReply() {
        fun be32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        val reply = byteArrayOf(0xE1.toByte(), 0x01, 0x44) +
            byteArrayOf(0xFF.toByte(), 0x00, 0x03) + be32(0xFFF84000L) + be32(0xFFF89FFFL) + be32(0x6000) +
            byteArrayOf(0x00, 0x00, 0xFD.toByte()) + be32(0xFFF8A000L) + be32(0x00183FFFL) + be32(0x1FA000)
        val regions = UdsFlash.parseFlashInformation(reply)!!
        assertEquals(2, regions.size)
        assertEquals(0xFF, regions[0].id)
        assertEquals(0xFFF84000L, regions[0].start)
        assertEquals(0x00, regions[1].id)
        assertEquals(0x1FA000L, regions[1].size)
    }

    @Test
    fun aRefusedOrWrongFlashLayoutReplyParsesToNull() {
        assertNull(UdsFlash.parseFlashInformation(byteArrayOf(0x7F, 0xA1.toByte(), 0x11)))
        assertNull(UdsFlash.parseFlashInformation(byteArrayOf()))
        assertEquals(0, UdsFlash.parseFlashInformation(byteArrayOf(0xE1.toByte(), 0x00, 0x00))!!.size)
    }

    // ---- ROM files: full or code-only, plain or encrypted ----

    private val layout25 = RomLayouts.FA20DIT_HITACHI_2_5MB
    private val layout2 = RomLayouts.FA20DIT_HITACHI_2MB

    private fun fullRom(size: Int, seed: Int, calId: String = "LF9G100T"): ByteArray {
        val rom = Random(seed).nextBytes(size)
        fun word(at: Int, v: Int) { rom[at] = (v shr 8).toByte(); rom[at + 1] = v.toByte() }
        word(0x6000, 0x5555); word(0x6002, 0xFFFF)
        word(size - 0x20, 0x5AA5); word(size - 0x1E, 0x5AA5); word(size - 0x0E, 0xAAAA)
        if (size == 0x200000) { word(0x6C, 0x5555); word(0x6010, 0x5555) }
        calId.toByteArray(Charsets.US_ASCII).copyInto(rom, 0x20000)
        for (i in 0x20000 + calId.length until 0x20010) rom[i] = 0
        (if (size == 0x200000) layout2 else layout25).checksum.fix(rom)
        return rom
    }

    @Test
    fun calibrationIdsWithALowercaseRevisionLetterAreStillRecognised() {
        // Real subaru-dit-defs calibrations like these use a lowercase letter, usually the last
        // character — the regex used to require every character to be uppercase/digit, so a real
        // ROM with one of these would come back "calibration not recognised" even though RayTuned
        // has definitions for it.
        for (calId in listOf("LF9D050h", "LF9D012h", "LF9D030g", "LF78002j")) {
            val rom = fullRom(0x200000, 20, calId)
            assertEquals(calId, layout2.calId(rom))
        }
        val rom25 = fullRom(0x280000, 21, "LF9D200d")
        assertEquals("LF9D200d", layout25.calId(rom25))
    }

    @Test
    fun the25MbLayoutAcceptsItsOwnFixedRomAndRejectsATamperedOne() {
        val rom = fullRom(0x280000, 1)
        assertTrue(layout25.checksum.isValid(rom))
        assertEquals("LF9G100T", layout25.calId(rom))
        val tampered = rom.copyOf().also { it[0x100000] = (it[0x100000] + 1).toByte() }
        assertFalse(layout25.checksum.isValid(tampered))
        layout25.checksum.fix(tampered)
        assertTrue(layout25.checksum.isValid(tampered))
    }

    @Test
    fun aCodeOnlyPlaintextFileBecomesAFullImage() {
        val full = fullRom(0x280000, 2)
        val code = full.copyOfRange(0x6000, full.size)
        assertEquals(FlashRegion.ROM_CODE_2_5MB.size, code.size)
        val img = RomFiles.forWrite(code)!!
        assertTrue(img.codeOnly)
        assertEquals(FlashRegion.ROM_CODE_2_5MB, img.region)
        assertSame(layout25, img.layout)
        assertArrayEquals(code, RomFiles.codeOf(img.full))
        assertTrue(img.layout.checksum.isValid(img.full))
        assertTrue("boot area of a code-only file is filler", img.full.take(0x6000).all { it == 0xFF.toByte() })
    }

    @Test
    fun anotherToolsEncryptedFileIsRefusedNotDecrypted() {
        val full = fullRom(0x280000, 3)
        val code = full.copyOfRange(0x6000, full.size)
        val encrypted = Ssm4Cipher(Ssm4Cipher.SuperhA.ENCRYPT_KEY).encrypt(code, 0)   // as another tool saves it
        assertArrayEquals(SUBUDS_ENC_HEAD, encrypted.copyOf(4))
        assertTrue(RomFiles.isOtherToolsEncryptedFile(encrypted))
        assertNull(RomFiles.forWrite(encrypted))
        assertTrue("viewing leaves it untouched", RomFiles.forViewing(encrypted) === encrypted)
        assertFalse(RomFiles.isOtherToolsEncryptedFile(code))                         // its plaintext is fine
    }

    @Test
    fun aFullImageIsKeptAsIsAndA2MbOneStillWorks() {
        val full25 = fullRom(0x280000, 4)
        val a = RomFiles.forWrite(full25)!!
        assertFalse(a.codeOnly)
        assertArrayEquals(full25, a.full)
        val full2 = fullRom(0x200000, 5)
        val b = RomFiles.forWrite(full2)!!
        assertSame(layout2, b.layout)
        assertEquals(FlashRegion.ROM_CODE_2MB, b.region)
        assertArrayEquals(full2, b.full)
    }

    @Test
    fun filesOfTheWrongSizeOrWithoutACalIdAreNotWritable() {
        assertNull(RomFiles.forWrite(ByteArray(0x279FFC)))      // wrx2020.bin: a bad decode, 4 bytes short
        assertNull(RomFiles.forWrite(ByteArray(0x300000)))
        assertNull(RomFiles.forWrite(ByteArray(0x27A000)))      // right size, but no calibration ID anywhere
    }

    private fun assertSame(expected: Any, actual: Any) = org.junit.Assert.assertSame(expected, actual)

    private val SUBUDS_ENC_HEAD = SUBARU_SH72543_ID_BYTES
}
