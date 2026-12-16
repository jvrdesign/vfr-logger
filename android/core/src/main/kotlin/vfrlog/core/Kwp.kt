package vfrlog.core

/**
 * Honda K-line (KWP-style) framing and request/response client.
 * Port of vfrlog/kwp.py.
 *
 * Frame: [type, total_len, data..., checksum]; sum of all bytes == 0 mod 256.
 * Reply type = request type & 0x0F (0x72 -> 0x02, 0xFE -> 0x0E).
 * The KKL adapter echoes our own bytes back when powered; echo is
 * auto-detected per transaction and logged.
 */
object Kwp {
    const val RAM_FIRST = 0xFFFF0000L            // 0x27 offsets are relative to this
    const val RAM_LAST_READ_START = 0xFFFFBFFEL  // the ECU does not answer above this

    fun checksum(data: ByteArray, len: Int = data.size): Int {
        var total = 0
        for (i in 0 until len) total += data[i].toInt() and 0xFF
        return (-total) and 0xFF
    }

    fun buildFrame(msgType: Int, payload: IntArray): ByteArray {
        val frame = ByteArray(payload.size + 3)
        frame[0] = msgType.toByte()
        frame[1] = (payload.size + 3).toByte()
        for (i in payload.indices) frame[2 + i] = payload[i].toByte()
        frame[frame.size - 1] = checksum(frame, frame.size - 1).toByte()
        return frame
    }

    fun hexs(data: ByteArray): String = data.joinToString(" ") { Fmt.s("%02X", it.toInt() and 0xFF) }
}

/** Unsigned byte at index i. */
fun ByteArray.u(i: Int): Int = this[i].toInt() and 0xFF

enum class EchoMode { AUTO, ON, OFF }

class KwpException(msg: String) : Exception(msg)

class Reply(
    val msgType: Int,
    val data: ByteArray,               // bytes between length and checksum
    val raw: ByteArray,                // whole reply frame
    val timing: Map<String, Double>,   // ms values
)

