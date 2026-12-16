package vfrlog.core

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Files that belong together (a recording's .csv/.units.csv/.raw.csv plus its
 * run log, for replay) leave the phone as one file. Not part of the Python
 * port; pure JVM so it is unit-tested with the rest of :core.
 */
object ShareFiles {
    /**
     * One file: returned as is. Several: zipped into [outDir]/[zipName]
     * (entries flat, by file name; duplicate names get a numeric suffix).
     */
    fun forSharing(files: List<File>, outDir: File, zipName: String): File {
        require(files.isNotEmpty()) { "nothing to share" }
        if (files.size == 1) return files[0]
        outDir.mkdirs()
        val zip = File(outDir, if (zipName.endsWith(".zip")) zipName else "$zipName.zip")
        val used = HashSet<String>()
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            for (f in files) {
                var name = f.name
                var n = 1
                while (!used.add(name)) name = "${f.nameWithoutExtension}_${++n}.${f.extension}"
                out.putNextEntry(ZipEntry(name).apply { time = f.lastModified() })
                f.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        return zip
    }

    /** Total size and count of the regular files directly in [dir]. */
    fun usage(dir: File): Pair<Int, Long> {
        val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
        return files.size to files.sumOf { it.length() }
    }

    /** Delete the regular files directly in [dir] except [keep]; returns how many were deleted. */
    fun clear(dir: File, keep: Set<File> = emptySet()): Int {
        val keepPaths = keep.map { it.absoluteFile }.toSet()
        var n = 0
        for (f in dir.listFiles() ?: emptyArray()) {
            if (f.isFile && f.absoluteFile !in keepPaths && f.delete()) n++
        }
        return n
    }
}
