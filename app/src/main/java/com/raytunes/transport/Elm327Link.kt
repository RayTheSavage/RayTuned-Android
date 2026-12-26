package com.raytunes.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.raytunes.protocol.IsoTp
import com.raytunes.protocol.IsoTpException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A raw byte pipe to an adapter (ELM327/STN or SLCAN): Bluetooth or USB. */
interface ElmIo {
    fun write(bytes: ByteArray)
    /** Read up to buf.size bytes; returns 0 if nothing arrived within [timeoutMs]. */
    fun read(buf: ByteArray, timeoutMs: Int): Int
    fun close()
}

/** Classic Bluetooth (SPP) adapters: OBDLink MX+/LX, vLinker, Veepeak, ELM327 clones. */
@SuppressLint("MissingPermission") // the screen asks for Bluetooth permission before connecting
internal class BluetoothElmIo(private val socket: BluetoothSocket) : ElmIo {
    private val input = socket.inputStream
    private val output = socket.outputStream
    private val queue = LinkedBlockingQueue<Any>(512)
    @Volatile private var closed = false
    private var pending: ByteArray? = null
    private var pendingOff = 0

    private fun enqueueBytes(chunk: ByteArray) {
        while (!queue.offer(chunk)) {
            if (queue.peek() is IOException) return
            queue.poll()
        }
    }

    private fun enqueueError(e: IOException) {
        while (!queue.offer(e)) {
            queue.poll()
        }
    }

    // Dedicated blocking reader: BluetoothSocket.inputStream has no SO_TIMEOUT, so polling
    // input.available() with Thread.sleep(2) added 2-5 ms of artificial latency to every packet.
    // Blocking on input.read() wakes immediately when RFCOMM bytes arrive while preserving timeoutMs.
    private val reader = Thread {
        val tmp = ByteArray(4096)
        try {
            while (!closed) {
                val n = input.read(tmp)
                if (n < 0) {
                    enqueueError(IOException("Bluetooth connection closed"))
                    break
                }
                if (n > 0) enqueueBytes(tmp.copyOf(n))
            }
        } catch (e: IOException) {
            if (!closed) enqueueError(e)
        }
    }.apply {
        isDaemon = true
        name = "bt-spp-reader"
        start()
    }

    override fun write(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    @Synchronized
    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        if (pending == null) {
            val item = try {
                queue.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return 0
            } ?: return 0
            if (item is IOException) throw item
            pending = item as ByteArray
            pendingOff = 0
        }
        val p = pending!!
        var written = 0
        val first = minOf(p.size - pendingOff, buf.size)
        System.arraycopy(p, pendingOff, buf, 0, first)
        written += first
        pendingOff += first
        if (pendingOff >= p.size) pending = null
        // Drain any already-queued chunks immediately so multi-frame bursts parse in one pass.
        while (written < buf.size && pending == null) {
            val next = queue.peek() as? ByteArray ?: break
            queue.poll()
            val take = minOf(next.size, buf.size - written)
            System.arraycopy(next, 0, buf, written, take)
            written += take
            if (take < next.size) {
                pending = next
                pendingOff = take
            }
        }
        return written
    }

    override fun close() {
        closed = true
        enqueueError(IOException("Bluetooth connection closed"))
        runCatching { socket.close() }
        reader.interrupt()
    }
}

private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

/** Connect to a paired classic-Bluetooth serial (SPP) adapter. */
@SuppressLint("MissingPermission")
internal fun openBluetooth(device: BluetoothDevice): ElmIo {
    runCatching { BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery() }
    val s = device.createRfcommSocketToServiceRecord(SPP_UUID)
    try {
        s.connect()
    } catch (e: IOException) {
        runCatching { s.close() }
        throw IOException("Couldn't connect to the Bluetooth adapter. Is it plugged in and paired with this phone?")
    }
    return BluetoothElmIo(s)
}

/** A USB serial port as a byte pipe (used by the USB CAN adapter and the OBDX Pro VX over USB). */
internal class UsbSerialElmIo(private val port: UsbSerialPort) : ElmIo {
    override fun write(bytes: ByteArray) = port.write(bytes, 1000)
    override fun read(buf: ByteArray, timeoutMs: Int): Int = port.read(buf, timeoutMs)
    override fun close() = port.close()
}

