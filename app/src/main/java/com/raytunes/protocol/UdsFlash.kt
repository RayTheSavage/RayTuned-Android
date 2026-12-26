package com.raytunes.protocol

import com.raytunes.transport.toHex
import com.raytunes.transport.u

/** Thrown when a flashing step (session control, download, transfer, exit) is refused. */
class FlashException(message: String, val nrc: Int? = null) : Exception(message)

/**
 * The plain UDS services (ISO 14229-1) a bootloader reflash needs, once SecurityAccess (0x27,
 * see [SecurityAccess]) has unlocked the ECU: switch to the programming session, open a transfer,
 * send the data a block at a time, close the transfer. Nothing here is Subaru-specific — the
 * per-ECU pieces (which level to unlock, whether/how blocks are encrypted) live in
 * [com.raytunes.session.EngineFlasher] and [com.raytunes.rom.FlashBlockCipher].
 */
object UdsFlash {
    private const val SID_SESSION_CONTROL = 0x10
    private const val SID_ROUTINE_CONTROL = 0x31
    private const val SID_REQUEST_DOWNLOAD = 0x34
    private const val SID_TRANSFER_DATA = 0x36
    private const val SID_TESTER_PRESENT = 0x3E
    private const val SID_SUBARU_TRANSFER_REQUEST = 0xB6
    private const val SID_FLASH_INFORMATION = 0xA1
    private const val SID_READ_MEMORY = 0x23
    private const val SID_TRANSFER_EXIT = 0x37
    private const val SID_ECU_RESET = 0x11
    private const val NEGATIVE_RESPONSE = 0x7F

    const val DEFAULT_SESSION = 0x01
    const val PROGRAMMING_SESSION = 0x02
    const val EXTENDED_SESSION = 0x03

    const val ROUTINE_START = 0x01
    const val ROUTINE_STOP = 0x02
    const val ROUTINE_REQUEST_RESULTS = 0x03

    /** DiagnosticSessionControl (0x10): switches the ECU into [session] (e.g. [PROGRAMMING_SESSION]). */
    suspend fun sessionControl(ecu: EcuClient, session: Int) {
        val resp = ecu.request(byteArrayOf(SID_SESSION_CONTROL.toByte(), session.toByte()), 3000)
        checkPositive(resp, SID_SESSION_CONTROL, "switching diagnostic session")
    }

    /**
     * RequestDownload (0x34): tells the ECU a block of [length] bytes is coming for [address],
     * encoded with [dataFormatIdentifier] (0x00 = none; Subaru's bootloaders use 0x04 for their
     * per-block cipher — see [com.raytunes.rom.FlashBlockCipher]). Returns the max bytes per
     * TransferData the ECU will accept, read back from its response.
     *
     * [addressBytes]/[lengthBytes] set addressAndLengthFormatIdentifier's two nibbles. Default is
     * 3-byte (24-bit) addressing, matching the 2 MB/2.5 MB ROM-file-relative addresses this app
     * already uses for SSM reads. The real Subaru bootloader (see [com.raytunes.session.SubaruEcuFlasher])
     * addresses its flash with full 32-bit absolute addresses and needs 4/4 instead — see
     * read_write.txt.
     */
    suspend fun requestDownload(
        ecu: EcuClient,
        address: Int,
        length: Int,
        dataFormatIdentifier: Int = 0x00,
        addressBytes: Int = 3,
        lengthBytes: Int = 3,
    ): Int {
        val addrBytes = ByteArray(addressBytes) { (address shr (8 * (addressBytes - 1 - it))).toByte() }
        val lenBytes = ByteArray(lengthBytes) { (length shr (8 * (lengthBytes - 1 - it))).toByte() }
        val req = byteArrayOf(
            SID_REQUEST_DOWNLOAD.toByte(),
            dataFormatIdentifier.toByte(),
            ((lengthBytes shl 4) or addressBytes).toByte(),
            *addrBytes,
            *lenBytes,
        )
        val resp = ecu.request(req, 3000)
        checkPositive(resp, SID_REQUEST_DOWNLOAD, "requesting the download")
        require(resp.size >= 2) { "Short answer to RequestDownload: ${resp.toHex()}" }
        val lengthFormatId = resp.u(1)
        val sizeBytes = (lengthFormatId shr 4) and 0xF
        require(resp.size >= 2 + sizeBytes) { "Short maxNumberOfBlockLength in RequestDownload answer: ${resp.toHex()}" }
        var max = 0
        for (i in 0 until sizeBytes) max = (max shl 8) or resp.u(2 + i)
        return max
    }

