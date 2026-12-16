package vfr.logger

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.FtdiSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import vfrlog.core.Clock
import vfrlog.core.Fmt
import vfrlog.core.Logger
import vfrlog.core.Transport
import vfrlog.core.TransportException
import vfrlog.core.WakeResult
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * KKL cable (FT232R + Si9241A) over Android USB host, via usb-serial-for-android.
 * Android counterpart of vfrlog/transport.py (D2XX); the only file that touches USB.
 *
 * Reads: one background thread does blocking reads (timeout 0) into a buffer,
 * and read(n, timeout) waits on that buffer, like D2XX's getQueueStatus loop.
 * The library's read-with-timeout is not used: its source warns of data loss
 * with timeouts up to ~200 ms, and the KWP client uses 50-250 ms.
 *
 * Wake: FTDI vendor requests sent directly (the library has no bit-bang API):
 * SET_BITMODE 0x0B (value = mode << 8 | mask) and READ_PINS 0x0C, with
 * wIndex = port + 1 like the library's own FTDI requests.
 */
class UsbFtdiTransport(context: Context) : Transport {
    companion object {
        const val BAUD = 10400
        private const val SIO_SET_BITMODE = 0x0B
        private const val SIO_READ_PINS = 0x0C
        private const val BITMODE_RESET = 0x00          // back to normal UART mode
        private const val BITMODE_ASYNC_BITBANG = 0x01  // pins follow the bytes written
        private const val PIN_TXD = 0x01
        private const val REQ_OUT = UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_OUT
        private const val REQ_IN = UsbConstants.USB_TYPE_VENDOR or UsbConstants.USB_DIR_IN
        private const val CTRL_TIMEOUT_MS = 500
        private const val WRITE_TIMEOUT_MS = 500

        /** The first FTDI device the phone sees (a phone has one USB port, so at most one cable). */
        fun findCable(usb: UsbManager): UsbSerialDriver? =
            UsbSerialProber.getDefaultProber().findAllDrivers(usb).firstOrNull { it is FtdiSerialDriver }
    }

    private val log = Logger("transport")
    private val usb = context.getSystemService(UsbManager::class.java)
    private var conn: UsbDeviceConnection? = null
    private var port: UsbSerialPort? = null
    private var index = 1
    private var serial: String? = null

    override val name: String get() = serial ?: "FTDI cable"

    // RX buffer filled by the reader thread.
    private val lock = ReentrantLock()
    private val arrived = lock.newCondition()
    private var rx = ByteArray(4096)
    private var rxLen = 0
    @Volatile private var readerError: Throwable? = null
    @Volatile private var running = false
    private var reader: Thread? = null

    // ---- lifecycle -------------------------------------------------------
    override fun open() {
        val driver = findCable(usb) ?: throw TransportException(
            "no FTDI cable found (plugged in through the OTG adapter?)")
        val dev = driver.device
        log.i(Fmt.s("opening FTDI device=%s vid:pid=%04X:%04X product=%s", dev.deviceName, dev.vendorId, dev.productId, dev.productName))
        if (!usb.hasPermission(dev)) throw TransportException(
            "no USB permission for the cable. When plugging it in, pick VFR Logger and tick \"Always\" " +
            "so it reconnects by itself after a replug; or press Disconnect, then Connect, and allow access")
        val c = usb.openDevice(dev) ?: throw TransportException("cannot open USB device ${dev.deviceName}")
        val p = driver.ports[0]
        try {
            p.open(c)
        } catch (e: Exception) {
            c.close()
            throw TransportException("cannot open FTDI port: ${e.message}", e)
        }
        conn = c
        port = p
        index = p.portNumber + 1
        serial = try { dev.serialNumber } catch (_: SecurityException) { null }
        try {
            configure(p)
        } catch (e: Exception) {
            log.e("configure after open failed: $e")
            close()
            throw TransportException("FTDI $name opened but setup failed: ${e.message}", e)
        }
        startReader(p)
    }