/** Open a USB-serial ELM327 adapter (the OBDX Pro VX over USB). Confirmed working on real hardware. */
internal fun openUsbSerialElm(usb: UsbManager, driver: UsbSerialDriver, baud: Int): ElmIo {
    val connection = usb.openDevice(driver.device)
        ?: throw IOException("Couldn't open the USB adapter. Unplug it, plug it back in, and allow USB access.")
    val port = driver.ports.firstOrNull() ?: throw IOException("The adapter has no serial port")
    port.open(connection)
    runCatching { port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE) }
    // A CDC-ACM virtual COM port (this is an STM32 one) often stays silent until the host asserts these —
    // SlcanTransport.kt (the RayTuned ESP32 adapter, also CDC-ACM) already does this for the same reason.
    runCatching { port.setRTS(true) }
    runCatching { port.setDTR(true) }
    return UsbSerialElmIo(port)
}

/**
 * Adapters that speak the ELM327 command set (OBDLink's STN chips are a faster superset).
 *
 * Setup: echo off, spaces off, headers ON (so we see the CAN id and frame bytes),
 * protocol 6 = ISO 15765-4 CAN 11-bit 500 kbit/s, talk to 0x7E0, listen to 0x7E8.
 * The adapter sends ISO-TP flow control itself; we reassemble the frames it prints.
 *
 * ELM327 text mode cannot wait for follow-up frames after NRC 0x78 (ResponsePending) during flash
 * erases ([receive] throws), so [canWriteTunes] is always `false` here — tune writes require a
 * raw-CAN transport (native DVI over USB or Tactrix OpenPort 2.0).
 */
