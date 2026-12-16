package vfrlog.core

/**
 * The columns of one recording file set, and which update fills each of them.
 * Port of vfrlog/layout.py, which describes the names; checked by
 * VectorsTest.recording / recordingGps. The only place that names columns and
 * sources. Unknown tables and RAM keys are left out.
 */
class RecordingLayout(tableIds: List<Int>, ramKeys: List<String>, val variables: Variables, val gps: Boolean = false) {
    /** src: the text in the data rows' src column when this column got a new value. */
    data class Column(val name: String, val unit: String, val source: String, val note: String, val src: String)

    val columns: List<Column>

    /** Table id -> (column index, field). */
    val tableCols: Map<Int, List<Pair<Int, Field>>>

    /** RAM key -> column index. */
    val ramCols: Map<String, Int>
    val gpsCol: Int

    init {
        val cols = mutableListOf<Column>()
        val tc = linkedMapOf<Int, List<Pair<Int, Field>>>()
        val rc = linkedMapOf<String, Int>()
        for (tid in tableIds) {
            val table = Tables.ALL[tid] ?: continue
            tc[tid] = table.fields.map { f ->
                cols.add(Column(tableSrc(tid) + "." + f.name, f.unit, Fmt.s("table 0x%02X", tid), f.note, tableSrc(tid)))
                cols.size - 1 to f
            }
        }
        val names = cols.map { it.name }.toMutableSet()
        for (key in ramKeys) {
            val v = variables.byKey[key] ?: continue
            var name = "ram." + v.name
            if (name in names) name = "ram.${v.group.split(" ").first()}.${v.name}"   // same name in two groups
            names.add(name)
            rc[key] = cols.size
            cols.add(Column(name, v.unit, Fmt.s("RAM %08X %s", v.address, v.kind), v.note, name))
        }
        gpsCol = cols.size
        if (gps) for (c in GPS_COLUMNS) cols.add(Column(c[0], c[1], GPS_SOURCE, c[3], GPS_SRC))
        columns = cols
        tableCols = tc
        ramCols = rc
    }

    companion object {
        /** Name, unit, fmt, note; order = [GpsFix.values]. */
        val GPS_COLUMNS = listOf(
            listOf("gps.lat", "deg", "%.7f", "WGS84 latitude"),
            listOf("gps.lon", "deg", "%.7f", "WGS84 longitude"),
            listOf("gps.speed_kmh", "km/h", "%.1f", "GPS ground speed"),
            listOf("gps.alt_m", "m", "%.1f", "altitude above the WGS84 ellipsoid"),
            listOf("gps.heading", "deg", "%.1f", "course over ground, 0 = north, clockwise"),
            listOf("gps.acc_m", "m", "%.1f", "horizontal accuracy (68 % radius)"),
        )
        private const val GPS_SOURCE = "phone GPS"
        const val GPS_SRC = "gps"

        fun tableSrc(tid: Int) = Fmt.s("%02X", tid)
    }
}
