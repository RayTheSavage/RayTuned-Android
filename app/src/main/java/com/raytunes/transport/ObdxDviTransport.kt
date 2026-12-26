package com.raytunes.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * The OBDX Pro VX's native **DVI** (Direct Vehicle Interface) binary protocol over USB.
 *
 * The VX runs ELM327 text mode by default ([Elm327Link]); every logging sample there waits for the
 * adapter's '>' prompt, which caps the VX at ~16 Hz over USB. DVI is binary and the adapter *pushes*
 * received CAN frames to the host asynchronously (no prompt to wait for), which is the path past that
 * ceiling to raw-CAN rates (30-50+ Hz) on the **same hardware**.
 *
 * DVI delivers *raw CAN frames* (4-byte id + payload), not ISO-TP, so this is a [CanTransport]: the
 * app's own [com.raytunes.protocol.IsoTp] does the flow control, exactly as it does for the ESP32 /
 * CANable raw-CAN path. [EcuClient]/SSM/SUBUDS then run on top unchanged. We therefore turn the
 * adapter's own ISO-TP/auto-formatting OFF in [open] so it hands us the raw frames IsoTp expects.
 *
 * Frame on the wire: `[command][length][data...][checksum]`, length = number of data bytes,
 * checksum = one's-complement of the 8-bit sum of command + length + data (see [checksum]).
 *
 * Source: OBDX Pro VT Command Set Reference Guide, cross-checked against the `gocan` library's working
 * OBDX DVI adapter (github.com/roffe/gocan, pkg/dvi). CAVEAT: that reference is the **VT** (and gocan's
 * is the Wi-Fi variant), so the **VX may differ**. [open] logs every raw byte to the traffic console and
 * probes the adapter (firmware read) before trusting DVI; [ObdxVxUsbLink] falls back to ELM if the probe
 * fails, so a VX that doesn't speak DVI still logs (just at the old ~16 Hz), never worse than today.
 */
