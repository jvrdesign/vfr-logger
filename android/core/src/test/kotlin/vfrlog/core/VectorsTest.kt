package vfrlog.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The Kotlin port must reproduce the Python decoders exactly: every table
 * field and RAM variable definition, and the raw / display text / CSV number
 * for each stored payload. Source: tests/vectors.json (tests/make_vectors.py).
 *
 * If this fails after a Python change: port the change to Tables.kt /
 * RamVars.kt. If it fails after a Kotlin change: fix the Kotlin side, or
 * change Python first and regenerate the vectors.
 */
class VectorsTest {
    private val root: JsonObject by lazy {
        val path = System.getProperty("vfrlog.vectors") ?: "../../tests/vectors.json"
        Json.parseToJsonElement(File(path).readText(Charsets.UTF_8)).jsonObject
    }

    private fun JsonElement.str() = jsonPrimitive.content
    private fun JsonElement.intOrNull() = if (this is JsonNull) null else jsonPrimitive.int
    private fun unhex(s: String) = if (s.isEmpty()) ByteArray(0) else s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun frames() {
        for (f in root.getValue("frames").jsonArray) {
            val o = f.jsonObject
            val payload = o.getValue("payload").jsonArray.map { it.jsonPrimitive.int }.toIntArray()
            assertEquals(o.getValue("frame").str(), Kwp.hexs(Kwp.buildFrame(o.getValue("type").jsonPrimitive.int, payload)))
        }
        assertEquals(root.getValue("expected_id_prefix").str(), Kwp.hexs(Tables.EXPECTED_ID_PREFIX))
    }

    @Test
    fun tableDefinitions() {
        val tables = root.getValue("tables").jsonArray
        assertEquals(tables.map { it.jsonObject.getValue("id").jsonPrimitive.int }, Tables.ALL.keys.toList(), "table ids/order")
        for (t in tables) {
            val o = t.jsonObject
            val kt = Tables.ALL.getValue(o.getValue("id").jsonPrimitive.int)
            val where = "table ${kt.name}"
            assertEquals(o.getValue("name").str(), kt.name, where)
            assertEquals(o.getValue("length").jsonPrimitive.int, kt.length, where)
            val pf = o.getValue("fields").jsonArray
            assertEquals(pf.map { it.jsonObject.getValue("name").str() }, kt.fields.map { it.name }, "$where field names/order")
            for ((pj, f) in pf.zip(kt.fields)) {
                val p = pj.jsonObject
                val w = "$where.${f.name}"
                assertEquals(p.getValue("offset").jsonPrimitive.int, f.offset, "$w offset")
                assertEquals(p.getValue("size").jsonPrimitive.int, f.size, "$w size")
                assertEquals(p.getValue("scale").jsonPrimitive.double, f.scale, "$w scale")
                assertEquals(p.getValue("add").jsonPrimitive.double, f.add, "$w add")
                assertEquals(p.getValue("unit").str(), f.unit, "$w unit")
                assertEquals(p.getValue("fmt").str(), f.fmt, "$w fmt")
                assertEquals(p.getValue("note").str(), f.note, "$w note")
                assertEquals(p.getValue("bit").intOrNull(), f.bit, "$w bit")
                val bp = p.getValue("bits_priority")
                assertEquals(
                    if (bp is JsonNull) null else bp.jsonArray.map { it.jsonArray[0].jsonPrimitive.int to it.jsonArray[1].jsonPrimitive.int },
                    f.bitsPriority, "$w bits_priority")
                assertEquals(p.getValue("labels").jsonObject.map { (k, v) -> k.toInt() to v.str() }.toMap(), f.labels, "$w labels")
            }
        }
    }

