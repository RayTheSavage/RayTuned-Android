package com.raytunes.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * CAN adapters that speak "SLCAN" (Lawicel) text commands:
 *  - USB: CANable with the slcan firmware, and many cheap USB-CAN sticks. Plug the adapter
 *    into the car with an OBD-II pigtail (CAN-H pin 6, CAN-L pin 14, ground pin 4/5).
 *  - Bluetooth: the home-built RayTuned OBD adapter (firmware/raytuned-obd). Its firmware
 *    refuses anything but logging and trouble-code requests over Bluetooth, and the app
 *    marks the link as never allowed to write.
 *
 *   C        close channel          S6   set 500 kbit/s       O   open channel
 *   V        version (used to wait for adapters that restart when the port opens)
 *   tIIILDD..   send / receive an 11-bit frame (id, length, data bytes in hex)
 *
 * NOT YET TESTED ON REAL HARDWARE.
 */
class SlcanTransport private constructor(
    override val displayName: String,
    private val opener: () -> ElmIo,
) : CanTransport {

    companion object {
        /** CANable (slcan firmware) USB ids, in case the phone doesn't recognise it automatically. */
        private const val CANABLE_VID = 0x16D0
        private const val CANABLE_PID = 0x117E

        /** Bluetooth names of the home-built RayTuned adapter. */
        fun isRayTunedAdapter(name: String?): Boolean = name?.startsWith("RayTuned", ignoreCase = true) == true

        private val prober: UsbSerialProber by lazy {
            val table = ProbeTable().addProduct(CANABLE_VID, CANABLE_PID, CdcAcmSerialDriver::class.java)
            UsbSerialProber(table)
        }

        /** Every USB serial device plugged in that could be a CAN adapter. */
        fun findDrivers(usb: UsbManager): List<UsbSerialDriver> {
            val found = UsbSerialProber.getDefaultProber().findAllDrivers(usb) + prober.findAllDrivers(usb)
            return found.distinctBy { it.device.deviceName }
        }

        fun usb(usb: UsbManager, driver: UsbSerialDriver) = SlcanTransport("RayTuned ESP32 adapter (USB)") {
            val connection = usb.openDevice(driver.device)
                ?: throw IOException("Could not open the adapter. Unplug it, plug it back in, and allow USB access.")
            val p = driver.ports.firstOrNull() ?: throw IOException("The adapter has no serial port")
            p.open(connection)
            // 921600 for the RayTuned ESP32 adapter; a CANable ignores the baud rate.
            runCatching { p.setParameters(921600, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE) }
            // RTS first, then DTR: on ESP32 boards DTR alone (without RTS) holds the chip in reset.
            runCatching { p.setRTS(true) }
            runCatching { p.setDTR(true) }
            UsbSerialElmIo(p)
        }

        @SuppressLint("MissingPermission")
        fun bluetooth(device: BluetoothDevice) = SlcanTransport(
            "Bluetooth: ${runCatching { device.name }.getOrNull() ?: device.address} (read-only)",
        ) { openBluetooth(device) }

        /**
         * One received SLCAN line ("t7E88...") as a CAN frame, or null if it isn't a valid frame.
         * Anything else on the line (acks, an adapter's start-up text, noise) is ignored, never an error.
         */
        fun parseFrameLine(s: String): CanFrame? {
            if (s.isEmpty()) return null
            val extended = s[0] == 'T'
            if (s[0] != 't' && !extended) return null
            val idLen = if (extended) 8 else 3
            if (s.length < 2 + idLen) return null
            val id = s.substring(1, 1 + idLen).toIntOrNull(16) ?: return null
            if (id < 0 || (!extended && id > 0x7FF)) return null
            val len = s[1 + idLen].digitToIntOrNull() ?: return null
            if (len > 8) return null
            val start = 2 + idLen
            if (s.length < start + len * 2) return null
            val data = ByteArray(len)
            for (i in 0 until len) {
                data[i] = s.substring(start + i * 2, start + i * 2 + 2).toIntOrNull(16)?.toByte() ?: return null
            }
            return CanFrame(id, data)
        }

        private val BITRATE_CODES = mapOf(
            10_000 to 0, 20_000 to 1, 50_000 to 2, 100_000 to 3, 125_000 to 4,
            250_000 to 5, 500_000 to 6, 800_000 to 7, 1_000_000 to 8,
        )
    }

    override var trafficListener: ((String) -> Unit)? = null

    @Volatile private var io: ElmIo? = null
    private val frames = Channel<CanFrame>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var reader: Thread? = null
    @Volatile private var running = false
    @Volatile private var version: String? = null
    private val line = StringBuilder()

    override suspend fun open(bitrate: Int) {
        withContext(Dispatchers.IO) {
            val code = BITRATE_CODES[bitrate] ?: throw IOException("Unsupported CAN speed $bitrate")
            io = opener()
            startReader()

            // Some adapters restart when the port opens: ask for the version until it answers (up to 3 s).
            sendCommand("\r\r\r")
            version = null
            for (i in 0 until 10) {
                if (version != null) break
                sendCommand("V\r")
                delay(300)
            }
            // Close anything left open, set the speed, open the channel.
            sendCommand("C\r")
            delay(50)
            sendCommand("S$code\r")
            delay(50)
            sendCommand("O\r")
            delay(50)
        }
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) {
            runCatching { sendCommand("C\r") }
            running = false
            reader?.join(300)
            reader = null
            runCatching { io?.close() }
            io = null
            clearReceive()
        }
    }

    override suspend fun send(frame: CanFrame) {
        withContext(Dispatchers.IO) {
            val sb = StringBuilder()
            if (frame.id > 0x7FF) sb.append('T').append("%08X".format(frame.id))
            else sb.append('t').append("%03X".format(frame.id))
            sb.append(frame.data.size)
            frame.data.forEach { sb.append("%02X".format(it.toInt() and 0xFF)) }
            sb.append('\r')
            sendCommand(sb.toString())
            trafficListener?.invoke("TX  $frame")
        }
    }

    override suspend fun receive(timeoutMs: Long): CanFrame? =
        withTimeoutOrNull(timeoutMs) { frames.receive() }

    override fun clearReceive() {
        while (frames.tryReceive().isSuccess) { /* drain */ }
    }

    @Synchronized
    private fun sendCommand(text: String) {
        val p = io ?: throw IOException("CAN adapter is not open")
        p.write(text.toByteArray(Charsets.US_ASCII))
    }

    private fun startReader() {
        running = true
        reader = Thread {
            // Big buffer: a ROM block comes back as a fast burst, and the USB chip's own buffer is small.
            val buf = ByteArray(16384)
            while (running) {
                val p = io ?: break
                val n = try { p.read(buf, 100) } catch (e: IOException) { if (running) trafficListener?.invoke("Adapter read error: ${e.message}"); break }
                // Never let one bad byte or line stop the reader, and never let it crash the app.
                try {
                    for (i in 0 until n) handleChar((buf[i].toInt() and 0xFF).toChar())
                } catch (e: Exception) {
                    line.clear()
                    trafficListener?.invoke("Ignored garbled data from the adapter (${e.javaClass.simpleName})")
                }
            }
        }.apply {
            isDaemon = true
            name = "slcan-reader"
            start()
        }
    }

    private fun handleChar(c: Char) {
        when (c) {
            '\r', '\n' -> {
                if (line.isNotEmpty()) parseLine(line.toString())
                line.clear()
            }
            '\u0007' -> { trafficListener?.invoke("Adapter refused a command (BELL)"); line.clear() }
            else -> if (line.length < 64) line.append(c)
        }
    }

    private fun parseLine(s: String) {
        if (s[0] == 'V' && s.length >= 5) { version = s; return }
        val frame = parseFrameLine(s) ?: return // acks such as "z" / "Z", start-up text, noise
        trafficListener?.invoke("RX  $frame")
        frames.trySend(frame)
    }
}
