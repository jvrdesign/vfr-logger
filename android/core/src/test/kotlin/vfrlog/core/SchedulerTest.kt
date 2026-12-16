package vfrlog.core

import kotlin.test.Test
import kotlin.test.assertTrue

/** Mirrors tests/test_core.py Scheduling. */
class SchedulerTest {
    @Test
    fun interleave() {
        val fast = Job("fast", 0.0, null)
        val slow = Job("slow", 1.0, null)
        val s = Scheduler(listOf(fast, slow))
        val order = mutableListOf<String>()
        var now = 0.0
        repeat(30) {
            val j = s.pick(now)!!
            order.add(j.name)
            now += 0.1
            s.finished(j, now, true)
        }
        // slow runs about once per second of simulated time, fast fills the rest
        assertTrue(order.count { it == "slow" } in 3..4)
        assertTrue(order.count { it == "fast" } > 20)
    }
}