class ObdxDviTransport private constructor(
    override val displayName: String,
    private val acceptIds: List<Int>,
    private val opener: () -> ElmIo,
) : CanTransport {

    companion object {
        // DVI command bytes (see the class doc for the frame layout).
        private const val CMD_SEND = 0x10   // send one raw CAN frame (<=12 data bytes: 4 id + <=8 payload)
        private const val CMD_RECV = 0x08   // a received CAN frame, pushed to the host
        private const val CMD_PROTO = 0x31  // select protocol / set networking status
        private const val CMD_CONFIG = 0x34 // adapter config: bus speed, auto-formatting, filters
        private const val CMD_OPT = 0x24    // options (e.g. network write-response status)
        private const val CMD_INFO = 0x22   // info read (firmware/model) — used here as a liveness probe
        private const val CMD_RESET = 0x25  // reset the adapter (returns it toward ELM mode)

        /** Max plausible data bytes in a DVI frame we care about: a raw CAN frame is 4 (id) + 8 (payload).
         *  Any length field larger than this marks a stray/ASCII byte, not a real frame header. */
        private const val MAX_FRAME_DATA = 12

        /** Dedicated CAN ID range where Subaru FA20DIT ECUs push UDS 0x2A periodic frames (0x771, 0x772, ...). */
        const val PERIODIC_RX_ID = 0x771
        const val PERIODIC_BASE_ID = 0x770
        const val PERIODIC_MASK = 0x7F0

        /** True for any CAN id in the Subaru 0x2A periodic range (0x770..0x77F). */
        fun isPeriodicId(id: Int): Boolean = (id and PERIODIC_MASK) == PERIODIC_BASE_ID

        /** Subaru diagnostic response ids (exact-match hardware filters); periodic 0x770..0x77F uses its own masked filter. */
        private val SUBARU_RX_IDS = listOf(0x7E8, 0x7AA, 0x76B)

        /** The OBDX Pro VX over a USB cable, driven in native DVI mode. */
        fun usb(usb: UsbManager, driver: UsbSerialDriver, acceptIds: List<Int> = SUBARU_RX_IDS): ObdxDviTransport =
            ObdxDviTransport("OBDX Pro VX (USB, DVI)", acceptIds) {
                // The VX is an STM32 CDC virtual COM port; it ignores the baud, so 115200 is nominal.
                openUsbSerialElm(usb, driver, baud = 115200)
            }

        /**
         * The OBDX Pro VX over classic Bluetooth (SPP), driven in native DVI mode. Whether the VX even
         * exposes DVI over its Bluetooth link is unproven (it may be USB/Wi-Fi only); [ObdxVxLink] falls
         * back to ELM if the probe fails, so wireless is never worse than today. Logging/ROM-read only —
         * never a tune write over Bluetooth (a dropped radio link mid-write can brick an ECU).
         */
        @SuppressLint("MissingPermission") // the connect screen asks for Bluetooth permission first
        fun bluetooth(device: BluetoothDevice, acceptIds: List<Int> = SUBARU_RX_IDS): ObdxDviTransport =
            ObdxDviTransport("OBDX Pro VX (Bluetooth, DVI)", acceptIds) { openBluetooth(device) }

        /** Drive DVI over an already-open byte pipe (ObdxVxLink opens the USB/BT port once and shares it
         *  between the DVI attempt and the ELM fallback, so the port is never reopened mid-connect). */
        internal fun over(pipe: ElmIo, name: String = "OBDX Pro VX (DVI)", acceptIds: List<Int> = SUBARU_RX_IDS): ObdxDviTransport =
            ObdxDviTransport(name, acceptIds) { pipe }

        /** Test-only: build a transport over a fake [ElmIo] byte pipe (no real USB/Bluetooth device). */
        internal fun forTest(acceptIds: List<Int>, opener: () -> ElmIo): ObdxDviTransport =
            ObdxDviTransport("OBDX Pro VX (test)", acceptIds, opener)

        /** DVI checksum: one's-complement of the 8-bit sum of command, length and every data byte. */
        fun checksum(command: Int, data: ByteArray): Int {
            var sum = command + data.size
            for (b in data) sum += b.toInt() and 0xFF
            return sum.inv() and 0xFF
        }

        /** Build a full DVI frame: `[command][length=data.size][data...][checksum]`. */
        fun encode(command: Int, data: ByteArray): ByteArray =
            byteArrayOf(command.toByte(), data.size.toByte()) + data + byteArrayOf(checksum(command, data).toByte())

        /**
         * A CAN acceptance-filter config frame for [id] in filter [slot] (mirrors the gocan OBDX driver):
         * 11-bit frame, pass-type, enabled/disabled, big-endian id, big-endian [mask] (default 0x000007FF
         * matches all 11 id bits; 0x00000000 passes every 11-bit id).
         */
        fun filterFrame(slot: Int, id: Int, mask: Int = 0x000007FF, enabled: Boolean = true): ByteArray = encode(CMD_CONFIG, byteArrayOf(
            0x00, slot.toByte(),
            0x00,                      // FRAME_TYPE_11BIT (0x01 would be 29-bit)
            0x00,                      // FILTER_TYPE_PASS
            if (enabled) 0x01 else 0x00,
            (id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte(),
            (mask ushr 24).toByte(), (mask ushr 16).toByte(), (mask ushr 8).toByte(), mask.toByte(),
            0x00, 0x00, 0x00, 0x00,
        ))
    }

    override var trafficListener: ((String) -> Unit)? = null

    @Volatile private var io: ElmIo? = null
    private val frames = Channel<CanFrame>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val periodicFrames = Channel<CanFrame>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val sniffFrames = Channel<CanFrame>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    @Volatile private var sniffing = false
    private var reader: Thread? = null
    @Volatile private var running = false
    /** Set true by the reader on any well-formed DVI frame — proof the adapter is in binary mode. */
    @Volatile private var sawFrame = false
    /** The VX appears to pass NO received frames without an acceptance filter, so install per-id filters
     *  (this is what the working 25 Hz build did); onFrame also filters in software as a backstop. */
    private val useHardwareFilter = true
    private val rx = ByteArrayOutputStream()

    override suspend fun open(bitrate: Int) {
        withContext(Dispatchers.IO) {
            io = opener()
            startReader()

            // 1. ELM text mode -> DVI binary mode. Core switch is ATAR then DXDP1 (the 25 Hz build), but
            //    make it survive a COLD adapter: a freshly powered VX boots with echo ON and a banner
            //    pending, which can swallow the switch. So settle the CDC port, turn echo off, then switch.
            //    (No ATWS/ATZ reset — a reset reboots the adapter ~1-2s and eats the DXDP1 that follows.)
            diag("DVI: entering binary mode (ATE0 / ATAR / DXDP1)...")
            Thread.sleep(150)                        // let a freshly-attached CDC port settle
            writeAscii("ATE0\r"); Thread.sleep(90)   // echo off -> far fewer stray bytes during the switch
            writeAscii("ATAR\r"); Thread.sleep(50)
            writeAscii("DXDP1\r"); Thread.sleep(160) // let the adapter switch and flush its AT prompt
            sawFrame = false
            sendDvi(CMD_INFO, byteArrayOf(0x01, 0x01)) // firmware
            sendDvi(CMD_INFO, byteArrayOf(0x01, 0x02)) // model
            if (!awaitAnyFrame(1200)) {
                throw IOException("The OBDX Pro VX didn't answer in DVI mode (no binary reply to the firmware read).")
            }
            diag("DVI mode confirmed — the VX answered a binary request.")

            // 2. Configure HS-CAN 500k and turn the adapter's own ISO-TP/formatting OFF, so it hands us
            //    the raw frames our IsoTp drives. Networking is enabled LAST (per the gocan sequence).
            sendDvi(CMD_PROTO, byteArrayOf(0x01, 0x02)); Thread.sleep(20)  // protocol = HS-CAN
            sendDvi(CMD_CONFIG, byteArrayOf(0x15, 0x06)); Thread.sleep(20) // bus speed 500 kbit
            sendDvi(CMD_CONFIG, byteArrayOf(0x0F, 0x00)); Thread.sleep(20) // no TX auto-formatting
            sendDvi(CMD_CONFIG, byteArrayOf(0x0B, 0x00)); Thread.sleep(20) // no RX auto-processing (raw frames)
            sendDvi(CMD_CONFIG, byteArrayOf(0x0E, 0x00)); Thread.sleep(20) // no padding
            sendDvi(CMD_OPT, byteArrayOf(0x01, 0x00)); Thread.sleep(20)    // no network write-response status
            // Hardware CAN filter DISABLED: the VX's 0x34 filter form is unverified (the reference is the
            // VT/Wi-Fi variant) and a wrong filter silently blocks the ECU reply. Pass all frames and filter
            // by id in software (onFrame). Re-enable per-id hardware filters here once the VX form is known.
            if (useHardwareFilter) {
                acceptIds.forEachIndexed { i, id -> write(filterFrame(i, id)); logTx("filter[$i]", 0x34); Thread.sleep(20) }
                // Single masked filter for UDS 0x2A periodic frames (0x770..0x77F: 0x771, 0x772, 0x773...).
                val pSlot = acceptIds.size
                write(filterFrame(pSlot, PERIODIC_BASE_ID, PERIODIC_MASK, enabled = true))
                logTx("filter[$pSlot] periodic 770/7F0", 0x34); Thread.sleep(20)
            }
            sendDvi(CMD_PROTO, byteArrayOf(0x02, 0x01)); Thread.sleep(20)  // enable networking (ON)
            clearReceive()
        }
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) {
            runCatching { sendDvi(CMD_PROTO, byteArrayOf(0x02, 0x00)) } // disable networking
            Thread.sleep(20)
            // Switch the protocol back to ELM (31 02 06 00) rather than a full 0x25 reset: on the VX the
            // reset re-enumerates the USB CDC port, which left the NEXT connect's writes failing (rc=-1).
            // If this switch isn't honoured the VX just stays in DVI — open() now probes for that first.
            runCatching { sendDvi(CMD_PROTO, byteArrayOf(0x06, 0x00)) }
            running = false
            reader?.join(300)
            reader = null
            runCatching { io?.close() }
            io = null
            clearReceive()
        }
    }

    /**
     * Fallback use only: stop the reader thread but DO NOT close the byte pipe, so [ObdxVxLink] can hand
     * the same already-open USB/Bluetooth connection to the ELM path. Reopening the port after a failed
     * DVI attempt is what left every write failing with rc=-1.
     */
    fun stopReaderKeepPipe() {
        running = false
        reader?.join(300)
        reader = null
        io = null // relinquish the pipe without closing it
    }

    override suspend fun send(frame: CanFrame) {
        withContext(Dispatchers.IO) {
            val data = byteArrayOf(
                (frame.id ushr 24).toByte(), (frame.id ushr 16).toByte(),
                (frame.id ushr 8).toByte(), frame.id.toByte(),
            ) + frame.data
            write(encode(CMD_SEND, data))
            trafficListener?.invoke("TX  $frame")
        }
    }

    override suspend fun receive(timeoutMs: Long): CanFrame? =
        withTimeoutOrNull(timeoutMs) { frames.receive() }

    override fun clearReceive() {
        while (frames.tryReceive().isSuccess) { /* drain */ }
    }

    override val supportsPeriodicStream: Boolean get() = true

    override suspend fun receivePeriodic(timeoutMs: Long): CanFrame? =
        withTimeoutOrNull(timeoutMs) { periodicFrames.receive() }

    override fun clearPeriodic() {
        while (periodicFrames.tryReceive().isSuccess) { /* drain */ }
    }

    override suspend fun setSniffAll(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            sniffing = enabled
            while (sniffFrames.tryReceive().isSuccess) { /* drain */ }
            if (useHardwareFilter) {
                val passAllSlot = acceptIds.size + 1
                // Disable networking while updating hardware filters, then re-enable (matches open()).
                sendDvi(CMD_PROTO, byteArrayOf(0x02, 0x00)); Thread.sleep(15)
                try {
                    write(filterFrame(passAllSlot, id = 0, mask = 0, enabled = enabled))
                    logTx("filter[$passAllSlot] passAll=$enabled", 0x34); Thread.sleep(15)
                } finally {
                    runCatching {
                        sendDvi(CMD_PROTO, byteArrayOf(0x02, 0x01))
                        Thread.sleep(15)
                    }
                }
            }
        }
    }

    override suspend fun receiveSniffed(timeoutMs: Long): CanFrame? =
        withTimeoutOrNull(timeoutMs) { sniffFrames.receive() }

    // ---- internals ------------------------------------------------------------------

    @Synchronized
    private fun write(bytes: ByteArray) {
        val p = io ?: throw IOException("DVI adapter is not open")
        p.write(bytes)
    }

    private fun sendDvi(command: Int, data: ByteArray) {
        write(encode(command, data))
        logTx(data.toHex(), command)
    }

    private fun writeAscii(text: String) {
        write(text.toByteArray(Charsets.US_ASCII))
        trafficListener?.invoke("DVI>  ${text.trim()}")
    }

    private fun logTx(data: String, command: Int) {
        trafficListener?.invoke("DVI>  %02X %s".format(command, data))
    }

    /** A handshake milestone, shown in the traffic console when it's on. */
    private fun diag(msg: String) {
        trafficListener?.invoke(msg)
    }

    /** Wait up to [timeoutMs] for the reader to parse any well-formed DVI frame. */
    private fun awaitAnyFrame(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (sawFrame) return true
            Thread.sleep(10)
        }
        return sawFrame
    }

    private fun startReader() {
        running = true
        rx.reset()
        reader = Thread {
            val buf = ByteArray(8192)
            while (running) {
                val p = io ?: break
                val n = try {
                    p.read(buf, 100)
                } catch (e: IOException) {
                    if (running) trafficListener?.invoke("DVI read error: ${e.message}")
                    break
                }
                // Never let garbled bytes stop the reader or crash the app.
                try {
                    if (n > 0) parse(buf, n)
                } catch (e: Exception) {
                    rx.reset()
                    trafficListener?.invoke("Ignored garbled DVI data (${e.javaClass.simpleName})")
                }
            }
        }.apply {
            isDaemon = true
            name = "obdx-dvi-reader"
            start()
        }
    }

    /**
     * Append [n] new bytes and pull out every complete frame. A frame is `[cmd][len][data*len][chk]`,
     * so it is `len + 3` bytes long; on a checksum mismatch we drop one byte and resync (as gocan does).
     */
    private fun parse(bytes: ByteArray, n: Int) {
        rx.write(bytes, 0, n)
        val arr = rx.toByteArray()
        var pos = 0
        while (arr.size - pos >= 3) {
            val len = arr[pos + 1].toInt() and 0xFF
            // A real DVI frame never carries more than a CAN frame's worth of data (4-byte id + 8 payload).
            // A larger "length" means this byte isn't a frame header — it's an ASCII ack ('O'/'K'/'T'/'>'…)
            // from the ELM->DVI switch sitting ahead of the binary reply. Drop one byte and resync, instead
            // of stalling forever waiting for a frame that long (that stall is what blocked DVI detection).
            if (len > MAX_FRAME_DATA) { pos += 1; continue }
            val total = len + 3
            if (arr.size - pos < total) break
            val cmd = arr[pos].toInt() and 0xFF
            val data = arr.copyOfRange(pos + 2, pos + 2 + len)
            val chk = arr[pos + total - 1].toInt() and 0xFF
            if (checksum(cmd, data) == chk) {
                onFrame(cmd, data)
                pos += total
            } else {
                pos += 1 // resync
            }
        }
        rx.reset()
        if (pos < arr.size) rx.write(arr, pos, arr.size - pos)
    }

    private fun onFrame(command: Int, data: ByteArray) {
        sawFrame = true
        val listener = trafficListener // non-null only when "Show raw traffic" is on
        if (command == CMD_RECV && data.size in 4..12) {
            val id = (data.u(0) shl 24) or (data.u(1) shl 16) or (data.u(2) shl 8) or data.u(3)
            val payload = data.copyOfRange(4, data.size)
            // Software id filter: deliver only diagnostic responses. Logged either way (when traffic is on)
            // so a reply on an unexpected id is visible instead of silently dropped.
            val isPeriodic = isPeriodicId(id)
            val accepted = id in acceptIds
            if (isPeriodic) {
                periodicFrames.trySend(CanFrame(id, payload))
            } else {
                listener?.invoke("RX  %03X  %s%s".format(id, payload.toHex(), if (accepted) "" else "  (not in log set — dropped)"))
                if (accepted) frames.trySend(CanFrame(id, payload))
            }
            if (sniffing) sniffFrames.trySend(CanFrame(id, payload))
        } else {
            // A non-CAN DVI frame: a config ack, info reply, or an error/status frame from the adapter.
            listener?.invoke("DVI<  %02X %s".format(command, data.toHex()))
        }
    }
}

