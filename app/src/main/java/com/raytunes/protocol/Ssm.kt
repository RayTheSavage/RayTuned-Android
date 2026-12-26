package com.raytunes.protocol

import com.raytunes.transport.toHex
import com.raytunes.transport.u

/**
 * Subaru Select Monitor (SSM): Subaru's own diagnostic protocol, carried over CAN on
 * 2008+ cars. It gives access to things OBD-II doesn't have (knock correction, DAM,
 * fine knock learn...) and identifies the ROM, which future tune editing depends on.
 */
object Ssm {

    data class InitInfo(val romId: String, val rawHex: String)

    /** "ECU init" (0xBF). The answer contains the 5-byte ROM ID, e.g. "4A10C0D007". */
    suspend fun init(ecu: EcuClient, timeoutMs: Long = 1500): InitInfo? {
        val resp = runCatching { ecu.request(byteArrayOf(0xBF.toByte()), timeoutMs) }.getOrNull() ?: return null
        if (resp.size < 9 || resp.u(0) != 0xFF) return null
        return InitInfo(romId = resp.copyOfRange(4, 9).toHex(""), rawHex = resp.toHex())
    }

    /**
     * Read a block of ECU memory (0xA0): up to 256 bytes starting at [address].
     * Read-only. Returns null if the ECU refuses (e.g. the address is outside its memory).
     */
    suspend fun readBlock(ecu: EcuClient, address: Int, length: Int, timeoutMs: Long = 1500): ByteArray? {
        require(length in 1..256)
        val req = byteArrayOf(
            0xA0.toByte(), 0x00,
            (address shr 16).toByte(), (address shr 8).toByte(), address.toByte(),
            (length - 1).toByte(),
        )
        val resp = ecu.request(req, timeoutMs)
        if (resp.size < 1 + length || resp.u(0) != 0xE0) return null
        return resp.copyOfRange(1, 1 + length)
    }

    /**
     * Read single bytes from ECU memory addresses (0xA8). Extended parameters such as
     * feedback knock live at ROM-specific RAM addresses; those will come from
     * RomRaider logger definition files in a later version.
     */
    suspend fun readAddresses(ecu: EcuClient, addresses: List<Int>): ByteArray? {
        val req = ByteArray(2 + addresses.size * 3)
        req[0] = 0xA8.toByte()
        req[1] = 0x00
        addresses.forEachIndexed { i, a ->
            req[2 + i * 3] = (a shr 16).toByte()
            req[3 + i * 3] = (a shr 8).toByte()
            req[4 + i * 3] = a.toByte()
        }
        val resp = ecu.request(req, 1000)
        if (resp.isEmpty() || resp.u(0) != 0xE8) return null
        return resp.copyOfRange(1, resp.size)
    }
}