    @Test
    fun tableDecoding() {
        var n = 0
        for (t in root.getValue("tables").jsonArray) {
            val o = t.jsonObject
            val kt = Tables.ALL.getValue(o.getValue("id").jsonPrimitive.int)
            for (c in o.getValue("cases").jsonArray) {
                val data = unhex(c.jsonObject.getValue("data").str())
                for ((exp, f) in c.jsonObject.getValue("fields").jsonArray.zip(kt.fields)) {
                    val e = exp.jsonArray
                    val w = "${kt.name}.${f.name} data=${Kwp.hexs(data)}"
                    assertEquals(e[0].intOrNull(), f.raw(data), "$w raw")
                    assertEquals(e[1].str(), f.text(data), "$w text")
                    assertEquals(e[2].str(), Recorder.number(f.fmt, f.value(data)), "$w number")
                    n++
                }
            }
        }
        assert(n > 1000) { "only $n field checks" }
    }

    /** Same events through Python's and Kotlin's recorder must give identical files (time column blanked). */
    @Test
    fun recording() = checkRecording("recording")

    @Test
    fun recordingGps() = checkRecording("recording_gps")

    private fun checkRecording(name: String) {
        val r = root.getValue(name).jsonObject
        val t0 = r.getValue("t0").jsonPrimitive.double
        val dir = java.nio.file.Files.createTempDirectory("recvec").toFile()
        val rec = Recorder(dir)
        val base = rec.start(RecordingLayout(
            r.getValue("tables").jsonArray.map { it.jsonPrimitive.int },
            r.getValue("ram").jsonArray.map { it.str() },
            Example.VARIABLES,
            r.getValue("gps").jsonPrimitive.boolean,
        ), t0)
        for (e in r.getValue("events").jsonArray) {
            val a = e.jsonArray
            val ts = t0 + a[3].jsonPrimitive.double
            when (a[0].str()) {
                "table" -> rec.onTable(a[1].jsonPrimitive.int, unhex(a[2].str()), ts)
                "ram" -> rec.onRam(a[1].str(), a[2].jsonPrimitive.long, ts)
                "gps" -> {
                    val v = a[2].jsonArray.map { it.jsonPrimitive.doubleOrNull }
                    rec.onGps(GpsFix(v[0]!!, v[1]!!, v[2], v[3], v[4], v[5]), ts)
                }
                else -> rec.note(a[1].str(), a[2].str(), ts)
            }
        }
        rec.stop()
        val files = r.getValue("files").jsonObject
        for (ext in listOf("csv", "units.csv", "raw.csv")) {
            var got = File("$base.$ext").readText(Charsets.UTF_8)
            if (ext != "units.csv") got = blankTime(got)
            assertEquals(files.getValue(ext).str(), got, "$name .$ext")
        }
    }

    private fun blankTime(text: String) = text.split("\r\n").joinToString("\r\n") { line ->
        if (line.startsWith("t,time") || line.isEmpty()) line else line.replaceFirst(Regex("^([^,]*),[^,]*,"), "$1,,")
    }

    /** A selection must give the same jobs, columns and line budget as pollconfig.py. */
    @Test
    fun polling() {
        val vars = Example.VARIABLES
        val cases = root.getValue("poll").jsonArray.map { it.jsonObject }
        fun strings(o: JsonObject, key: String) = o.getValue(key).jsonArray.map { it.str() }
        for ((i, o) in cases.withIndex()) {
            val c = PollConfig(
                o.getValue("tables").jsonArray.map { t ->
                    TableSetting(t.jsonArray[0].jsonPrimitive.int, t.jsonArray[1].jsonPrimitive.boolean, t.jsonArray[2].jsonPrimitive.double)
                },
                o.getValue("ram_enabled").jsonPrimitive.boolean, o.getValue("ram_interval_s").jsonPrimitive.double, strings(o, "ram_keys"),
            )
            if (i == 0) assertEquals(c, PollConfig.DEFAULT, "defaults")
            val n = c.normalized(vars)
            assertEquals(strings(o, "normalized_keys"), n.ramKeys, "case $i")
            assertEquals(o.getValue("record_tables").jsonArray.map { it.jsonPrimitive.int }, n.recordTables, "case $i")
            assertEquals(strings(o, "record_ram"), n.recordRam, "case $i")
            assertEquals(o.getValue("jobs").jsonArray.map { it.jsonArray[0].str() to it.jsonArray[1].jsonPrimitive.double },
                c.jobs(vars).map { it.name to it.intervalS }, "case $i")
            val (load, fill) = c.lineLoad(vars)
            assertEquals(o.getValue("load").jsonPrimitive.double, load, 1e-12, "case $i")
            assertEquals(o.getValue("fill").jsonPrimitive.int, fill, "case $i")
        }
    }