    private fun configure(p: UsbSerialPort) {
        setBitMode(0x00, BITMODE_RESET)
        p.setParameters(BAUD, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        p.setFlowControl(UsbSerialPort.FlowControl.NONE)
        val ftdi = p as? FtdiSerialDriver.FtdiSerialPort
        ftdi?.setLatencyTimer(2)        // default 16 ms would dominate every transaction
        p.purgeHwBuffers(true, true)
        lock.withLock { rxLen = 0 }
        log.i("opened: serial=$serial latency=${ftdi?.latencyTimer}ms port=${p.portNumber} " +
            "android=${android.os.Build.VERSION.RELEASE}")
    }

    /** Leave the chip in UART mode and release it. Each step is tried on its own. */
    override fun close() {
        val p = port ?: return
        running = false
        try { setBitMode(0x00, BITMODE_RESET) } catch (e: Exception) { log.w("close: bitmode reset failed: $e") }
        try { p.purgeHwBuffers(true, true) } catch (e: Exception) { log.w("close: purge failed: $e") }
        port = null
        try {
            p.close()     // also closes the UsbDeviceConnection and ends the reader's pending read
            log.i("closed FTDI serial=$serial")
        } catch (e: Exception) {
            log.e("close: port close failed for serial=$serial: $e")
        }
        conn = null
        reader?.join(500)
        reader = null
    }

    override fun isOpen() = port != null

    // ---- reader thread ---------------------------------------------------
    private fun startReader(p: UsbSerialPort) {
        readerError = null
        running = true
        reader = Thread({
            val b = ByteArray(1024)   // multiple of the 64-byte packet size
            try {
                while (running) {
                    val n = p.read(b, 0)
                    if (n > 0) lock.withLock {
                        if (rxLen + n > rx.size) rx = rx.copyOf(maxOf(rx.size * 2, rxLen + n))
                        System.arraycopy(b, 0, rx, rxLen, n)
                        rxLen += n
                        arrived.signalAll()
                    }
                }
            } catch (e: Throwable) {
                if (running) {
                    readerError = e
                    log.e("USB read failed (cable unplugged?): $e")
                }
            } finally {
                lock.withLock { arrived.signalAll() }
            }
        }, "ftdi-rx").apply { isDaemon = true; start() }
    }

    private fun take(k: Int): ByteArray {
        val out = rx.copyOf(k)
        System.arraycopy(rx, k, rx, 0, rxLen - k)
        rxLen -= k
        return out
    }

    // ---- FTDI vendor requests -------------------------------------------
    private fun setBitMode(mask: Int, mode: Int) {
        val c = conn ?: throw IOException("not open")
        val r = c.controlTransfer(REQ_OUT, SIO_SET_BITMODE, (mode shl 8) or mask, index, null, 0, CTRL_TIMEOUT_MS)
        if (r < 0) throw IOException(Fmt.s("SET_BITMODE mode=0x%02X mask=0x%02X failed (%d)", mode, mask, r))
    }

    private fun readPins(): Int {
        val c = conn ?: throw IOException("not open")
        val b = ByteArray(1)
        val r = c.controlTransfer(REQ_IN, SIO_READ_PINS, 0, index, b, 1, CTRL_TIMEOUT_MS)
        if (r != 1) throw IOException("READ_PINS failed ($r)")
        return b[0].toInt() and 0xFF
    }

    private inline fun <T> io(what: String, f: () -> T): T = try {
        f()
    } catch (e: TransportException) {
        throw e
    } catch (e: Exception) {
        throw TransportException("$what: ${e.message ?: e.toString()}", e)
    }

    // ---- K-line wake -----------------------------------------------------
    /** Same sequence as Python D2xxTransport.wake(): TXD low lowS, high highS, then UART mode. */
    override fun wake(lowS: Double, highS: Double): WakeResult = io("wake") {
        val p = port ?: throw IOException("not open")
        val t0 = Clock.mono()
        setBitMode(PIN_TXD, BITMODE_ASYNC_BITBANG)
        p.write(byteArrayOf(0x00), WRITE_TIMEOUT_MS)
        val tLow = Clock.mono()
        Clock.sleep(0.005)
        val pinsLow = readPins()
        Clock.sleep(lowS - (Clock.mono() - tLow))
        p.write(byteArrayOf(0x01), WRITE_TIMEOUT_MS)
        val tHigh = Clock.mono()
        Clock.sleep(0.005)
        val pinsHigh = readPins()
        setBitMode(0x00, BITMODE_RESET)
        p.purgeHwBuffers(true, true)
        lock.withLock { rxLen = 0 }      // drop anything read while in bit-bang mode
        Clock.sleep(highS - (Clock.mono() - tHigh))
        val tEnd = Clock.mono()
        val w = WakeResult((tHigh - tLow) * 1000.0, (tEnd - tHigh) * 1000.0, (tLow - t0) * 1000.0, pinsLow, pinsHigh)
        log.i(Fmt.s("wake: low=%.1fms high=%.1fms setup=%.1fms pins(low)=0x%02X pins(high)=0x%02X",
            w.lowMs, w.highMs, w.setupMs, pinsLow, pinsHigh))
        w
    }

    // ---- byte I/O --------------------------------------------------------
    override fun write(data: ByteArray) = io("write") {
        val p = port ?: throw IOException("not open")
        p.write(data, WRITE_TIMEOUT_MS)
    }

    override fun read(n: Int, timeoutS: Double): ByteArray {
        val deadline = Clock.mono() + timeoutS
        lock.withLock {
            while (rxLen < n) {
                readerError?.let { throw TransportException("USB read failed: ${it.message ?: it}", it) }
                if (port == null) throw TransportException("read: not open")
                val left = deadline - Clock.mono()
                if (left <= 0) break
                arrived.await(maxOf(1L, (left * 1e6).toLong()), TimeUnit.MICROSECONDS)
            }
            return take(minOf(n, rxLen))
        }
    }

    override fun purgeRx(): ByteArray = io("purge") {
        val junk = lock.withLock { take(rxLen) }
        port?.purgeHwBuffers(false, true)
        junk
    }

    override fun pins(): Int = io("pins") { readPins() }

    override fun toString() = "UsbFtdiTransport($name)"
}
