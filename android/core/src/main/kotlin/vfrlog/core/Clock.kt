package vfrlog.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Time as the session, client, simulator and recorder see it; seconds as
 * Double. They take a clock so that tests can run minutes of waiting (wake,
 * reconnect) at once. `Clock` itself is the real one. Port of vfrlog/clock.py.
 */
interface Clock {
    /** Monotonic, for timeouts and intervals (perf_counter). */
    fun mono(): Double

    /** Wall clock, for timestamps in events and recordings (time.time). */
    fun wall(): Double

    fun sleep(s: Double)

    /** Sleep s seconds, or until [stop] is released. */
    fun await(stop: CountDownLatch, s: Double)

    companion object : Clock {
        override fun mono(): Double = System.nanoTime() / 1e9

        override fun wall(): Double = System.currentTimeMillis() / 1000.0

        override fun sleep(s: Double) {
            if (s <= 0) return
            val ns = (s * 1e9).toLong()
            Thread.sleep(ns / 1_000_000, (ns % 1_000_000).toInt())
        }

        override fun await(stop: CountDownLatch, s: Double) {
            if (s > 0) stop.await((s * 1000).toLong(), TimeUnit.MILLISECONDS)
        }
    }
}
