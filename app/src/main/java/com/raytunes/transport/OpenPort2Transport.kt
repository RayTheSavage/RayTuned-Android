package com.raytunes.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Driver for the Tactrix OpenPort 2.0 cable, talking to it directly over USB (BETA).
 *
 * !! BETA: NOT YET TESTED ON REAL HARDWARE !!
 * The OpenPort speaks a text command protocol ("ati", "ato", "att"...) that the tuning
 * community has documented through testing. The command set below follows those notes, but the
 * exact layout of incoming data packets has to be confirmed once a cable is in hand.
 * Turn on "Show raw traffic" in the app: every USB byte is printed so we can fix it fast.
 *
 * It's here because Chrome can't use this cable, so the website can't: people who already own one
 * can log and back up their ROM with the app instead of building the RayTuned adapter.
 */
class OpenPort2Transport(
    private val usb: UsbManager,
    private val device: UsbDevice,
) : CanTransport {

    companion object {
        const val VENDOR_ID = 0x0403
        const val PRODUCT_ID = 0xCC4C
        /** J2534 protocol number for raw CAN. We do ISO-TP ourselves on top of it. */
        private const val CHANNEL = 5
    }

    override val displayName = "Tactrix OpenPort 2.0 (beta)"
    override var trafficListener: ((String) -> Unit)? = null

    @Volatile private var connection: UsbDeviceConnection? = null
    @Volatile private var usbInterface: UsbInterface? = null
    @Volatile private var epIn: UsbEndpoint? = null
    @Volatile private var epOut: UsbEndpoint? = null

    private val frames = Channel<CanFrame>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val textLines = Channel<String>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var reader: Thread? = null
    @Volatile private var running = false
    private var pending = ByteArray(0)

    override suspend fun open(bitrate: Int) {
        withContext(Dispatchers.IO) {
            val conn = usb.openDevice(device)
                ?: throw IOException("Could not open the OpenPort. Unplug it, plug it back in, and allow USB access.")
            val endpoints = findBulkEndpoints()
            if (endpoints == null) {
                conn.close()
                throw IOException("This USB device doesn't look like an OpenPort 2.0.")
            }
            val (intf, inEp, outEp) = endpoints
            if (!conn.claimInterface(intf, true)) {
                conn.close()
                throw IOException("Could not claim the OpenPort's USB interface.")
            }
            connection = conn
            usbInterface = intf
            epIn = inEp
            epOut = outEp
            startReader()

            val version = command("\r\n\r\nati\r\n", "ari")
            trafficListener?.invoke("OpenPort firmware: $version")
            command("ata\r\n", "aro")
            command("ato$CHANNEL 0 $bitrate 0\r\n", "aro")
            // Pass-all filter (mask 0, pattern 0) so we see every frame on the bus.
            writeRaw("atf$CHANNEL 1 0 4\r\n".toByteArray(Charsets.US_ASCII) + ByteArray(8))
            awaitLine("aro", 1000)
        }
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) {
            runCatching { command("atc$CHANNEL\r\n", "aro") }
            running = false
            reader?.join(300)
            reader = null
            connection?.let { c ->
                usbInterface?.let { c.releaseInterface(it) }
                c.close()
            }
            connection = null
            clearReceive()
        }
    }

    override suspend fun send(frame: CanFrame) {
        withContext(Dispatchers.IO) {
            val id = frame.id
            val payload = byteArrayOf(
                (id shr 24).toByte(), (id shr 16).toByte(), (id shr 8).toByte(), id.toByte(),
            ) + frame.data
            writeRaw("att$CHANNEL ${payload.size} 0\r\n".toByteArray(Charsets.US_ASCII) + payload)
            trafficListener?.invoke("TX  $frame")
        }
    }

    override suspend fun receive(timeoutMs: Long): CanFrame? =
        withTimeoutOrNull(timeoutMs) { frames.receive() }

    override fun clearReceive() {
        while (frames.tryReceive().isSuccess) { /* drain */ }
    }

    // ---- internals ------------------------------------------------------------------

    private suspend fun command(text: String, expectPrefix: String): String {
        while (textLines.tryReceive().isSuccess) { /* drop stale replies */ }
        writeRaw(text.toByteArray(Charsets.US_ASCII))
        return awaitLine(expectPrefix, 1000)
    }

    private suspend fun awaitLine(prefix: String, timeoutMs: Long): String {
        val line = withTimeoutOrNull(timeoutMs) {
            var found: String? = null
            while (found == null) {
                val l = textLines.receive()
                if (l.startsWith("are")) throw IOException("OpenPort reported an error: $l")
                if (l.startsWith(prefix)) found = l
            }
            found
        }
        return line ?: throw IOException("OpenPort did not answer (waiting for '$prefix').")
    }

    @Synchronized
    private fun writeRaw(data: ByteArray) {
        val conn = connection ?: throw IOException("OpenPort is not open")
        val ep = epOut ?: throw IOException("OpenPort is not open")
        trafficListener?.invoke("USB>  ${data.toHex()}")
        if (conn.bulkTransfer(ep, data, data.size, 1000) < 0) {
            throw IOException("USB write to OpenPort failed")
        }
    }

    private fun findBulkEndpoints(): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
            }
            if (inEp != null && outEp != null) return Triple(intf, inEp, outEp)
        }
        return null
    }

    private fun startReader() {
        running = true
        reader = Thread {
            val buf = ByteArray(512)
            var fastErrors = 0
            while (running) {
                val conn = connection ?: break
                val ep = epIn ?: break
                // Never let odd data from the cable stop the reader or crash the app.
                try {
                    val t0 = System.nanoTime()
                    val n = conn.bulkTransfer(ep, buf, buf.size, 100)
                    if (n > 0) {
                        fastErrors = 0
                        val chunk = buf.copyOf(n)
                        trafficListener?.invoke("USB<  ${chunk.toHex()}")
                        feed(chunk)
                    } else if (n < 0) {
                        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                        if (elapsedMs < 5L) {
                            fastErrors++
                            if (fastErrors >= 10) {
                                if (running) trafficListener?.invoke("OpenPort USB read failed repeatedly — stopping reader")
                                break
                            }
                            Thread.sleep(10)
                        } else {
                            fastErrors = 0
                        }
                    } else {
                        fastErrors = 0
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    pending = ByteArray(0)
                    trafficListener?.invoke("Ignored garbled data from the OpenPort (${e.javaClass.simpleName})")
                }
            }
        }.apply {
            isDaemon = true
            name = "openport-reader"
            start()
        }
    }

    /** Split the incoming byte stream into text replies and binary CAN packets. */
    private fun feed(chunk: ByteArray) {
        pending += chunk
        while (pending.size >= 3) {
            val start = pending.indexOf('a'.code.toByte())
            if (start < 0) { pending = ByteArray(0); return }
            if (start > 0) pending = pending.copyOfRange(start, pending.size)
            if (pending.size < 3) return

            val isDataPacket = pending[1] == 'r'.code.toByte() && pending[2].toInt().toChar().isDigit()
            if (isDataPacket) {
                // UNVERIFIED layout: "ar" + channel digit + length byte + body
                if (pending.size < 4) return
                val len = pending.u(3)
                if (pending.size < 4 + len) return
                val body = pending.copyOfRange(4, 4 + len)
                pending = pending.copyOfRange(4 + len, pending.size)
                parseDataPacket(body)
            } else {
                val end = indexOfCrLf(pending)
                if (end < 0) {
                    if (pending.size > 4096) pending = ByteArray(0)
                    return
                }
                val line = String(pending, 0, end, Charsets.US_ASCII)
                pending = pending.copyOfRange(end + 2, pending.size)
                textLines.trySend(line)
            }
        }
    }

    /**
     * Subaru ECUs always pad CAN frames to 8 bytes, so a received frame should end with
     * 4 bytes of CAN id followed by 8 data bytes. Status/timestamp bytes come before that.
     * UNVERIFIED: confirm against real traffic.
     */
    private fun parseDataPacket(body: ByteArray) {
        if (body.size < 12) return
        val tail = body.copyOfRange(body.size - 12, body.size)
        val id = (tail.u(0) shl 24) or (tail.u(1) shl 16) or (tail.u(2) shl 8) or tail.u(3)
        val frame = CanFrame(id and 0x1FFFFFFF, tail.copyOfRange(4, 12))
        trafficListener?.invoke("RX  $frame")
        frames.trySend(frame)
    }

    private fun indexOfCrLf(b: ByteArray): Int {
        for (i in 0 until b.size - 1) {
            if (b[i] == '\r'.code.toByte() && b[i + 1] == '\n'.code.toByte()) return i
        }
        return -1
    }
}