    /**
     * TransferData (0x36): sends one block. [blockSequenceCounter] starts at 1 and wraps
     * 0xFF -> 0x00 per ISO 14229-1; the ECU echoes it back and this checks that it matches.
     */
    suspend fun transferData(ecu: EcuClient, blockSequenceCounter: Int, data: ByteArray, timeoutMs: Long = 5000) {
        val resp = ecu.request(byteArrayOf(SID_TRANSFER_DATA.toByte(), blockSequenceCounter.toByte(), *data), timeoutMs)
        checkPositive(resp, SID_TRANSFER_DATA, "transferring a block")
        require(resp.size >= 2 && resp.u(1) == blockSequenceCounter) {
            "Block counter mismatch: sent $blockSequenceCounter, ECU echoed ${if (resp.size >= 2) resp.u(1) else -1}"
        }
    }

    /**
     * SubaruTransferRequest (0xB6): the real Subaru bootloader's block-write command, used
     * INSTEAD OF standard TransferData (0x36) — see [com.raytunes.session.SubaruEcuFlasher] and
     * read_write.txt. No block sequence counter; instead the low 24 bits of the absolute flash
     * [address] go in the request, followed by the (already-encrypted, if the region needs it)
     * block [data].
     *
     * The positive answer is 0xF6 (0xB6 + 0x40) followed by acknowledge bytes (canbus_comunication.txt
     * step 10). Anything else — a refusal, an empty or a wrong answer — means the block can't be
     * counted as written, so it stops the write.
     */
    suspend fun subaruTransferRequest(ecu: EcuClient, address: Int, data: ByteArray, timeoutMs: Long = 5000): ByteArray {
        val req = byteArrayOf(
            SID_SUBARU_TRANSFER_REQUEST.toByte(),
            (address shr 16).toByte(), (address shr 8).toByte(), address.toByte(),
            *data,
        )
        val resp = ecu.request(req, timeoutMs)
        if (resp.isNotEmpty() && resp.u(0) == NEGATIVE_RESPONSE) {
            val nrc = if (resp.size >= 3) resp.u(2) else null
            throw FlashException("ECU refused a block at 0x%08X: NRC 0x%02X (%s)".format(address, nrc ?: -1, resp.toHex()), nrc = nrc)
        }
        if (resp.isEmpty() || resp.u(0) != SID_SUBARU_TRANSFER_REQUEST + 0x40) {
            throw FlashException("Unexpected answer to the block at 0x%08X (expected F6): %s".format(address, if (resp.isEmpty()) "nothing" else resp.toHex()))
        }
        return resp
    }

    /**
     * ReadMemoryByAddress (0x23): reads [length] bytes from [address], plaintext (no SecurityAccess-level
     * cipher on the way back — only writes are encrypted). [addressBytes]/[lengthBytes] set
     * addressAndLengthFormatIdentifier the same way [requestDownload] does. Used for the 2022+ (RH850)
     * ROM read, which has no SSM equivalent (see [com.raytunes.session.Rh850Flasher]).
     */
    suspend fun readMemoryByAddress(
        ecu: EcuClient,
        address: Int,
        length: Int,
        addressBytes: Int = 4,
        lengthBytes: Int = 1,
        timeoutMs: Long = 2000,
    ): ByteArray {
        val addrBytes = ByteArray(addressBytes) { (address shr (8 * (addressBytes - 1 - it))).toByte() }
        val lenBytes = ByteArray(lengthBytes) { (length shr (8 * (lengthBytes - 1 - it))).toByte() }
        val req = byteArrayOf(SID_READ_MEMORY.toByte(), ((lengthBytes shl 4) or addressBytes).toByte(), *addrBytes, *lenBytes)
        val resp = ecu.request(req, timeoutMs)
        checkPositive(resp, SID_READ_MEMORY, "reading memory at 0x%08X".format(address))
        require(resp.size >= 1 + length) { "Short answer reading 0x%08X: got ${resp.size - 1} of $length bytes".format(address) }
        return resp.copyOfRange(1, 1 + length)
    }

    /** One entry of the ECU's answer to [flashInformation]. [field], [start], [end], [size] are as the ECU reported them. */
    class FlashRegionInfo(val id: Int, val field: Int, val start: Long, val end: Long, val size: Long) {
        override fun toString() = "region 0x%02X: 0x%08X..0x%08X, size field 0x%X".format(id, start, end, size)
    }

