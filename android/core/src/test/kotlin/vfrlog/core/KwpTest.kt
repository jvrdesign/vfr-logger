package vfrlog.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Mirrors tests/test_core.py Framing, Client and Ram (frame/range) cases. */
class KwpTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun client(echo: Boolean = true): Pair<SimTransport, KwpClient> {
        val t = SimTransport(echo = echo, ram = Example.VARIABLES.sim)
        t.open()
        t.wake()
        return t to KwpClient(t, echoTimeoutS = 0.05, replyTimeoutS = 0.05)
    }

    @Test
    fun knownFrames() {
        // Known frames: ping FE 04 72 8C -> 0E 04 72 7C
        assertContentEquals(bytes(0xFE, 0x04, 0x72, 0x8C), Kwp.buildFrame(0xFE, intArrayOf(0x72)))
        assertContentEquals(bytes(0x0E, 0x04, 0x72, 0x7C), Kwp.buildFrame(0x0E, intArrayOf(0x72)))
        val f = Kwp.buildFrame(0x72, intArrayOf(0x71, 0x16))
        assertContentEquals(bytes(0x72, 0x05, 0x71, 0x16), f.copyOf(4))
        assertEquals(0, f.sumOf { it.toInt() and 0xFF } and 0xFF)
    }

    @Test
    fun pingWithAndWithoutEcho() {
        for (echo in listOf(true, false)) {
            val (_, c) = client(echo)
            c.ping()
            assertEquals(echo, c.echoSeen)
        }
    }

    @Test
    fun readTable16() {
        val (_, c) = client()
        assertEquals(26, c.readTable(0x16).size)
    }

    @Test
    fun unsupportedTableIsEmpty() {
        val (_, c) = client()
        assertEquals(0, c.readTable(0x10).size)
    }

    @Test
    fun badChecksum() {
        val (t, c) = client()
        t.corruptNext = 1
        assertFailsWith<KwpException> { c.readTable(0x16) }
        assertEquals(1, c.stats["bad_checksum"])
        assertEquals(26, c.readTable(0x16).size)   // recovers next frame
    }

    @Test
    fun timeout() {
        val (t, c) = client()
        t.dropNext = 1
        assertFailsWith<KwpException> { c.ping() }
        assertEquals(1, c.stats["timeout"])
    }

    @Test
    fun echoOnModeRejectsMissingEcho() {
        val (_, c) = client(echo = false)
        c.echoMode = EchoMode.ON
        assertFailsWith<KwpException> { c.ping() }
    }

    @Test
    fun ramFrameFormat() {
        // Must be exactly 27 06 00 HH LL ck (selector 0x00 = plain RAM read).
        val (t, c) = client()
        c.readRam(0xFFFFA010L)
        assertContentEquals(bytes(0x27, 0x06, 0x00, 0xA0, 0x10), t.sent[0].copyOf(5))
        assertEquals(0, t.sent[0].sumOf { it.toInt() and 0xFF } and 0xFF)
    }

    @Test
    fun ramRangeRefusedBeforeSending() {
        val (t, c) = client()
        for (bad in listOf(0xFFFFBFFFL, 0xFFFFC000L, 0xFFFEFFFFL, 0x00001000L)) {
            assertFailsWith<IllegalArgumentException> { c.readRam(bad) }
        }
        assertEquals(0, c.stats["tx"])
        assertEquals(0, t.sent.size)
    }

    @Test
    fun ramJobAgainstSim() {
        val (_, c) = client()
        val ev = Jobs.ram(Example.VARIABLES.byKey.getValue("Demo (example)/demo_s32"), 0.0).action!!(c) as Event.Ram
        assertEquals(-1234L, ev.raw)
        val v = Example.VARIABLES.byKey.getValue("Demo (example)/demo_s16")
        val ev2 = Jobs.ram(v, 0.0).action!!(c) as Event.Ram
        assertEquals(100.0, v.value(ev2.raw))
    }
}
