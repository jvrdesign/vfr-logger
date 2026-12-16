package vfrlog.core

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RecordingsTest {
    @Test
    fun listDurationAndRunLog() {
        val dir = Files.createTempDirectory("recs").toFile()
        val rec = Recorder(dir)
        val base = rec.start(RecordingLayout(listOf(0x16), emptyList(), Variables.STOCK), 1000.0)
        rec.note("status", Recordings.RUN_LOG_NOTE + "phone_20261213_205800.log", 1000.0)
        rec.onTable(0x16, ByteArray(26), 1001.25)
        rec.onTable(0x16, ByteArray(26), 1012.5)
        rec.stop()
        File(dir, "rec_20000101_000000.csv").writeText("t,time,src\r\n")     // older, header only

        val sets = Recordings.list(dir)
        assertEquals(2, sets.size)
        val s = sets[0]
        assertEquals(File(base).name, s.base)
        assertEquals(listOf("csv", "raw.csv", "units.csv"), s.files.map { it.name.substringAfter('.') })
        assertEquals(12.5, Recordings.durationS(s))
        assertEquals("phone_20261213_205800.log", Recordings.runLogName(s))
        assertNull(Recordings.durationS(sets[1]))
        assertNull(Recordings.runLogName(sets[1]))
    }
}
