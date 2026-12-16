package vfrlog.core

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShareFilesTest {
    private fun tmp() = Files.createTempDirectory("share").toFile()

    @Test
    fun singleFileIsSharedAsIs() {
        val d = tmp()
        val f = File(d, "phone_1.log").apply { writeText("x") }
        assertEquals(f, ShareFiles.forSharing(listOf(f), File(d, "share"), "x"))
        assertTrue(!File(d, "share").exists())
    }

    @Test
    fun severalFilesAreZipped() {
        val d = tmp()
        val a = File(d, "rec_1.csv").apply { writeText("t,time\r\n") }
        val b = File(d, "rec_1.raw.csv").apply { writeText("raw") }
        val c = File(File(d, "sub").apply { mkdirs() }, "rec_1.csv").apply { writeText("other") }   // same name
        val z = ShareFiles.forSharing(listOf(a, b, c), File(d, "share"), "rec_1")
        assertEquals("rec_1.zip", z.name)
        ZipFile(z).use { zf ->
            val names = zf.entries().toList().map { it.name }
            assertEquals(listOf("rec_1.csv", "rec_1.raw.csv", "rec_1_2.csv"), names)
            assertEquals("t,time\r\n", zf.getInputStream(zf.getEntry("rec_1.csv")).readBytes().toString(Charsets.UTF_8))
            assertEquals("other", zf.getInputStream(zf.getEntry("rec_1_2.csv")).readBytes().toString(Charsets.UTF_8))
        }
    }

    @Test
    fun clearKeepsTheOpenFile() {
        val d = tmp()
        val open = File(d, "phone_2.log").apply { writeText("live") }
        File(d, "phone_1.log").writeText("old")
        File(d, "phone_0.log").writeText("older")
        assertEquals(3 to 12L, ShareFiles.usage(d))
        assertEquals(2, ShareFiles.clear(d, setOf(open)))
        assertEquals(listOf("phone_2.log"), d.listFiles()!!.map { it.name })
    }
}
