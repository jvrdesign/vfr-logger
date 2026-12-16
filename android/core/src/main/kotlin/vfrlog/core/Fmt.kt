package vfrlog.core

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Python-compatible "%" formatting for the formats used in tables/ramvars
 * (%.Nf, %d, %x, %X, with optional 0-padded width).
 *
 * Not String.format: that uses the phone's locale (a comma decimal separator
 * would break the CSV) and rounds half-up where Python/C round the exact
 * binary value half-even. tests/vectors.json checks this against Python.
 */
object Fmt {
    private val SPEC = Regex("^%(0?)(\\d*)(?:\\.(\\d+))?([fdxX])$")

    /** True for formats that need an integer (Python: fmt[-1] in "xXd"). */
    fun isInt(fmt: String) = fmt.last() in "xXd"

    /** Python round(): half to even. */
    fun pyRound(v: Double): Long = Math.rint(v).toLong()

    fun format(fmt: String, v: Double): String {
        val m = SPEC.matchEntire(fmt) ?: throw IllegalArgumentException("unsupported format $fmt")
        val (zero, width, prec, conv) = m.destructured
        val body = when (conv) {
            "f" -> {
                var s = BigDecimal(v).setScale(if (prec.isEmpty()) 6 else prec.toInt(), RoundingMode.HALF_EVEN)
                    .toPlainString()
                // C/Python keep the sign of values that round to zero ("-0.0").
                if ((v < 0 || (v == 0.0 && 1.0 / v < 0)) && !s.startsWith("-")) s = "-$s"
                s
            }
            // Python "%d" % float truncates; callers pass already-rounded values.
            "d" -> v.toLong().toString()
            "x" -> hex(v.toLong(), false)
            else -> hex(v.toLong(), true)
        }
        val w = if (width.isEmpty()) 0 else width.toInt()
        if (body.length >= w) return body
        return if (zero.isNotEmpty()) {
            if (body.startsWith("-")) "-" + body.substring(1).padStart(w - 1, '0') else body.padStart(w, '0')
        } else body.padStart(w, ' ')
    }

    private fun hex(n: Long, upper: Boolean): String {
        val s = java.lang.Long.toHexString(Math.abs(n))
        return (if (n < 0) "-" else "") + if (upper) s.uppercase() else s
    }

    /** Locale-independent String.format for log text only. */
    fun s(fmt: String, vararg args: Any?): String = String.format(java.util.Locale.ROOT, fmt, *args)
}
