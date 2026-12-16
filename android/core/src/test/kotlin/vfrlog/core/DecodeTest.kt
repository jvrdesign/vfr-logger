package vfrlog.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Mirrors tests/test_core.py Decode, Ram (decode kinds) and Bits cases. */
class DecodeTest {
    init { Example.install() }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun fields(t: Table) = t.fields.associateBy { it.name }

    @Test
    fun t16Fields() {
        val d = ByteArray(26)
        d[0] = 0x0B; d[1] = 0xB8.toByte()   // 3000 rpm
        d[12] = 125                          // 85 C
        d[19] = 138.toByte()                 // 13.8 V
        d[20] = 97                           // km/h
        d[23] = (0x80 + 30).toByte()         // 15 deg (x/2-64)
        val f = fields(Tables.T16)
        assertEquals(3000.0, f.getValue("rpm").value(d))
        assertEquals(85.0, f.getValue("ect").value(d))
        assertEquals(13.8, f.getValue("batt").value(d)!!, 1e-9)
        assertEquals(97.0, f.getValue("speed").value(d))
        assertEquals(15.0, f.getValue("ign").value(d))
        assertNull(f.getValue("ign").value(d.copyOf(10)))   // short table -> null, not crash
    }

    @Test
    fun ramDecodeKinds() {
        assertEquals(-1234L, RamVar("g", "s32", 0xFFFFA020L, "s32").decode(listOf(bytes(0xFF, 0xFF), bytes(0xFB, 0x2E))))
        assertEquals(-128L, RamVar("g", "s16", 0xFFFFA010L, "s16").decode(listOf(bytes(0xFF, 0x80))))
        assertEquals(1L, RamVar("g", "u8", 0xFFFFA001L, "u8").decode(listOf(bytes(0x01, 0x99))))
        val last = RamVar("g", "last", 0xFFFFBFFFL, "u8")   // only reachable as 2nd byte
        assertEquals(listOf(0xFFFFBFFEL to 1), last.readPlan())
        assertEquals(0x22L, last.decode(listOf(bytes(0x11, 0x22))))
        assertFailsWith<IllegalArgumentException> { RamVar("g", "io", 0xFFFFC000L, "u16") }
    }

    @Test
    fun allDefinedVarsValid() {
        assertTrue(RamVars.ALL.size > 20)
        for (v in RamVars.ALL) for ((a, _) in v.readPlan()) assertTrue(a in 0xFFFF0000L..0xFFFFBFFEL, v.key)
    }

    @Test
    fun d1Bits() {
        val f = fields(Tables.TD1)
        val d = bytes(0b011, 0, 0b100000, 0, 0b1101, 1)
        assertEquals(1.0, f.getValue("clutch").value(d))
        assertEquals(1.0, f.getValue("sidestand").value(d))
        assertEquals(0.0, f.getValue("sw_unknown").value(d))
        assertEquals(1.0, f.getValue("neutral").value(d))
        assertEquals(1.0, f.getValue("status_b3").value(d))
        assertEquals(1.0, f.getValue("fan").value(d))
    }

    @Test
    fun d1Gear() {
        val f = fields(Tables.TD1)
        val g = f.getValue("gear")
        val cases = mapOf(0x01 to "1", 0x02 to "2", 0x04 to "3", 0x08 to "4", 0x10 to "5", 0x80 to "6",
            0x20 to "N", 0x21 to "N",   // neutral wins, as in SetGlobalGearVal
            0x00 to "--")               // between gears
        for ((byte, want) in cases) {
            val d = bytes(0, 0, byte, 0, 0, 0)
            assertEquals(want, g.text(d), Integer.toHexString(byte))
            assertEquals(byte, f.getValue("gear_bits").raw(d))   // raw kept for logging
        }
        assertEquals(5.0, g.value(bytes(0, 0, 0x10, 0, 0, 0)))
    }

    @Test
    fun fmtMatchesPython() {
        // Cases where String.format would differ from Python's "%" operator.
        assertEquals("2", Fmt.format("%.0f", 2.5))        // half-even on exact ties
        assertEquals("4", Fmt.format("%.0f", 3.5))
        assertEquals("0.12", Fmt.format("%.2f", 0.125))   // exact binary tie -> even
        assertEquals("-0.0", Fmt.format("%.1f", -0.04))   // sign kept
        assertEquals("0A", Fmt.format("%02X", 10.0))
        assertEquals(2L, Fmt.pyRound(2.5))
    }
}
