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
 * create opens a file for writing. Not thread-safe: LoggingRun calls it under its lock.
 */
class Recorder(
    private val directory: File,
    private val prefix: String = "rec",
    private val clock: Clock = Clock,
    private val create: (File) -> BufferedWriter = CREATE,
) {
    companion object {
        const val FLUSH_S = 1.0   // flush at most once a second (crash leaves <= 1 s unwritten)

        /** recorder.number(): plain number text for a CSV cell. */
        fun number(fmt: String, v: Double?): String {
            if (v == null) return ""
            if (Fmt.isInt(fmt)) return Fmt.pyRound(v).toString()
            return Fmt.format(fmt, v)
        }

        val CREATE: (File) -> BufferedWriter = { it.bufferedWriter(Charsets.UTF_8) }

        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
        private val HMS = DateTimeFormatter.ofPattern("HH:mm:ss")
    }

    /** Base path without extension; null when not recording. */
    var path: String? = null
        private set
    var rows = 0
        private set
    var layout: RecordingLayout? = null
        private set
    var t0 = 0.0
        private set
    private var values = arrayOf<String>()
    private var dataW: BufferedWriter? = null
    private var rawW: BufferedWriter? = null
    private var lastFlush = 0.0

    val active get() = path != null

    // ---- lifecycle -------------------------------------------------------
    /**
     * t0: time base for the t column (setLayout passes the old one so t keeps running across parts).
     * If a file cannot be written, nothing is recording afterwards and the exception is passed on.
     */
    fun start(layout: RecordingLayout, t0: Double? = null): String {
        stop()
        directory.mkdirs()
        val stamp = local(clock.wall()).format(STAMP)
        var base = File(directory, "${prefix}_$stamp").path
        var n = 1
        while (File("$base.csv").exists()) {
            n += 1
            base = File(directory, "${prefix}_${stamp}_$n").path
        }
        this.layout = layout
        values = Array(layout.columns.size) { "" }
        rows = 0
        this.t0 = t0 ?: clock.wall()
        lastFlush = clock.wall()
        try {
            create(File("$base.units.csv")).use { w ->
                w.csvRow(listOf("column", "unit", "source", "note", "src"))
                for (c in layout.columns) w.csvRow(listOf(c.name, c.unit, c.source, c.note, c.src))
            }
            dataW = create(File("$base.csv"))
            dataW!!.csvRow(listOf("t", "time", "src") + layout.columns.map { it.name })
            rawW = create(File("$base.raw.csv"))
            rawW!!.csvRow(listOf("t", "time", "kind", "id", "addr", "data"))
            rawRow(this.t0, "layout", "", "", layout.columns.joinToString(" ") { it.name })
        } catch (e: Exception) {
            stop()
            throw e
        }
        path = base
        return base
    }

    fun stop() {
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

    /** Starts a new file set if the columns change; returns its base path, else null. */
    fun setLayout(layout: RecordingLayout): String? {
        if (active && layout.columns != this.layout!!.columns) {
            note("status", "layout changed, continuing in a new file", clock.wall())
            return start(layout, t0)
        }
        return null
    }

    // ---- data ------------------------------------------------------------
    fun onTable(tid: Int, data: ByteArray, ts: Double) {
        if (!active || ts < t0) return   // polled before Record was pressed
        rawRow(ts, "table", RecordingLayout.tableSrc(tid), "", Kwp.hexs(data))
        val cols = layout!!.tableCols[tid] ?: return
        for ((i, f) in cols) values[i] = number(f.fmt, f.value(data))
        dataRow(ts, RecordingLayout.tableSrc(tid))
    }

    fun onRam(key: String, raw: Long, ts: Double) {
        if (!active || ts < t0) return
        val v = layout!!.variables.byKey.getValue(key)
        rawRow(ts, "ram", key, Fmt.s("%08X", v.address), raw.toString())
        val i = layout!!.ramCols[key] ?: return
        values[i] = number(v.fmt, v.value(raw))
        dataRow(ts, layout!!.columns[i].src)
    }

    /** One phone location fix; recorder.on_gps(). */
    fun onGps(fix: GpsFix, ts: Double) {
        if (!active || !layout!!.gps || ts < t0) return
        val cells = RecordingLayout.GPS_COLUMNS.zip(fix.values).map { (c, v) -> number(c[2], v) }
        rawRow(ts, "gps", "", "", cells.joinToString(" ") { it.ifEmpty { "-" } })
        cells.forEachIndexed { i, c -> values[layout!!.gpsCol + i] = c }
        dataRow(ts, RecordingLayout.GPS_SRC)
    }

    /** status / error lines: raw stream only (marks gaps, reconnects). */
    fun note(kind: String, text: String, ts: Double) {
        if (active) rawRow(ts, kind, "", "", text)
    }

    // ---- internals -------------------------------------------------------
    private fun local(ts: Double) =
        LocalDateTime.ofInstant(Instant.ofEpochSecond(Math.floor(ts).toLong()), ZoneId.systemDefault())

    private fun stamp(ts: Double): List<String> {
        val ms = ((ts % 1) * 1000).toInt()
        val hms = local(ts).format(HMS)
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
        val now = clock.wall()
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