/**
 * The OBDX Pro VX, preferring native DVI (fast) and falling back to ELM text mode if the VX doesn't speak
 * DVI. DVI is additive: this never regresses the proven ELM path — a VX that fails the DVI probe simply
 * logs over ELM as before. Works over the USB cable ([usb]) and over classic Bluetooth ([bluetooth]).
 *
 * Writing a tune stays **wired-only**: the USB link allows it (trusted cable, like [Elm327Link.usb]); the
 * Bluetooth link never does (a dropped radio link mid-write can brick an ECU), though it may still read
 * the ROM, exactly as [Elm327Link.obdxVx] does today.
 */
class ObdxVxLink private constructor(
    override val wired: Boolean,
    private val allowWriteTunes: Boolean,
    override val canReadRom: Boolean,
    private val baseName: String,
    private val pipeOpener: () -> ElmIo,
) : EcuLink {

    companion object {
        /** VX over a USB cable: logging, ROM read and (in native DVI mode) tune write. */
        fun usb(usb: UsbManager, driver: UsbSerialDriver): ObdxVxLink = ObdxVxLink(
            wired = true, allowWriteTunes = true, canReadRom = true, baseName = "OBDX Pro VX (USB)",
            pipeOpener = { openUsbSerialElm(usb, driver, baud = 115200) },
        )

        /** VX over classic Bluetooth: logging and ROM read only — never a tune write (wireless). */
        @SuppressLint("MissingPermission") // the connect screen asks for Bluetooth permission first
        fun bluetooth(device: BluetoothDevice): ObdxVxLink = ObdxVxLink(
            wired = false, allowWriteTunes = false, canReadRom = true, baseName = "OBDX Pro VX (Bluetooth)",
            pipeOpener = { openBluetooth(device) },
        )
    }

    @Volatile private var delegate: EcuLink? = null
    @Volatile private var mode: String? = null
    @Volatile private var listener: ((String) -> Unit)? = null

    /**
     * Names the mode that actually connected, so the Connect screen's "Interface" row shows at a glance
     * whether logging is on the fast DVI path or fell back to ELM — no need to watch the traffic console.
     */
    override val displayName: String get() = mode?.let { "OBDX Pro VX · $it" } ?: baseName
    override val canWriteTunes: Boolean get() = delegate?.canWriteTunes ?: allowWriteTunes
    override val singleFrameReadsOnly: Boolean get() = delegate?.singleFrameReadsOnly ?: false
    override val lastTiming: com.raytunes.protocol.IsoTpTiming? get() = delegate?.lastTiming

    override var trafficListener: ((String) -> Unit)?
        get() = listener
        set(value) {
            listener = value
            delegate?.trafficListener = value
        }

    override suspend fun open() {
        // Open the USB/Bluetooth port ONCE and share it. The DVI attempt and the ELM fallback both drive
        // this same pipe — the port is never closed and reopened mid-connect, which is what left writes
        // failing with rc=-1 after a failed DVI probe.
        val pipe = withContext(Dispatchers.IO) { pipeOpener() }
        var handedOff = false
        try {
            // Try native DVI first. A wired DVI link may write tunes; a Bluetooth one never may.
            val dviTransport = ObdxDviTransport.over(pipe, "$baseName DVI")
            dviTransport.trafficListener = listener
            val dvi = CanLink(dviTransport, wired = wired)
            try {
                dvi.open()
                delegate = dvi
                mode = "DVI mode (fast)"
                handedOff = true
                listener?.invoke("OBDX Pro VX: connected in native DVI mode (fast logging).")
                return
            } catch (e: CancellationException) {
                dviTransport.stopReaderKeepPipe()
                throw e
            } catch (e: Exception) {
                listener?.invoke("OBDX Pro VX: DVI mode unavailable (${e.message}). Falling back to ELM mode.")
                dviTransport.stopReaderKeepPipe() // stop the DVI reader but keep the port open for ELM
            }
            // Fall back to the proven ELM path over the SAME open pipe (no tune writes in ELM mode).
            val elm = Elm327Link.over(pipe, baseName, canWriteTunes = false, canReadRom = canReadRom, wired = wired)
            elm.trafficListener = listener
            elm.open()
            delegate = elm
            mode = "ELM mode (fallback)"
            handedOff = true
            listener?.invoke("OBDX Pro VX: connected in ELM mode.")
        } finally {
            // If neither path took ownership, the port would leak — close it.
            if (!handedOff) runCatching { pipe.close() }
        }
    }

    override suspend fun close() {
        delegate?.close()
        delegate = null
        mode = null
    }

    override suspend fun request(txId: Int, rxId: Int, payload: ByteArray, timeoutMs: Long): ByteArray =
        link().request(txId, rxId, payload, timeoutMs)

    override suspend fun receive(txId: Int, rxId: Int, timeoutMs: Long): ByteArray =
        link().receive(txId, rxId, timeoutMs)

    override suspend fun receiveRawFrame(rxId: Int, timeoutMs: Long): CanFrame? =
        delegate?.receiveRawFrame(rxId, timeoutMs)

    override suspend fun setSniffAll(enabled: Boolean) {
        delegate?.setSniffAll(enabled)
    }

    override suspend fun receiveSniffedFrame(timeoutMs: Long): CanFrame? =
        delegate?.receiveSniffedFrame(timeoutMs)

    override val supportsPeriodicStream: Boolean get() = delegate?.supportsPeriodicStream ?: false

    override suspend fun receivePeriodicFrame(timeoutMs: Long): CanFrame? =
        delegate?.receivePeriodicFrame(timeoutMs)

    override fun clearPeriodicFrames() {
        delegate?.clearPeriodicFrames()
    }

    override suspend fun sendUnacknowledged(txId: Int, rxId: Int, payload: ByteArray) =
        link().sendUnacknowledged(txId, rxId, payload)

    private fun link(): EcuLink = delegate ?: throw IOException("OBDX Pro VX is not connected")
}