class Elm327Link internal constructor(
    override val displayName: String,
    @Suppress("UNUSED_PARAMETER") canWriteTunes: Boolean = false,
    override val canReadRom: Boolean,
    override val wired: Boolean,
    private val opener: () -> ElmIo,
) : EcuLink {

    override val canWriteTunes: Boolean = false

    /** Long requests cost a command per CAN frame here, so SUBUDS keeps its reads to one frame. */
    override val singleFrameReadsOnly: Boolean get() = true

    companion object {
        private val ERRORS = listOf(
            "NO DATA", "CAN ERROR", "UNABLE TO CONNECT", "BUS ERROR", "BUFFER FULL",
            "STOPPED", "FB ERROR", "DATA ERROR", "ERR",
        )

        /** A paired Bluetooth name that looks like an OBDX Pro VX (logging, codes and ROM read). */
        fun isObdxVx(name: String?): Boolean = name?.replace(" ", "")?.contains("OBDX", ignoreCase = true) == true

        /** Plain Bluetooth ELM327/STN adapter, paired in phone Settings. Logging and codes only. */
        @SuppressLint("MissingPermission")
        fun bluetooth(device: BluetoothDevice): Elm327Link = Elm327Link(
            displayName = "Bluetooth: ${runCatching { device.name }.getOrNull() ?: device.address}",
            canWriteTunes = false,
            canReadRom = false,
            wired = false,
        ) {
            openBluetooth(device)
        }

        /**
         * OBDX Pro VX over Bluetooth: logging, codes AND ROM read — never a write, because it's
         * wireless (see the class doc), not because of anything about the VX itself. Confirmed working
         * on a real car. It connects as a classic-Bluetooth SPP ELM327 (the VX's documented Android
         * mode); the read uses the same SSM block reads as the wired path.
         */
        @SuppressLint("MissingPermission")
        fun obdxVx(device: BluetoothDevice): Elm327Link = Elm327Link(
            displayName = "OBDX Pro VX: ${runCatching { device.name }.getOrNull() ?: device.address}",
            canWriteTunes = false,
            canReadRom = true,
            wired = false,
        ) {
            openBluetooth(device)
        }

        /**
         * OBDX Pro VX over a USB cable in ELM327 mode: logging, codes and ROM read only (no tune
         * writes in ELM mode because [receive] cannot wait on NRC 0x78 ResponsePending during erases).
         * The VX is an STM32 virtual COM port (USB CDC), which ignores the baud, so 115200 is nominal.
         */
        fun usb(usb: UsbManager, driver: UsbSerialDriver): Elm327Link = Elm327Link(
            displayName = "OBDX Pro VX (USB)",
            canWriteTunes = false,
            canReadRom = true,
            wired = true,
        ) {
            openUsbSerialElm(usb, driver, baud = 115200)
        }

        /**
         * Drive ELM over an already-open byte pipe. [ObdxVxLink] uses this for its DVI->ELM fallback so the
         * same USB/Bluetooth connection is reused instead of reopened (reopening broke writes with rc=-1).
         */
        internal fun over(
            pipe: ElmIo, displayName: String, canWriteTunes: Boolean = false, canReadRom: Boolean, wired: Boolean,
        ): Elm327Link = Elm327Link(displayName, canWriteTunes = false, canReadRom = canReadRom, wired = wired) { pipe }
    }

    override var trafficListener: ((String) -> Unit)? = null

    private var io: ElmIo? = null
    private var currentHeader = -1
    /** An OBDLink/STN chip: it can send long ISO-TP messages itself (STPX). */
    private var stn = false

    override suspend fun open() {
        withContext(Dispatchers.IO) {
            io = opener()
            command("ATZ", 3000)      // reset
            command("ATE0")           // echo off
            command("ATL0")           // no line feeds
            command("ATS0")           // no spaces
            command("ATH1")           // show CAN ids
            command("ATCAF1")         // adapter handles ISO-TP padding / flow control
            command("ATSP6")          // CAN 11-bit 500k (what the WRX uses)
            command("ATAT1")          // adaptive timing (faster)
            val version = command("ATI")
            // STN chips (OBDLink) also answer STI with their exact model; ELM clones answer "?".
            val stnModel = runCatching { command("STI") }.getOrNull()?.takeIf { it.isNotBlank() && !it.contains("?") }
            stn = stnModel != null
            trafficListener?.invoke("Adapter: $version${stnModel?.let { " / $it" } ?: ""}")
        }
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) {
            runCatching { io?.close() }
            io = null
            currentHeader = -1
        }
    }

    override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray =
        withContext(Dispatchers.IO) {
            if (currentHeader != txId) {
                command("ATSH%03X".format(txId))
                command("ATCRA%03X".format(rxId))
                currentHeader = txId
            }
            val reply = if (payload.size <= 7) command(payload.toHex(""), timeoutMs + 2000) else sendLong(txId, rxId, payload, timeoutMs)
            ERRORS.firstOrNull { reply.contains(it) }?.let {
                throw IsoTpException(if (it == "NO DATA") "No response from ECU (timeout)" else "Adapter error: $it")
            }
            if (reply.contains("?")) throw IsoTpException("Adapter didn't understand the request")
            val messages = reassemble(reply, rxId)
            // Skip "response pending" (7F xx 78) if the real answer followed in the same output.
            messages.lastOrNull { !(it.size >= 3 && it.u(0) == 0x7F && it.u(2) == 0x78) }
                ?: messages.lastOrNull()
                ?: throw IsoTpException("No response from ECU")
        }

    override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long): ByteArray =
        throw IsoTpException("The ECU is busy; this adapter mode can't wait for long operations yet.")

    // ---- internals ------------------------------------------------------------------

    /**
     * A request longer than one CAN frame (7 bytes), e.g. a SUBUDS define. An ELM327 only sends single
     * frames on its own, so: an STN chip gets STPX (it does the ISO-TP segmenting and flow control
     * itself); anything else is segmented here with auto-formatting off, frame by frame, following the
     * ECU's flow control. Only the reply's first frame is seen that way, which is enough for the short
     * answers these requests get (6C 02 F3xx). Returns the adapter's printed reply.
     */
    private fun sendLong(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): String {
        if (stn) {
            val r = command("STPX D:${payload.toHex("")}, R:1, T:${timeoutMs.coerceIn(100, 5000)}", timeoutMs + 2000)
            if (!r.contains("?")) return r
            stn = false // this firmware doesn't know STPX: segment by hand from now on
        }
        val frames = IsoTp.segment(txId, payload).map { it.data }
        var responsesOn = true
        fun responses(on: Boolean) {
            if (responsesOn != on) { command(if (on) "ATR1" else "ATR0"); responsesOn = on }
        }
        try {
            command("ATCAF0")
            // First frame: the ECU answers with flow control (30 bs stmin).
            var fc = flowControl(command(frames[0].toHex(""), timeoutMs + 2000), rxId)
            var sentInBlock = 0
            var last = ""
            for (i in 1 until frames.size) {
                val isLast = i == frames.size - 1
                val endOfBlock = fc.blockSize != 0 && sentInBlock + 1 == fc.blockSize
                responses(isLast || endOfBlock)
                if (fc.stMinMs > 0) Thread.sleep(fc.stMinMs)
                val out = command(frames[i].toHex(""), if (isLast || endOfBlock) timeoutMs + 2000 else 1500)
                sentInBlock++
                when {
                    isLast -> last = out
                    endOfBlock -> { fc = flowControl(out, rxId); sentInBlock = 0 }
                }
            }
            return last
        } finally {
            runCatching { if (!responsesOn) command("ATR1") }
            runCatching { command("ATCAF1") }
        }
    }

    private class FlowControl(val blockSize: Int, val stMinMs: Long)

    private fun flowControl(reply: String, rxId: Int): FlowControl {
        val fc = rawFrames(reply, rxId).firstOrNull { (it.u(0) and 0xF0) == 0x30 }
            ?: throw IsoTpException("ECU did not send flow control")
        if ((fc.u(0) and 0x0F) != 0) throw IsoTpException("ECU said wait / overflow (flow control ${fc.toHex()})")
        val st = if (fc.size > 2) fc.u(2) else 0
        return FlowControl(if (fc.size > 1) fc.u(1) else 0, if (st in 1..0x7F) st.toLong() else if (st in 0xF1..0xF9) 1L else 0L)
    }

    /** Send one command line, return everything up to the '>' prompt. */
    private fun command(text: String, timeoutMs: Long = 1500): String {
        val pipe = io ?: throw IOException("Adapter is not connected")
        trafficListener?.invoke("ELM>  $text")
        pipe.write((text + "\r").toByteArray(Charsets.US_ASCII))

        val sb = StringBuilder()
        val buf = ByteArray(256)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val n = pipe.read(buf, 50)
            for (i in 0 until n) {
                val c = (buf[i].toInt() and 0xFF).toChar()
                if (c == '>') {
                    val reply = sb.toString().replace("\u0000", "").trim()
                    trafficListener?.invoke("ELM<  ${reply.replace("\r", " | ")}")
                    return reply
                }
                sb.append(c)
            }
        }
        throw IOException("Adapter stopped answering")
    }

    /**
     * Each output line is one CAN frame like "7E8064100BE3FA813" (id + 8 data bytes incl.
     * the ISO-TP byte). Rebuild whole messages from single/first/consecutive frames.
     */
    /** The CAN frames (data bytes, ISO-TP byte included) the adapter printed from [rxId]. */
    private fun rawFrames(reply: String, rxId: Int): List<ByteArray> = reply.split('\r', '\n').mapNotNull { raw ->
        val l = raw.trim().replace(" ", "")
        if (l.length < 5 || l.startsWith("SEARCHING") || !l.all { it.isLetterOrDigit() }) return@mapNotNull null
        val id = l.substring(0, 3).toIntOrNull(16) ?: return@mapNotNull null
        if (id != rxId) return@mapNotNull null
        val hex = l.substring(3)
        if (hex.length % 2 != 0) return@mapNotNull null
        val data = ByteArray(hex.length / 2)
        if ((0 until data.size).any { i -> hex.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.also { v -> data[i] = v.toByte() } == null }) return@mapNotNull null
        data.takeIf { it.isNotEmpty() }
    }

    private fun reassemble(reply: String, rxId: Int): List<ByteArray> {
        val messages = mutableListOf<ByteArray>()
        var building: ByteArrayOutputStream? = null
        var expected = 0
        var expectedSeq = 1
        for (data in rawFrames(reply, rxId)) {
            when (data.u(0) and 0xF0) {
                0x00 -> {
                    val len = data.u(0) and 0x0F
                    if (len in 1 until data.size) messages += data.copyOfRange(1, 1 + len)
                }
                0x10 -> {
                    if (data.size < 2) continue
                    val len = ((data.u(0) and 0x0F) shl 8) or data.u(1)
                    if (len < 8) continue
                    expected = len
                    expectedSeq = 1
                    building = ByteArrayOutputStream().apply { write(data, 2, data.size - 2) }
                }
                0x20 -> building?.let { b ->
                    if (data.size < 2) {
                        building = null
                        throw IsoTpException("Short consecutive frame from ECU")
                    }
                    val seq = data.u(0) and 0x0F
                    if (seq != expectedSeq) {
                        building = null
                        throw IsoTpException("Frames arrived out of order (expected $expectedSeq, got $seq)")
                    }
                    expectedSeq = (expectedSeq + 1) and 0x0F
                    b.write(data, 1, data.size - 1)
                    if (b.size() >= expected) {
                        messages += b.toByteArray().copyOf(expected)
                        building = null
                    }
                }
            }
        }
        return messages
    }
}
