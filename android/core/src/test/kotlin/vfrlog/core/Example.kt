package vfrlog.core

import java.io.File
import java.util.concurrent.CountDownLatch

/** tests/example.vfrvars (made-up variables), shared with the Python tests. */
object Example {
    fun bytes() = File(System.getProperty("vfrlog.vectors") ?: "../../tests/vectors.json").resolveSibling("example.vfrvars").readBytes()

    /** Stock variables plus the example file. */
    val VARIABLES = Variables(VarFile.parse(bytes()))
}

/** Time passes only when somebody waits, and then at once. at() plans what happens meanwhile. */
class FakeClock : Clock {
    var now = 1000.0
    private val plan = mutableListOf<Pair<Double, () -> Unit>>()

    fun at(t: Double, action: () -> Unit) {
        plan.add(1000.0 + t to action)
        plan.sortBy { it.first }
    }

    override fun mono() = now
    override fun wall() = 1765650000.0 + now
    override fun sleep(s: Double) = pass(null, s)
    override fun await(stop: CountDownLatch, s: Double) = pass(stop, s)

    private fun pass(stop: CountDownLatch?, s: Double) {
        val end = now + maxOf(0.0, s)
        while (plan.isNotEmpty() && plan[0].first <= end) {
            val (t, action) = plan.removeAt(0)
            now = maxOf(now, t)
            action()
            if (stop?.count == 0L) return
        }
        now = end
    }
}
