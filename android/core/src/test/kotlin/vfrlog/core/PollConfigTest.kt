package vfrlog.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PollConfigTest {
    private val vars = Example.VARIABLES
    private val a = "Demo (example)/demo_u16"
    private val b = "Demo (example)/shared"

    @Test
    fun encodeDecodeRoundTrip() {
        val c = PollConfig(
            listOf(TableSetting(0x16, false, 0.0), TableSetting(0x21, true, 0.5),
                TableSetting(0xD0, false, 0.25), TableSetting(0xD1, true, 0.1)),
            ramEnabled = true, ramIntervalS = 0.0, ramKeys = listOf(a, b),
        )
        val text = c.encode()
        assertEquals("t16=0,0|t21=1,0.5|tD0=0,0.25|tD1=1,0.1|ram=1,0|keys=$a;$b", text)
        assertEquals(c, PollConfig.decode(text))
    }

    @Test
    fun decodeIsForgiving() {
        assertEquals(PollConfig.DEFAULT, PollConfig.decode(null))
        assertEquals(PollConfig.DEFAULT, PollConfig.decode(""))
        assertEquals(PollConfig.DEFAULT, PollConfig.decode("t16=1,abc|ram=x"))
        // missing parts keep their defaults; RAM keys are kept until normalized()
        val c = PollConfig.decode("t21=0,1|keys=$b;gone/away")
        assertEquals(TableSetting(0x21, false, 1.0), c.tables[1])
        assertEquals(PollConfig.DEFAULT.tables[0], c.tables[0])
        assertEquals(listOf(b, "gone/away"), c.ramKeys)
        assertEquals(listOf(b), c.normalized(vars).ramKeys)
        // negative intervals are clamped
        assertEquals(0.0, PollConfig.decode("ram=1,-3").ramIntervalS)
    }

    @Test
    fun presetsComeFromTheFile() {
        val c = PollConfig.DEFAULT.withPreset(vars.custom!!.presets[0])
        assertEquals(emptyList(), c.recordTables)
        assertEquals(listOf(a, b), c.recordRam)
        assertEquals(0.0, c.ramIntervalS)
        assertEquals(listOf("ram:$a", "ram:$b"), c.jobs(vars).map { it.name })
    }

    @Test
    fun selectionSurvivesWithoutTheFile() {
        val saved = PollConfig.DEFAULT.copy(ramKeys = listOf(a, "Ignition (stock)/ign_base_map")).encode()
        val c = PollConfig.decode(saved)
        assertEquals(listOf("Ignition (stock)/ign_base_map"), c.normalized(Variables.STOCK).ramKeys)
        assertEquals(2, c.normalized(vars).ramKeys.size)
    }

    @Test
    fun onlyAllowedRequestsCanBeBuilt() {
        // Every selectable variable reads inside the allowed RAM window with the fixed selector.
        val all = PollConfig.DEFAULT.copy(ramKeys = Example.VARIABLES.all.map { it.key })
        val sim = SimTransport()
        sim.wake(0.07, 0.13)
        val client = KwpClient(sim)
        for (j in all.jobs(vars)) j.action!!(client)
        assertTrue(sim.sent.size >= all.jobs(vars).size)
        for (frame in sim.sent) {
            val type = frame[0].toInt() and 0xFF
            assertTrue(type == 0x72 || type == 0x27 || type == 0xFE, "unexpected request type " + Kwp.hexs(frame))
            if (type == 0x27) assertEquals(0x00, frame[2].toInt() and 0xFF, "RAM selector " + Kwp.hexs(frame))
            if (type == 0x72) assertTrue((frame[2].toInt() and 0xFF) in listOf(0x71, 0x72), "table sub-function " + Kwp.hexs(frame))
        }
    }
}
