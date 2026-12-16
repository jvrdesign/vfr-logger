package vfrlog.core

import java.io.File
import java.io.RandomAccessFile

/**
 * The recordings folder as a list of recording sets (rec_X.csv, .units.csv,
 * .raw.csv share the base name rec_X). Pure JVM for testing; the app lists,
 * shares and deletes through it.
 */
object Recordings {
    const val RUN_LOG_NOTE = "run log "

    class Set(val base: String, val files: List<File>) {
        val bytes: Long get() = files.sumOf { it.length() }
        val csv: File? get() = files.firstOrNull { it.name == "$base.csv" }
        val raw: File? get() = files.firstOrNull { it.name == "$base.raw.csv" }
    }

    /** Base name: everything before the first '.' (rec_20261213_205800, rec_20261213_205800_2). */
    fun baseOf(f: File) = f.name.substringBefore('.')

    /** Newest first. */
    fun list(dir: File): List<Set> =
        (dir.listFiles()?.filter { it.isFile } ?: emptyList())
            .groupBy { baseOf(it) }
            .map { (b, fs) -> Set(b, fs.sortedBy { it.name }) }
            .sortedByDescending { it.base }

    /** Seconds covered: the t column of the last data row, or null if there is none. */
    fun durationS(set: Set): Double? {
        val f = set.csv ?: return null
        val last = lastLine(f) ?: return null
        if (last.startsWith("t,")) return null
        return last.substringBefore(',').toDoubleOrNull()
    }

    /** The run log a recording noted at its start ("run log <name>"), if any. */
    fun runLogName(set: Set): String? {
        val raw = set.raw ?: return null
        raw.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (l in lines.take(20)) {
                val i = l.indexOf(RUN_LOG_NOTE)
                if (i >= 0 && l.contains(",status,")) return l.substring(i + RUN_LOG_NOTE.length).trim().trim('"')
            }
        }
        return null
    }

    private fun lastLine(f: File): String? {
        RandomAccessFile(f, "r").use { r ->
            val len = r.length()
            if (len == 0L) return null
            val n = minOf(len, 64 * 1024L).toInt()
            val buf = ByteArray(n)
            r.seek(len - n)
            r.readFully(buf)
            return String(buf, Charsets.UTF_8).split("\r\n", "\n").lastOrNull { it.isNotBlank() }
        }
    }
}