    /**
     * Asks the ECU for its flash layout (0xA1, a flash-information request in the original tool,
     * sent before the erase). Null if the ECU refuses or answers something unparseable. The reply is
     * E1, one info byte, one nibble byte, then 15-byte entries: region id, 2-byte field, start, end,
     * size (all 32-bit big-endian). What the fields mean exactly isn't confirmed (canbus_comunication.txt
     * step 6), so callers should compare loosely and log the raw reply.
     */
    suspend fun flashInformation(ecu: EcuClient): Pair<ByteArray, List<FlashRegionInfo>>? {
        val resp = ecu.request(byteArrayOf(SID_FLASH_INFORMATION.toByte()), 3000)
        val regions = parseFlashInformation(resp) ?: return null
        return resp to regions
    }

    fun parseFlashInformation(resp: ByteArray): List<FlashRegionInfo>? {
        if (resp.size < 3 || resp.u(0) != SID_FLASH_INFORMATION + 0x40) return null
        fun be32(at: Int): Long = ((resp.u(at).toLong() shl 24) or (resp.u(at + 1).toLong() shl 16) or (resp.u(at + 2).toLong() shl 8) or resp.u(at + 3).toLong())
        val out = mutableListOf<FlashRegionInfo>()
        var i = 3
        while (i + 15 <= resp.size) {
            out += FlashRegionInfo(
                id = resp.u(i), field = (resp.u(i + 1) shl 8) or resp.u(i + 2),
                start = be32(i + 3), end = be32(i + 7), size = be32(i + 11),
            )
            i += 15
        }
        return out
    }

    /**
     * RoutineControl (0x31): starts/stops/polls a routine, identified by [routineId]. Used before
     * flashing to erase (routine 0xFF00 — "community-confirmed" per read_write.txt, NOT confirmed
     * from the source material itself: the tool's own erase-parameter-building logic was too
     * obfuscated to read). [params] are whatever extra bytes the routine needs (none confirmed for
     * the erase routine — may need a region ID or address range; unverified against real
     * hardware). An erase can take 5-30 seconds; pass a long enough [timeoutMs] — EcuClient
     * already handles the ECU's "busy, answer coming" (0x7F 31 78) responses while it waits, and
     * sends the TesterPresent keep-alive (3E 80) every [keepAliveMs] meanwhile, like the original
     * tool does (canbus_comunication.txt step 8). 0 turns the keep-alive off.
     */
    suspend fun routineControl(
        ecu: EcuClient, subFunction: Int, routineId: Int, params: ByteArray = ByteArray(0),
        timeoutMs: Long = 35000, keepAliveMs: Long = 2000,
    ): ByteArray {
        val req = byteArrayOf(SID_ROUTINE_CONTROL.toByte(), subFunction.toByte(), (routineId shr 8).toByte(), routineId.toByte(), *params)
        val resp = ecu.request(req, timeoutMs, keepAliveMs)
        checkPositive(resp, SID_ROUTINE_CONTROL, "running routine 0x%04X".format(routineId))
        return resp
    }

    /**
     * TesterPresent (0x3E 0x00), answered. The erase's keep-alive doesn't use this: it's sent by
     * [EcuClient.request] as the unanswered 3E 80 while the erase answer is awaited.
     */
    suspend fun testerPresent(ecu: EcuClient) {
        val resp = ecu.request(byteArrayOf(SID_TESTER_PRESENT.toByte(), 0x00), 2000)
        checkPositive(resp, SID_TESTER_PRESENT, "sending a keep-alive")
    }

    /** RequestTransferExit (0x37): closes the transfer. */
    suspend fun requestTransferExit(ecu: EcuClient) {
        val resp = ecu.request(byteArrayOf(SID_TRANSFER_EXIT.toByte()), 5000)
        checkPositive(resp, SID_TRANSFER_EXIT, "closing the transfer")
    }

    /** ECUReset (0x11), hard reset (sub-function 0x01): leaves the bootloader and restarts the ECU. */
    suspend fun ecuReset(ecu: EcuClient) {
        val resp = runCatching { ecu.request(byteArrayOf(SID_ECU_RESET.toByte(), 0x01), 3000) }.getOrNull() ?: return
        checkPositive(resp, SID_ECU_RESET, "resetting the ECU")
    }

    private fun checkPositive(resp: ByteArray, requestSid: Int, doing: String) {
        if (resp.isNotEmpty() && resp.u(0) == NEGATIVE_RESPONSE) {
            val nrc = if (resp.size >= 3) resp.u(2) else null
            throw FlashException("ECU refused while $doing: NRC 0x%02X (%s)".format(nrc ?: -1, resp.toHex()), nrc = nrc)
        }
        val expected = requestSid + 0x40
        if (resp.isEmpty() || resp.u(0) != expected) {
            throw FlashException("Unexpected answer while $doing: ${resp.toHex()}")
        }
    }
}