    @Test
    fun varFile() {
        val o = root.getValue("var_file").jsonObject
        val set = VarFile.parse(Example.bytes())
        assertEquals(o.getValue("name").str(), set.name)
        assertEquals(o.getValue("count").jsonPrimitive.int, set.variables.size)
        assertEquals(o.getValue("presets").jsonArray.map { p ->
            RamPreset(p.jsonArray[0].str(), p.jsonArray[1].jsonPrimitive.double, p.jsonArray[2].jsonArray.map { it.str() })
        }, set.presets)
        assertEquals(o.getValue("sim").jsonArray.associate { it.jsonArray[0].jsonPrimitive.long to it.jsonArray[1].jsonPrimitive.int }, set.sim)
    }

    /** Files Python refuses must be refused here too, with the same message. */
    @Test
    fun badVarFiles() {
        val bad = root.getValue("bad_var_files").jsonArray
        assertTrue(bad.size > 50)
        for (b in bad) {
            val text = b.jsonArray[0].str()
            val want = b.jsonArray[1].str()
            val got = assertFailsWith<VarFileException>(text.take(200)) { VarFile.parse(text.toByteArray()) }.message!!
            assertEquals(want, if (got.startsWith("not valid JSON")) "not valid JSON" else got, text.take(200))
        }
    }

    @Test
    fun varFileBytes() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        assertEquals(7, VarFile.parse(bom + Example.bytes()).variables.size)
        assertFailsWith<VarFileException> { VarFile.parse(byteArrayOf(-1, -2, 0)) }                     // not UTF-8
        assertFailsWith<VarFileException> { VarFile.parse(ByteArray(VarFile.MAX_BYTES + 1) { 32 }) }
    }

    @Test
    fun ramVariables() {
        val ram = root.getValue("ram").jsonArray
        assertEquals(ram.map { it.jsonObject.getValue("key").str() }, Example.VARIABLES.all.map { it.key }, "RAM keys/order")
        for ((pj, v) in ram.zip(Example.VARIABLES.all)) {
            val p = pj.jsonObject
            val w = v.key
            assertEquals(p.getValue("address").jsonPrimitive.long, v.address, "$w address")
            assertEquals(p.getValue("kind").str(), v.kind, "$w kind")
            assertEquals(p.getValue("scale").jsonPrimitive.double, v.scale, "$w scale")
            assertEquals(p.getValue("add").jsonPrimitive.double, v.add, "$w add")
            assertEquals(p.getValue("unit").str(), v.unit, "$w unit")
            assertEquals(p.getValue("fmt").str(), v.fmt, "$w fmt")
            assertEquals(p.getValue("note").str(), v.note, "$w note")
            assertEquals(p.getValue("plan").jsonArray.map { it.jsonArray[0].jsonPrimitive.long to it.jsonArray[1].jsonPrimitive.int },
                v.readPlan(), "$w plan")
            for (c in p.getValue("cases").jsonArray) {
                val o = c.jsonObject
                val chunks = o.getValue("chunks").jsonArray.map { unhex(it.str()) }
                val raw = v.decode(chunks)
                assertEquals(o.getValue("raw").jsonPrimitive.long, raw, "$w raw")
                assertEquals(o.getValue("text").str(), v.text(raw), "$w text")
                assertEquals(o.getValue("number").str(), Recorder.number(v.fmt, v.value(raw)), "$w number")
            }
        }
    }
}
