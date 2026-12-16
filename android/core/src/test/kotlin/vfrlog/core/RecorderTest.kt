package vfrlog.core

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Mirrors tests/test_core.py Recording.test_wide_units_raw. */
class RecorderTest {
    /** Minimal reader for the files we write (no quoted commas in these cells). */
    private fun readCsv(path: String): List<Map<String, String>> {
        val text = File(path).readText(Charsets.UTF_8)
        assertTrue(text.contains("\r\n"), "Python csv line endings")
        val lines = text.split("\r\n").filter { it.isNotEmpty() }
        val head = lines[0].split(",")
        return lines.drop(1).map { l -> head.zip(l.split(",")).toMap() }
    }

    @Test
    fun wideUnitsRaw() {
        val dir = Files.createTempDirectory("rec").toFile()
        val key = Example.VARIABLES.all[0].key
        val rec = Recorder(dir)
        rec.start(RecordingLayout(listOf(0x16, 0xD1), listOf(key), Example.VARIABLES))
        val t0 = rec.t0
        val data16 = ByteArray(26).also { it[0] = 0x0B; it[1] = 0xB8.toByte() }
        rec.onRam(key, 5, t0 + 0.1)                                     // before any table: table cols empty
        rec.onTable(0x16, data16, t0 + 0.2)
        rec.onTable(0xD1, byteArrayOf(0, 0, 0x04, 0, 0, 0), t0 + 0.3)   // 3rd gear
        rec.onTable(0xD1, byteArrayOf(0, 0, 0x00, 0, 0, 0), t0 + 0.4)   // between gears
        rec.note("error", "timeout", t0 + 0.5)
        val base = rec.path!!
        val new = rec.setLayout(RecordingLayout(listOf(0x16), listOf(), Example.VARIABLES))                 // layout change -> new file set
        assertNotNull(new)
        assertNotEquals(base, new)
        rec.stop()

        val rows = readCsv("$base.csv")
        val ramCol = "ram." + Example.VARIABLES.byKey.getValue(key).name
        assertEquals(4, rows.size)
        assertEquals("", rows[0]["16.rpm"])
        assertEquals("16", rows[1]["src"])
        assertEquals("3000", rows[1]["16.rpm"])
        assertEquals("3", rows[2]["D1.gear"])
        assertEquals("4", rows[2]["D1.gear_bits"])
        assertEquals("", rows[3]["D1.gear"])
        assertEquals("3000", rows[3]["16.rpm"])                         // sample-and-hold
        assertEquals(rows[0][ramCol], rows[3][ramCol])
        assertEquals("0.200", rows[1]["t"])

        val units = readCsv("$base.units.csv").associateBy { it["column"] }
        assertEquals("rpm", units.getValue("16.rpm")["unit"])

        val raw = readCsv("$base.raw.csv")
        assertEquals(listOf("layout", "ram", "table", "table", "table", "error", "status"), raw.map { it["kind"] })
        assertTrue(raw[2].getValue("data").startsWith("0B B8"))
        assertTrue(File("$new.csv").exists())
    }

    @Test
    fun groupsSharingANameHaveTheirOwnSrc() {
        val one = "Demo (example)/shared"
        val two = "Other/two (example)/shared"
        val layout = RecordingLayout(emptyList(), listOf(one, two, "no/such"), Example.VARIABLES)
        assertEquals(listOf("ram.shared" to "ram.shared", "ram.Other/two.shared" to "ram.Other/two.shared"),
            layout.columns.map { it.name to it.src })
        val rec = Recorder(Files.createTempDirectory("rec").toFile())
        val base = rec.start(layout, 1000.0)
        rec.onRam(one, 1, 1000.1)
        rec.onRam(two, 2, 1000.2)
        rec.stop()
        assertEquals(listOf("ram.shared", "ram.Other/two.shared"), readCsv("$base.csv").map { it["src"] })
    }

    @Test
    fun csvQuoting() {
        val sb = StringBuilder()
        sb.csvRow(listOf("a", "b,c", "say \"hi\"", ""))
        assertEquals("a,\"b,c\",\"say \"\"hi\"\"\",\r\n", sb.toString())
    }
}
