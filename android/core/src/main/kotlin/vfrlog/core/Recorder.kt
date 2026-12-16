package vfrlog.core

import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Record decoded values to CSV, plus a raw stream for replay. Port of
 * vfrlog/recorder.py; the files must stay identical to the PC's so the same
 * tools (spreadsheet, pandas, MegaLogViewer, log2csv, TunerPro replay) read
 * both. See recorder.py for the format description.
 *
 * One recording = rec_YYYYMMDD_HHMMSS.csv / .units.csv / .raw.csv in [directory].
 * Not thread-safe: call it from one thread (the app's event consumer).
 */
class Recorder(private val directory: File, private val prefix: String = "rec") {
    companion object {
        const val FLUSH_S = 1.0   // flush at most once a second (crash leaves <= 1 s unwritten)

        /** recorder.number(): plain number text for a CSV cell. */
        fun number(fmt: String, v: Double?): String {
            if (v == null) return ""
            if (Fmt.isInt(fmt)) return Fmt.pyRound(v).toString()
            return Fmt.format(fmt, v)
        }

        fun tableColumn(tid: Int, f: Field) = Fmt.s("%02X.%s", tid, f.name)

        fun ramColumn(key: String) = "ram." + RamVars.BY_KEY.getValue(key).name

        /** recorder.GPS_COLUMNS: name, unit, fmt, note; order = [GpsFix.values]. */
        val GPS_COLUMNS = listOf(
            listOf("gps.lat", "deg", "%.7f", "WGS84 latitude"),
            listOf("gps.lon", "deg", "%.7f", "WGS84 longitude"),
            listOf("gps.speed_kmh", "km/h", "%.1f", "GPS ground speed"),
            listOf("gps.alt_m", "m", "%.1f", "altitude above the WGS84 ellipsoid"),
            listOf("gps.heading", "deg", "%.1f", "course over ground, 0 = north, clockwise"),
            listOf("gps.acc_m", "m", "%.1f", "horizontal accuracy (68 % radius)"),
        )
        const val GPS_SOURCE = "phone GPS"

        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
        private val HMS = DateTimeFormatter.ofPattern("HH:mm:ss")
    }

    data class Layout(val tables: List<Int>, val ram: List<String>)

    private class Column(val name: String, val unit: String, val source: String, val note: String)

    /** Base path without extension; null when not recording. */
    var path: String? = null
        private set
    var rows = 0
        private set
    var layout: Layout? = null
        private set
    var t0 = 0.0
        private set
    /** GPS columns in the current file set. */
    var gps = false
        private set
    private var gpsCol = 0

    private var columns = listOf<Column>()
    private var tableCols = mapOf<Int, List<Pair<Int, Field>>>()
    private var ramCols = mapOf<String, Int>()
    private var values = arrayOf<String>()
    private var dataW: BufferedWriter? = null
    private var rawW: BufferedWriter? = null
    private var lastFlush = 0.0

    val active get() = path != null

    // ---- lifecycle -------------------------------------------------------
    /**
     * t0: time base for the t column (setLayout passes the old one so t keeps running across parts).
     * gps: add the GPS_COLUMNS.
     */
    fun start(tableIds: List<Int>, ramKeys: List<String>, t0: Double? = null, gps: Boolean = false): String {
        stop()
        directory.mkdirs()
        val stamp = LocalDateTime.now().format(STAMP)
        var base = File(directory, "${prefix}_$stamp").path
        var n = 1
        while (File("$base.csv").exists()) {
            n += 1
            base = File(directory, "${prefix}_${stamp}_$n").path
        }
        val lay = Layout(tableIds.filter { it in Tables.ALL }, ramKeys.toList())
        layout = lay
        val cols = mutableListOf<Column>()
        val tc = linkedMapOf<Int, List<Pair<Int, Field>>>()
        val rc = linkedMapOf<String, Int>()
        for (tid in lay.tables) {
            val list = mutableListOf<Pair<Int, Field>>()
            for (f in Tables.ALL.getValue(tid).fields) {
                list.add(cols.size to f)
                cols.add(Column(tableColumn(tid, f), f.unit, Fmt.s("table 0x%02X", tid), f.note))
            }
            tc[tid] = list
        }
        val names = cols.map { it.name }.toMutableSet()
        for (key in lay.ram) {
            val v = RamVars.BY_KEY.getValue(key)
            var name = ramColumn(key)
            if (name in names) name = "ram.${v.group.split(" ").first()}.${v.name}"   // same name in two groups
            names.add(name)
            rc[key] = cols.size
            cols.add(Column(name, v.unit, Fmt.s("RAM %08X %s", v.address, v.kind), v.note))
        }
        this.gps = gps
        gpsCol = cols.size
        if (gps) for (c in GPS_COLUMNS) cols.add(Column(c[0], c[1], GPS_SOURCE, c[3]))
        columns = cols
        tableCols = tc
        ramCols = rc
        values = Array(cols.size) { "" }

        File("$base.units.csv").bufferedWriter(Charsets.UTF_8).use { w ->
            w.csvRow(listOf("column", "unit", "source", "note"))
            for (c in cols) w.csvRow(listOf(c.name, c.unit, c.source, c.note))
        }
        dataW = File("$base.csv").bufferedWriter(Charsets.UTF_8).also {
            it.csvRow(listOf("t", "time", "src") + cols.map { c -> c.name })
        }
        rawW = File("$base.raw.csv").bufferedWriter(Charsets.UTF_8).also {
            it.csvRow(listOf("t", "time", "kind", "id", "addr", "data"))
        }
        path = base
        rows = 0
        this.t0 = t0 ?: Clock.wall()
        lastFlush = Clock.wall()
        rawRow(this.t0, "layout", "", "", cols.joinToString(" ") { it.name })
        return base
    }

    fun stop() {
        if (path == null) return
        for (w in listOf(dataW, rawW)) {
            try {
                w?.close()
            } catch (_: IOException) {
            }
        }
        dataW = null
        rawW = null
        path = null
    }

    /** Call when the polled set changes. Starts a new file set if the columns would change. */
    fun setLayout(tableIds: List<Int>, ramKeys: List<String>): String? {
        val new = Layout(tableIds.filter { it in Tables.ALL }, ramKeys.toList())
        if (active && new != layout) {
            note("status", "layout changed, continuing in a new file", Clock.wall())
            return start(new.tables, new.ram, t0, gps)
        }
        return null
    }

    // ---- data ------------------------------------------------------------
    fun onTable(tid: Int, data: ByteArray, ts: Double) {
        if (!active || ts < t0) return   // polled before Record was pressed
        rawRow(ts, "table", Fmt.s("%02X", tid), "", Kwp.hexs(data))
        val cols = tableCols[tid] ?: return
        for ((i, f) in cols) values[i] = number(f.fmt, f.value(data))
        dataRow(ts, Fmt.s("%02X", tid))
    }

    fun onRam(key: String, raw: Long, ts: Double) {
        if (!active || ts < t0) return
        val v = RamVars.BY_KEY.getValue(key)
        rawRow(ts, "ram", key, Fmt.s("%08X", v.address), raw.toString())
        val i = ramCols[key] ?: return
        values[i] = number(v.fmt, v.value(raw))
        dataRow(ts, "ram." + v.name)
    }

    /** One phone location fix; recorder.on_gps(). */
    fun onGps(fix: GpsFix, ts: Double) {
        if (!active || !gps || ts < t0) return
        val cells = GPS_COLUMNS.zip(fix.values).map { (c, v) -> number(c[2], v) }
        rawRow(ts, "gps", "", "", cells.joinToString(" ") { it.ifEmpty { "-" } })
        cells.forEachIndexed { i, c -> values[gpsCol + i] = c }
        dataRow(ts, "gps")
    }

    /** status / error lines: raw stream only (marks gaps, reconnects). */
    fun note(kind: String, text: String, ts: Double) {
        if (active) rawRow(ts, kind, "", "", text)
    }

    // ---- internals -------------------------------------------------------
    private fun stamp(ts: Double): List<String> {
        val secs = Math.floor(ts).toLong()
        val ms = ((ts % 1) * 1000).toInt()
        val hms = LocalDateTime.ofInstant(Instant.ofEpochSecond(secs), ZoneId.systemDefault()).format(HMS)
        return listOf(Fmt.format("%.3f", ts - t0), hms + "." + ms.toString().padStart(3, '0'))
    }

    private fun dataRow(ts: Double, src: String) {
        dataW!!.csvRow(stamp(ts) + src + values)
        rows += 1
        maybeFlush()
    }

    private fun rawRow(ts: Double, kind: String, ident: String, addr: String, data: String) {
        rawW!!.csvRow(stamp(ts) + listOf(kind, ident, addr, data))
        maybeFlush()
    }

    private fun maybeFlush() {
        val now = Clock.wall()
        if (now - lastFlush >= FLUSH_S) {
            dataW?.flush()
            rawW?.flush()
            lastFlush = now
        }
    }
}

/** Python csv.writer defaults: QUOTE_MINIMAL, '"' doubled, "\r\n" line end. */
internal fun Appendable.csvRow(cells: List<String>) {
    cells.forEachIndexed { i, c ->
        if (i > 0) append(',')
        if (c.any { it == ',' || it == '"' || it == '\r' || it == '\n' }) {
            append('"').append(c.replace("\"", "\"\"")).append('"')
        } else {
            append(c)
        }
    }
    append("\r\n")
}

/** A phone location fix, in recorder GPS column order; null = not in this fix. */
data class GpsFix(
    val lat: Double,
    val lon: Double,
    val speedKmh: Double?,
    val altM: Double?,
    val heading: Double?,
    val accM: Double?,
) {
    val values: List<Double?> get() = listOf(lat, lon, speedKmh, altM, heading, accM)
}
