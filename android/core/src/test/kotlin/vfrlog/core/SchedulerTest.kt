package vfrlog.core

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Mirrors tests/test_core.py Scheduling and SessionSim. */
class SchedulerTest {
    init { Example.install() }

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

    @Test
    fun sessionEndToEnd() {
        val ev = LinkedBlockingQueue<Event>()
        val s = Session({ SimTransport() }, { ev.put(it) }, listOf(
            Jobs.table(0x16, 0.0), Jobs.table(0xD1, 0.1), Jobs.table(0xD0, 0.0),
            Jobs.ram(RamVars.BY_KEY.getValue("Demo (example)/demo_u16"), 0.0),
        ))
        s.start()
        val deadline = System.currentTimeMillis() + 3000
        var id = 0; var tables = 0; var ram = 0
        while (System.currentTimeMillis() < deadline && !(id > 0 && tables >= 5 && ram >= 2)) {
            when (val e = ev.poll(100, TimeUnit.MILLISECONDS)) {
                is Event.Id -> { id++; assertTrue(e.matches) }
                is Event.Table -> tables++
                is Event.Ram -> ram++
                else -> {}
            }
        }
        s.stopSession()
        s.join(2000)
        assertTrue(tables >= 5, "tables=$tables")
        assertTrue(ram >= 2, "ram=$ram")
        assertFalse(s.isAlive)
    }
}
