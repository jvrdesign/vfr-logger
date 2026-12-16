package vfrlog.core

import vfrlog.core.SimTransport.Fault
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Mirrors tests/test_run.py SessionFaults. Runs on the test's own thread; each scenario is minutes of bike time. */
class SessionTest {
    private class Result(val events: List<Pair<Double, Event>>, val sim: SimTransport) {
        val wakes = sim.wakes.map { it - 1000.0 }
        val ids = events.count { it.second is Event.Id }
        val lastTable get() = events.last { it.second is Event.Table }.first
        fun errors(text: String = "") = events.filter { (it.second as? Event.Error)?.text?.contains(text) == true }.map { it.first }
    }

    private fun run(until: Double, jobs: List<Job> = listOf(Jobs.table(0x16, 0.1)), plan: FakeClock.(SimTransport) -> Unit = {}): Result {
        val clock = FakeClock()
        val sim = SimTransport(ram = Example.VARIABLES.sim, clock = clock)
        val events = mutableListOf<Pair<Double, Event>>()
        val s = Session({ sim }, { events.add(clock.now - 1000.0 to it) }, jobs, clock = clock)
        clock.plan(sim)
        clock.at(until) { s.stopSession() }
        s.run()
        return Result(events, sim)
    }

    @Test
    fun lostLinkWaitsForSilenceThenWakesAgain() {
        val r = run(60.0) { sim -> at(10.0) { sim.fault = Fault.ECU_OFF }; at(12.0) { sim.fault = null } }
        assertEquals(2, r.ids)
        assertEquals(1, r.errors("3 consecutive failures").size)
        assertEquals(2, r.wakes.size)                       // the first wake after the silence worked
        assertEquals(10 + Session.REWAKE_WAIT_S, r.wakes[1], 0.2)
        assertTrue(r.lastTable > 59)
    }

    @Test
    fun shortNoiseReconnectsWithoutAWake() {
        val r = run(20.0) { sim -> at(10.0) { sim.dropNext = 3 } }
        assertEquals(2, r.ids)
        assertEquals(1, r.wakes.size)
    }

    @Test
    fun ignitionOffIsRetriedUntilItIsOn() {
        val r = run(60.0) { sim -> sim.fault = Fault.ECU_OFF; at(30.0) { sim.fault = null } }
        assertTrue(r.errors("no ECU reply after wake").size >= 3)
        assertEquals(1, r.ids)
        assertTrue(r.wakes.zipWithNext { a, b -> b - a }.min() >= Session.REWAKE_WAIT_S)
    }

    @Test
    fun wiringFaultsAreNamed() {
        for ((fault, text) in listOf(Fault.NO_12V to "no 12 V", Fault.NOT_FOLLOWING to "not following TX")) {
            val r = run(5.0) { sim -> sim.fault = fault }
            assertEquals(1, r.errors(text).size, text)
            assertEquals(0, r.ids)
        }
    }

    @Test
    fun adapterUnpluggedAndBack() {
        val r = run(40.0) { sim -> at(10.0) { sim.fault = Fault.UNPLUGGED }; at(15.0) { sim.fault = null } }
        val lost = r.errors("adapter: ")
        assertTrue(lost.size >= 2)
        assertEquals(2.0, lost[1] - lost[0], 0.1)
        assertEquals(2, r.ids)
        assertTrue(r.lastTable > 39)
    }

    @Test
    fun nothingSelectedKeepsTheLinkAlive() {
        val r = run(60.0, emptyList())
        assertEquals(1, r.wakes.size)
        assertEquals(0, r.errors().size)
    }

    @Test
    fun ramAndTables() {
        val u16 = Example.VARIABLES.byKey.getValue("Demo (example)/demo_u16")
        val r = run(3.0, listOf(Jobs.table(0x16, 0.0), Jobs.ram(u16, 0.0)))
        assertEquals(setOf(456L), r.events.mapNotNull { (it.second as? Event.Ram)?.raw }.toSet())
        assertTrue(r.events.count { it.second is Event.Table } > 5)
    }
}
