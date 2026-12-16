package vfrlog.core

/**
 * Strict JSON reader for .vfrvars files, so :core needs no JSON library.
 * Accepts what Python's json.loads accepts (minus NaN/Infinity). Objects become
 * Map, arrays List, whole numbers Long, other numbers Double.
 */
internal object MiniJson {
    private const val MAX_DEPTH = 50
    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    /** Throws IllegalArgumentException on anything that is not exactly one JSON value. */
    fun parse(text: String): Any? = Reader(text).document()

    private class Reader(private val s: String) {
        private var i = 0

        fun document(): Any? {
            val v = value(0)
            space()
            if (i != s.length) fail("unexpected text")
            return v
        }

        private fun fail(what: String): Nothing {
            val before = s.substring(0, minOf(i, s.length))
            throw IllegalArgumentException("$what: line ${before.count { it == '\n' } + 1} column ${before.length - before.lastIndexOf('\n')}")
        }

        private fun space() {
            while (i < s.length && s[i] in " \t\r\n") i++
        }

        private fun take(c: Char): Boolean {
            space()
            if (i < s.length && s[i] == c) { i++; return true }
            return false
        }

        private fun need(c: Char) { if (!take(c)) fail("expected '$c'") }

        private fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) fail("nested too deeply")
            space()
            if (i >= s.length) fail("expected a value")
            return when (s[i]) {
                '{' -> obj(depth)
                '[' -> list(depth)
                '"' -> string()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> number()
            }
        }

        private fun word(w: String, v: Any?): Any? {
            if (!s.startsWith(w, i)) fail("expected a value")
            i += w.length
            return v
        }

        private fun number(): Any {
            val m = NUMBER.matchAt(s, i) ?: fail("expected a value")
            i = m.range.last + 1
            val whole = m.groupValues[2].isEmpty() && m.groupValues[3].isEmpty()
            return (if (whole) m.value.toLongOrNull() else null) ?: m.value.toDouble()
        }

        private fun obj(depth: Int): Map<String, Any?> {
            need('{')
            val out = LinkedHashMap<String, Any?>()
            if (take('}')) return out
            do {
                space()
                if (i >= s.length || s[i] != '"') fail("expected a name in quotes")
                val k = string()
                need(':')
                out[k] = value(depth + 1)
            } while (take(','))
            need('}')
            return out
        }

        private fun list(depth: Int): List<Any?> {
            need('[')
            val out = ArrayList<Any?>()
            if (take(']')) return out
            do out.add(value(depth + 1)) while (take(','))
            need(']')
            return out
        }

        private fun string(): String {
            i++
            val out = StringBuilder()
            while (true) {
                if (i >= s.length) fail("text without closing quote")
                val c = s[i++]
                when {
                    c == '"' -> return out.toString()
                    c < ' ' -> fail("control character in text")
                    c != '\\' -> out.append(c)
                    else -> out.append(escape())
                }
            }
        }

        private fun escape(): Char {
            if (i >= s.length) fail("text without closing quote")
            return when (val c = s[i++]) {
                '"', '\\', '/' -> c
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    val hex = s.substring(i, minOf(i + 4, s.length))
                    if (hex.length < 4 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) fail("bad \\u escape")
                    i += 4
                    hex.toInt(16).toChar()
                }
                else -> fail("bad escape")
            }
        }
    }
}
