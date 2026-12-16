package vfrlog.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PollConfigTest {
    init { Example.install() }

    private val long = "Demo (example)/demo_s32"     // s32: two RAM reads
    private val a = "Demo (example)/demo_u16"
    private val b = "Demo (example)/shared"

    @Test
    fun defaultsMatchGuiPy() {
        val d = PollConfig.DEFAULT
        assertEquals(listOf("tbl16@0.0", "tbl21@0.25", "tblD0@0.25", "tblD1@0.1"), d.jobs().map { "${it.name}@${it.intervalS}" })
        assertEquals(listOf(0x16, 0x21, 0xD0, 0xD1), d.recordTables)
        assertEquals(emptyList(), d.recordRam)
        // gui.py update_load() for TABLE_JOBS: 0.54264, one as-fast-as-possible job (0x16)
        val (load, fill) = d.lineLoad()
        assertEquals(0.54264, load, 1e-9)
        assertEquals(1, fill)
    }

    @Test
    fun ramSelectionJobsAndLayout() {
        val c = PollConfig.DEFAULT.copy(
            tables = PollConfig.DEFAULT.tables.map { it.copy(enabled = false) },
            ramIntervalS = 0.05, ramKeys = listOf(long, b, a, "nope/unknown", b),
        ).normalized()
        // RamVars.ALL order (gui.py tree order), unknown and duplicate keys dropped
        assertEquals(listOf(long, a, b), c.ramKeys)
        assertEquals(listOf("ram:$long", "ram:$a", "ram:$b"), c.jobs().map { it.name })
        assertTrue(c.jobs().all { it.intervalS == 0.05 })
        assertEquals(emptyList(), c.recordTables)
        assertEquals(listOf(long, a, b), c.recordRam)
        // gui.py: RAM_TXN_MS * reads / 50 ms over the three (demo_s32 needs two reads) = 1.8656
        val (load, fill) = c.lineLoad()
        assertEquals(1.8656, load, 1e-9)
        assertEquals(0, fill)
        // RAM switched off: no RAM jobs or columns, the selection is kept
        val off = c.copy(ramEnabled = false)
        assertEquals(emptyList(), off.jobs())
        assertEquals(emptyList(), off.recordRam)
        assertEquals(c.ramKeys, off.ramKeys)
    }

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
        // missing parts keep their defaults; unknown keys are dropped
        val c = PollConfig.decode("t21=0,1|keys=$b;gone/away")
        assertEquals(TableSetting(0x21, false, 1.0), c.tables[1])
        assertEquals(PollConfig.DEFAULT.tables[0], c.tables[0])
        assertEquals(listOf(b), c.ramKeys)
        // negative intervals are clamped
        assertEquals(0.0, PollConfig.decode("ram=1,-3").ramIntervalS)
    }

    @Test
    fun presetsComeFromTheFile() {
        val c = PollConfig.DEFAULT.withPreset(RamVars.custom!!.presets[0])
        assertEquals(emptyList(), c.recordTables)
        assertEquals(listOf(a, b), c.recordRam)
        assertEquals(0.0, c.ramIntervalS)
        assertEquals(listOf("ram:$a", "ram:$b"), c.jobs().map { it.name })
    }

    @Test
    fun selectionSurvivesWithoutTheFile() {
        val saved = PollConfig.DEFAULT.copy(ramKeys = listOf(a, "Ignition (stock)/ign_base_map")).encode()
        RamVars.install(null)
        try {
            assertEquals(listOf("Ignition (stock)/ign_base_map"), PollConfig.decode(saved).ramKeys)
        } finally {
            Example.install()
        }
        assertEquals(2, PollConfig.decode(saved).ramKeys.size)
    }

    @Test
    fun onlyAllowedRequestsCanBeBuilt() {
        // Every selectable variable reads inside the allowed RAM window with the fixed selector.
        val all = PollConfig.DEFAULT.copy(ramKeys = RamVars.ALL.map { it.key })
        val sim = SimTransport()
        sim.wake(0.07, 0.13)
        val client = KwpClient(sim)
        for (j in all.jobs()) j.action!!(client)
        assertTrue(sim.sent.size >= all.jobs().size)
        for (frame in sim.sent) {
            val type = frame[0].toInt() and 0xFF
            assertTrue(type == 0x72 || type == 0x27 || type == 0xFE, "unexpected request type " + Kwp.hexs(frame))
            if (type == 0x27) assertEquals(0x00, frame[2].toInt() and 0xFF, "RAM selector " + Kwp.hexs(frame))
            if (type == 0x72) assertTrue((frame[2].toInt() and 0xFF) in listOf(0x71, 0x72), "table sub-function " + Kwp.hexs(frame))
        }
    }
}