class KwpClient(
    private val t: Transport,
    var echoMode: EchoMode = EchoMode.AUTO,
    private val echoTimeoutS: Double = 0.100,
    private val replyTimeoutS: Double = 0.250,
    val clock: Clock = Clock,
) {
    private val log = Logger("kwp")

    /** Last observed: true / false / null (unknown). */
    var echoSeen: Boolean? = null
        private set

    val stats = linkedMapOf(
        "tx" to 0, "ok" to 0, "timeout" to 0, "bad_checksum" to 0,
        "bad_reply" to 0, "echo_mismatch" to 0, "junk_bytes" to 0,
    )

    private fun count(key: String, n: Int = 1) { stats[key] = stats.getValue(key) + n }

    // ---- core transaction ------------------------------------------------
    /** Send one request and return a validated Reply, or throw KwpException. */
    fun transact(msgType: Int, payload: IntArray, label: String = ""): Reply {
        val frame = Kwp.buildFrame(msgType, payload)
        val expectType = msgType and 0x0F
        val junk = t.purgeRx()
        if (junk.isNotEmpty()) {
            count("junk_bytes", junk.size)
            log.w("$label: dropped ${junk.size} stale RX bytes before TX: ${Kwp.hexs(junk)}")
        }
        count("tx")
        val t0 = clock.mono()
        t.write(frame)
        log.d { "$label TX: ${Kwp.hexs(frame)}" }

        // 1) echo handling
        val timing = linkedMapOf<String, Double>()
        var head: ByteArray
        if (echoMode != EchoMode.OFF) {
            // Wait long enough for either the echo or (no-echo case) the reply's first byte.
            val first = t.read(1, echoTimeoutS + replyTimeoutS)
            if (first.isEmpty()) fail("timeout", label, "no byte at all after TX (no echo, no reply)", frame, first, t0)
            if (first.u(0) == frame.u(0) && frame.u(0) != expectType) {
                val echo = first + t.read(frame.size - 1, echoTimeoutS)
                timing["echo_ms"] = (clock.mono() - t0) * 1000.0
                if (!echo.contentEquals(frame)) {
                    count("echo_mismatch")
                    fail("echo_mismatch", label, "echo differs from TX (bus collision / noise)", frame, echo, t0)
                }
                if (echoSeen != true) log.i("echo detected: adapter returns our TX bytes")
                echoSeen = true
                head = ByteArray(0)
            } else {
                if (echoMode == EchoMode.ON) {
                    fail("bad_reply", label, Fmt.s("echo expected but first byte is 0x%02X", first.u(0)), frame, first, t0)
                }
                if (echoSeen != false) log.i(Fmt.s("no echo: first RX byte 0x%02X is not our TX type", first.u(0)))
                echoSeen = false
                head = first
            }
        } else {
            head = ByteArray(0)
        }

        // 2) reply header (type + length)
        head += t.read(2 - head.size, replyTimeoutS)
        timing["first_reply_ms"] = (clock.mono() - t0) * 1000.0
        if (head.size < 2) fail("timeout", label, "reply header incomplete", frame, head, t0)
        val rtype = head.u(0)
        val rlen = head.u(1)
        if (rtype != expectType) {
            fail("bad_reply", label, Fmt.s("reply type 0x%02X, expected 0x%02X", rtype, expectType),
                frame, head + t.read(64, 0.02), t0)
        }
        if (rlen < 3) fail("bad_reply", label, "reply length $rlen too small", frame, head, t0)

        // 3) body
        val raw = head + t.read(rlen - 2, replyTimeoutS)
        timing["total_ms"] = (clock.mono() - t0) * 1000.0
        if (raw.size < rlen) fail("timeout", label, "reply body incomplete (${raw.size}/$rlen)", frame, raw, t0)
        if (Kwp.checksum(raw, raw.size - 1) != raw.u(raw.size - 1)) {
            count("bad_checksum")
            fail("bad_checksum", label, "checksum mismatch", frame, raw, t0)
        }
        count("ok")
        log.d {
            "$label RX: ${Kwp.hexs(raw)} (echo=${pyBool(echoSeen)}, " +
                timing.entries.joinToString(", ") { Fmt.s("%s=%.1f", it.key, it.value) } + ")"
        }
        return Reply(rtype, raw.copyOfRange(2, raw.size - 1), raw, timing)
    }

    private fun fail(kind: String, label: String, why: String, frame: ByteArray, got: ByteArray, t0: Double): Nothing {
        if (kind == "timeout" || kind == "bad_reply") count(kind)
        val ms = (clock.mono() - t0) * 1000.0
        val msg = Fmt.s("%s failed [%s] after %.1fms: %s | TX=%s | RX=%s", label, kind, ms, why, Kwp.hexs(frame), Kwp.hexs(got))
        log.e(msg)
        throw KwpException(msg)
    }

    // ---- requests (read-only set only; see BOUNDARIES.md) -----------
    fun ping(): Reply {
        val r = transact(0xFE, intArrayOf(0x72), "ping")
        if (!(r.data.size == 1 && r.data.u(0) == 0x72)) throw KwpException("unexpected ping reply ${Kwp.hexs(r.raw)}")
        return r
    }

    /** 72 71 <tbl>: whole table. Returns table bytes (empty if unsupported). */
    fun readTable(tableId: Int): ByteArray {
        val r = transact(0x72, intArrayOf(0x71, tableId), Fmt.s("tbl%02X", tableId))
        if (r.data.size < 2 || r.data.u(0) != 0x71 || r.data.u(1) != tableId) {
            throw KwpException(Fmt.s("table %02X: unexpected reply %s", tableId, Kwp.hexs(r.raw)))
        }
        return r.data.copyOfRange(2, r.data.size)
    }

    /**
     * 27 06 00 <offHi> <offLo>: two bytes from RAM 0xFFFF0000 + offset.
     *
     * The selector (third byte) is fixed to 0x00, the plain RAM read, and never
     * taken from the caller. Addresses that get no reply are refused before sending.
     */
    fun readRam(address: Long): ByteArray {
        require(address in Kwp.RAM_FIRST..Kwp.RAM_LAST_READ_START) {
            Fmt.s("RAM address 0x%08X outside 0x%08X..0x%08X", address, Kwp.RAM_FIRST, Kwp.RAM_LAST_READ_START)
        }
        val off = (address - Kwp.RAM_FIRST).toInt()
        val r = transact(0x27, intArrayOf(0x00, (off shr 8) and 0xFF, off and 0xFF), Fmt.s("ram%04X", off))
        if (r.data.size != 2) throw KwpException(Fmt.s("ram %04X: unexpected reply %s", off, Kwp.hexs(r.raw)))
        return r.data
    }

    /** 72 72 <tbl> <off> <cnt>: count 1..32, zero-padded past table end. */
    fun readWindow(tableId: Int, offset: Int, count: Int): ByteArray {
        val r = transact(0x72, intArrayOf(0x72, tableId, offset, count), Fmt.s("win%02X@%d+%d", tableId, offset, count))
        if (r.data.size < 3 || r.data.u(0) != 0x72 || r.data.u(1) != tableId || r.data.u(2) != offset) {
            throw KwpException(Fmt.s("window %02X: unexpected reply %s", tableId, Kwp.hexs(r.raw)))
        }
        return r.data.copyOfRange(3, r.data.size)
    }
}

/** Python's str(bool/None), so log lines match the PC log (log2csv parses them). */
fun pyBool(b: Boolean?): String = when (b) { true -> "True"; false -> "False"; null -> "None" }
