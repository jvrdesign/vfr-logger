package vfrlog.core

/** Seconds as Double, like Python's time.perf_counter() / time.time(). */
object Clock {
    /** Monotonic, for timeouts and intervals (perf_counter). */
    fun mono(): Double = System.nanoTime() / 1e9

    /** Wall clock, for timestamps in events and recordings (time.time). */
    fun wall(): Double = System.currentTimeMillis() / 1000.0

    fun sleep(s: Double) {
        if (s <= 0) return
        val ns = (s * 1e9).toLong()
        Thread.sleep(ns / 1_000_000, (ns % 1_000_000).toInt())
    }
}
