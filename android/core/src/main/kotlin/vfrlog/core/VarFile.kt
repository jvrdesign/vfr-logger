package vfrlog.core

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** A polling preset from a .vfrvars file: only these variables, every table off. */
data class RamPreset(val name: String, val intervalS: Double, val keys: List<String>)

/** Contents of a .vfrvars file. sim: address -> byte for the simulator. */
class VarSet(val name: String, val variables: List<RamVar>, val presets: List<RamPreset>, val sim: Map<Long, Int>)

/** The message is meant for the user. */
class VarFileException(message: String) : IllegalArgumentException(message)

/**
 * Custom RAM variables from a .vfrvars file (JSON, see VARS.md). Port of
 * vfrlog/varfile.py. KEEP IN STEP: both must accept and reject the same files
 * with the same messages (VectorsTest).
 *
 * A file is taken whole or not at all. It can only name RAM addresses inside
 * the window KwpClient.readRam allows; it cannot define a request.
 */
object VarFile {
    const val EXTENSION = "vfrvars"
    const val MAX_BYTES = 256 * 1024
    private const val MAX_VARS = 500

    // No ; | , = " or . : keys go into CSV columns, log lines and PollConfig.encode().
    private val GROUP = Regex("[A-Za-z0-9][A-Za-z0-9 ()/_+&-]{0,39}")
    private val NAME = Regex("[A-Za-z0-9_]{1,40}")
    private val ADDRESS = Regex("0x[0-9A-Fa-f]{8}")
    private val FMT = Regex("%\\.[0-6]f")

    private fun fail(message: String): Nothing = throw VarFileException(message)

    fun parse(data: ByteArray): VarSet {
        if (data.size > MAX_BYTES) fail("file is too large for a .vfrvars file")
        val root = try {
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()   // strict: throws on bad bytes
            MiniJson.parse(text.removePrefix("\uFEFF"))
        } catch (_: CharacterCodingException) {
            fail("not valid JSON: not UTF-8 text")
        } catch (e: IllegalArgumentException) {
            fail("not valid JSON: ${e.message}")
        }
        if (root !is Map<*, *> || root["type"] != "vfrvars") fail("not a .vfrvars file (\"type\" is not \"vfrvars\")")
        if (root["version"] != 1L) fail("unsupported \"version\" (this program reads version 1)")
        val file = obj(root, "file", listOf("type", "version", "name", "variables"), listOf("presets"))
        val title = text(file, "name", "file", 60)

        val items = list(file, "variables", "file")
        if (items.size > MAX_VARS) fail("more than $MAX_VARS variables")
        val variables = mutableListOf<RamVar>()
        val sim = HashMap<Long, Int>()
        val keys = RamVars.STOCK.map { it.key }.toMutableSet()
        // The recorder tells equal names apart by the group's first word: must be unique too.
        val short = RamVars.STOCK.map { it.group.substringBefore(' ') to it.name }.toMutableSet()
        for ((i, o) in items.withIndex()) {
            val v = variable(o, "variable ${i + 1}", sim)
            val word = v.group.substringBefore(' ')
            if (!keys.add(v.key)) fail("${v.key}: defined twice")
            if (!short.add(word to v.name)) fail("${v.key}: another group starting with \"$word\" has this name")
            variables.add(v)
        }

        val presets = list(file, "presets", "file").mapIndexed { i, p ->
            val where = "preset ${i + 1}"
            val o = obj(p, where, listOf("name", "variables"), listOf("interval_s"))
            val interval = number(o, "interval_s", where, 0.0)
            if (interval < 0) fail("$where: \"interval_s\" must not be negative")
            val chosen = list(o, "variables", where).map {
                if (it !is String || it !in keys) fail("$where: unknown variable \"${it as? String ?: "?"}\"")
                it
            }
            RamPreset(text(o, "name", where, 40), interval, chosen)
        }
        return VarSet(title, variables, presets, sim)
    }

    private fun variable(item: Any?, at: String, sim: MutableMap<Long, Int>): RamVar {
        val o = obj(item, at, listOf("group", "name", "address", "kind"), listOf("scale", "add", "unit", "fmt", "note", "sim"))
        val group = match(o, "group", at, GROUP, "1-40 letters, digits, spaces or ()/_+&-")
        val name = match(o, "name", at, NAME, "1-40 letters, digits or _")
        val where = "$group/$name"
        val address = match(o, "address", where, ADDRESS, "like \"0xFFFF1234\"").substring(2).toLong(16)
        val kind = o["kind"] as? String
        if (kind == null || kind !in RamVar.KIND_SIZE) fail("$where: \"kind\" must be u8, s8, u16, s16, u32 or s32")
        val fmt = if ("fmt" in o) match(o, "fmt", where, FMT, "like \"%.1f\"") else null
        val scale = number(o, "scale", where, 1.0)
        val add = number(o, "add", where, 0.0)
        val unit = text(o, "unit", where, 12)
        val note = text(o, "note", where, 300)
        val v = try {
            RamVar(group, name, address, kind, scale, add, unit, fmt, note)
        } catch (_: IllegalArgumentException) {
            fail(Fmt.s("%s: address 0x%08X is outside the readable RAM", where, address))
        }
        if ("sim" in o) {
            val raw = o["sim"] as? Long
            val bits = 8 * v.size
            val range = if (v.signed) -(1L shl (bits - 1)) until (1L shl (bits - 1)) else 0L until (1L shl bits)
            if (raw == null || raw !in range) fail("$where: \"sim\" must be a whole number that fits $kind")
            for (i in 0 until v.size) sim[address + i] = ((raw shr (8 * (v.size - 1 - i))) and 0xFF).toInt()
        }
        return v
    }

    private fun obj(o: Any?, where: String, required: List<String>, optional: List<String>): Map<*, *> {
        if (o !is Map<*, *>) fail("$where: must be an object")
        for (k in required) if (k !in o) fail("$where: \"$k\" is missing")
        for (k in o.keys) if (k !in required && k !in optional) fail("$where: unknown key \"$k\"")
        return o
    }

    private fun text(o: Map<*, *>, key: String, where: String, limit: Int): String {
        val v = if (key in o) o[key] else ""
        if (v !is String || v.codePointCount(0, v.length) > limit || v.any { it < ' ' })
            fail("$where: \"$key\" must be text of at most $limit characters on one line")
        return v
    }

    private fun number(o: Map<*, *>, key: String, where: String, default: Double): Double {
        val v = if (key in o) (o[key] as? Number)?.toDouble() else default
        if (v == null || !v.isFinite() || Math.abs(v) > 1e9) fail("$where: \"$key\" must be a number")
        return v
    }

    private fun match(o: Map<*, *>, key: String, where: String, pattern: Regex, what: String): String {
        val v = o[key]
        if (v !is String || !pattern.matches(v)) fail("$where: \"$key\" must be $what")
        return v
    }

    private fun list(o: Map<*, *>, key: String, where: String): List<*> {
        val v = if (key in o) o[key] else emptyList<Any?>()
        if (v !is List<*>) fail("$where: \"$key\" must be a list")
        return v
    }
}
