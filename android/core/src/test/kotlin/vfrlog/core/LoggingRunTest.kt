package vfrlog.core

import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.Writer
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Mirrors tests/test_run.py Run. */
class LoggingRunTest {
    private val vars = Example.VARIABLES
    private val u16 = "Demo (example)/demo_u16"
    private val s32 = "Demo (example)/demo_s32"
    private val dir = Files.createTempDirectory("run").toFile()

    /** While set, neither new files nor writes work. */
    @Volatile private var broken = false
    private val run = LoggingRun(vars, create = ::create)

    private fun create(f: File): BufferedWriter {
        if (broken) throw IOException("No space left on device")
        val file = f.writer(Charsets.UTF_8)
        return BufferedWriter(object : Writer() {
            override fun write(c: CharArray, off: Int, len: Int) {
                if (broken) throw IOException("No space left on device")
                file.write(c, off, len)
            }
            override fun flush() = file.flush()
            override fun close() = file.close()
        }, 1)       // no buffering: a write fails when it is made
    }

    @AfterTest
    fun end() {
        run.stop()
        run.stopRecording()
        dir.deleteRecursively()
    }

    private fun connect() = assertTrue(run.start { SimTransport(ram = vars.sim) })

    private fun wait(what: (RunState) -> Boolean): RunState {
        val end = System.currentTimeMillis() + 5000
        while (true) {
            val st = run.state
            if (what(st)) return st
            assertTrue(System.currentTimeMillis() < end, "timed out")
            Thread.sleep(5)
        }
    }

    private fun only(vararg tables: Int, ram: List<String> = emptyList()) =
        PollConfig.DEFAULT.copy(tables = PollConfig.DEFAULT.tables.map { it.copy(enabled = it.id in tables) }, ramKeys = ram)

    @Test
    fun connectShowDisconnect() {
        run.apply(only(0x16, ram = listOf(u16)))
        connect()
        assertFalse(run.start { SimTransport() })           // one session at a time
        val st = wait { 0x16 in it.tables && (it.ramRates[u16] ?: 0.0) > 0 }
        assertTrue(st.running && st.connected && st.idMatch == true)
        assertEquals(456L, st.ram[u16])
        assertTrue(run.stop())
        assertEquals(Triple(false, false, "stopped"), run.state.let { Triple(it.running, it.connected, it.status) })
    }

    @Test
    fun writeFailureStopsTheRecordingNotTheSession() {
        connect()
        assertTrue(run.startRecording(dir))
        wait { it.recRows > 5 }
        broken = true
        val st = wait { !it.recording }
        assertTrue("recording stopped, write failed" in st.errors[0])
        val before = st.tables[0x16]
        val later = wait { it.tables[0x16] !== before }     // values go on
        assertEquals(1, later.errors.count { "write failed" in it })
    }

    @Test
    fun applyReachesTheSessionWhenTheNewFileFails() {
        connect()
        run.startRecording(dir)
        broken = true
        run.apply(only(0x21, ram = listOf(s32)))
        assertFalse(run.state.recording)
        assertFalse(0x16 in run.state.tables)
        val st = wait { s32 in it.ram && 0x21 in it.tables }
        assertEquals(-1234L, st.ram[s32])
        assertFalse(0x16 in st.tables)
    }

    @Test
    fun applyContinuesTheRecordingInANewFileSet() {
        connect()
        run.startRecording(dir, note = "run log x.log")
        val first = run.state.recName
        run.apply(only(0x16, 0x21, 0xD0, 0xD1))             // same columns: same files
        assertEquals(first, run.state.recName)
        run.apply(only(0x21))
        assertTrue(run.state.recording)
        assertNotEquals(first, run.state.recName)
        run.stop()
        assertTrue(run.state.recording)                     // not tied to the session
        run.stopRecording()
        val raw = dir.listFiles()!!.filter { it.name.endsWith(".raw.csv") }
        assertEquals(2, raw.size)
        for (f in raw) assertTrue("run log x.log" in f.readText())
    }

    @Test
    fun cannotStartRecording() {
        broken = true
        assertFalse(run.startRecording(dir))
        assertFalse(run.state.recording)
        assertTrue("cannot record" in run.state.errors[0])
        broken = false
        assertTrue(run.startRecording(dir))
    }

    @Test
    fun variablesWaitForSessionAndRecording() {
        run.apply(only(0x16, ram = listOf(u16)))
        connect()
        run.startRecording(dir)
        assertFalse(run.setVariables(Variables.STOCK))
        run.stop()
        assertTrue(run.state.variablesPending)
        assertSame(vars, run.state.variables)
        run.stopRecording()
        assertSame(Variables.STOCK, run.state.variables)
        assertFalse(run.state.variablesPending)
        assertEquals(emptyList(), run.state.config.ramKeys)
        assertTrue(run.setVariables(vars))                  // the selection comes back with its variables
        assertEquals(listOf(u16), run.state.config.ramKeys)
    }

    @Test
    fun sessionThatDoesNotEndIsReportedAndThenIgnored() {
        val sim = SimTransport()
        run.start { object : Transport by sim { override fun close() = Thread.sleep(500) } }
        wait { 0x16 in it.tables }
        assertFalse(run.stop(0.05))
        assertFalse(run.state.running)
        assertTrue("did not end" in run.state.errors[0])
        Thread.sleep(700)
        assertNotEquals("stopped", run.state.status)        // its late events do not count
    }
}
