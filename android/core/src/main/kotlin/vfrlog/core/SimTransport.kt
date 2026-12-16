package vfrlog.core

import kotlin.math.sin

/**
 * Simulated ECU + adapter for tests and for trying the app without a bike.
 * Port of vfrlog/sim.py. Behaves like the stock image: supported
 * tables reply with data, unsupported with an empty reply, echo on.
 */
class SimTransport(
    override val name: String = "SIM",
    private val echo: Boolean = true,
    private val replyDelayS: Double = 0.005,
    private val ram: Map<Long, Int> = emptyMap(),      // address -> byte for custom variables (Variables.sim)
    private val clock: Clock = Clock,
) : Transport {
    /** What is broken at the moment. */
    enum class Fault {
        ECU_OFF,         // ignition off: adapter fine, no replies, link lost
        NO_12V,          // K-line side unpowered: RXD stuck low
        NOT_FOLLOWING,   // K-line pulled up but not driven: RXD stuck high
        UNPLUGGED,       // no adapter
    }

    companion object {
        /** The ECU drops a silent link after this, and only then accepts a wake. */
        const val LINK_TIMEOUT_S = 5.5
    }

    var fault: Fault? = null
    private var heard = Double.NEGATIVE_INFINITY       // time of the last request the ECU took

    /** Tests: time of every wake. */
    val wakes = mutableListOf<Double>()

    private var rx = ByteArray(0)
    private var readyAt = 0.0
    private var opened = false
    private var awake = false
    var corruptNext = 0      // tests: number of replies to corrupt
    var dropNext = 0         // tests: number of replies to drop
    private val t0 = clock.wall()

    /** Tests: every frame written, in order. */
    val sent = mutableListOf<ByteArray>()

    private fun checkPlugged() {
        if (fault == Fault.UNPLUGGED) throw TransportException("simulated adapter is unplugged")
    }

    override fun open() {
        checkPlugged()
        opened = true
    }

    override fun close() { opened = false }
    override fun isOpen() = opened

    override fun wake(lowS: Double, highS: Double): WakeResult {
        checkPlugged()
        val now = clock.mono()
        wakes.add(now)
        if (fault == null && now - heard >= LINK_TIMEOUT_S) {
            awake = true
            heard = now
        }
        val (low, high) = when (fault) {
            Fault.NO_12V -> 0xFC to 0xFD
            Fault.NOT_FOLLOWING -> 0xFE to 0xFF
            else -> 0xFC to 0xFF
        }
        return WakeResult(lowS * 1000, highS * 1000, 0.0, low, high)
    }

    override fun pins() = 0xFF

    override fun purgeRx(): ByteArray {
        val junk = rx
        rx = ByteArray(0)
        return junk
    }

    override fun write(data: ByteArray) {
        sent.add(data.copyOf())
        checkPlugged()
        if (fault == Fault.NO_12V || fault == Fault.NOT_FOLLOWING) return      // not even the echo comes back
        if (echo) rx += data
        val now = clock.mono()
        if (fault == Fault.ECU_OFF || now - heard > LINK_TIMEOUT_S) awake = false
        var reply = (if (awake) respond(data) else null) ?: return
        heard = now
        if (dropNext > 0) {
            dropNext -= 1
            return
        }
        if (corruptNext > 0) {
            corruptNext -= 1
            reply = reply.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        }
        readyAt = clock.mono() + replyDelayS
        rx += reply
    }

    override fun read(n: Int, timeoutS: Double): ByteArray {
        // Echo bytes are immediate; reply bytes appear after replyDelayS.
        val deadline = clock.mono() + timeoutS
        while (rx.size < n && clock.mono() < deadline) clock.sleep(0.001)
        if (clock.mono() < readyAt) clock.sleep(maxOf(0.0, minOf(readyAt, deadline) - clock.mono()))
        val k = minOf(n, rx.size)
        val out = rx.copyOf(k)
        rx = rx.copyOfRange(k, rx.size)
        return out
    }

    // ---- fake ECU --------------------------------------------------------
    private fun respond(frame: ByteArray): ByteArray? {
        if (Kwp.checksum(frame, frame.size - 1) != frame.u(frame.size - 1)) return null
        if (frame.u(0) == 0xFE && frame.u(2) == 0x72) return Kwp.buildFrame(0x0E, intArrayOf(0x72))
        if (frame.u(0) == 0x27 && frame.u(1) == 0x06 && frame.u(2) == 0x00) {
            val addr = 0xFFFF0000L + (frame.u(3) shl 8) + frame.u(4)
            if (addr >= 0xFFFFBFFFL) return null                 // ECU stays silent out of range
            return Kwp.buildFrame(0x07, intArrayOf(ramByte(addr), ramByte(addr + 1)))
        }
        if (frame.u(0) == 0x72 && frame.u(2) == 0x71) {
            val tid = frame.u(3)
            return Kwp.buildFrame(0x02, intArrayOf(0x71, tid) + table(tid).map { it.toInt() and 0xFF })
        }
        return null
    }

    /** Fake RAM: a few stock variables, the "sim" values of a .vfrvars file, everything else 0. */
    private fun ramByte(addr: Long): Int {
        val t = clock.wall() - t0
        val spd = ((100 + 5 * sin(t)) * 128).toLong()            // VSS counts
        val words = mapOf(
            0xFFFF2472L to 4000L,                                 // rpm
            0xFFFF24C8L to spd,
        )
        for ((base, v) in words) if (addr >= base && addr < base + 2) return ((v shr (8 * (1 - (addr - base)).toInt())) and 0xFF).toInt()
        if (addr == 0xFFFF2046L) return if (sin(t) > 0) 1 else 0  // map_sel_tps
        return ram[addr] ?: 0
    }

    private fun table(tid: Int): ByteArray {
        val t = clock.wall() - t0
        fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        return when (tid) {
            0x00 -> b(0x01, 0x01, 0x19, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00)
            0x16 -> {
                val rpm = (3000 + 2000 * sin(t)).toInt()
                val d = IntArray(26)
                d[0] = rpm shr 8; d[1] = rpm and 0xFF
                d[2] = 40; d[3] = 20; d[4] = 30; d[5] = 30
                d[6] = 50; d[7] = 200; d[8] = 25; d[9] = 25; d[10] = 60
                d[11] = 40; d[12] = 125          // ECT 85 C
                d[13] = 160; d[14] = 65          // IAT 25 C
                d[15] = 90; d[16] = 45           // MAP 45 kPa
                d[17] = 0xFF; d[18] = 0xFF
                d[19] = 138                      // 13.8 V
                d[20] = (60 + 40 * sin(t / 3)).toInt()
                d[21] = 0x05; d[22] = 0x00       // ~5.2 ms
                d[23] = 0x80 + 30                // 15 deg
                b(*d)
            }
            0x21 -> b(115, 128, 1, 20, 127, 1)
            0xD0 -> {
                val d = IntArray(20)
                d[1] = 12; d[2] = 14; d[3] = 0; d[4] = 2
                d[5] = 100; d[6] = 90; d[7] = 40
                d[11] = 0x03; d[12] = 0x20
                d[19] = 180
                b(*d)
            }
            0xD1 -> b(0b001, 0, 0b100, 0, 0b0101, 0)
            0x66 -> ByteArray(26)
            0x71 -> ByteArray(6)
            else -> ByteArray(0)
        }
    }
}
