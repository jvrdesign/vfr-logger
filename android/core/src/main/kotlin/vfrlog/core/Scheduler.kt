package vfrlog.core

/**
 * Interleaving scheduler: each job has its own interval. Port of
 * vfrlog/scheduler.py.
 *
 * intervalS = 0 means "as often as possible"; such jobs round-robin among
 * themselves while timed jobs (e.g. table 0x16 once a second) still get their
 * turn because the most-overdue job always runs first.
 */
class Job(
    val name: String,
    val intervalS: Double,
    val action: ((KwpClient) -> Event?)?,
    val enabled: Boolean = true,
) {
    var nextDue = 0.0
    var runs = 0
    var fails = 0
    var lastOk: Double? = null
}

class Scheduler(jobs: List<Job>, val keepaliveS: Double = 1.0) {
    /** Replaced whole from the UI thread; a reference swap is atomic. */
    @Volatile
    var jobs: List<Job> = jobs.toList()
        private set

    fun pick(now: Double): Job? {
        var best: Job? = null
        for (j in jobs) {
            if (j.enabled && j.nextDue <= now && (best == null || j.nextDue < best.nextDue)) best = j
        }
        return best
    }

    fun secondsUntilNext(now: Double): Double {
        val waits = jobs.filter { it.enabled }.map { it.nextDue - now }
        if (waits.isEmpty()) return keepaliveS
        return maxOf(0.0, waits.min())
    }

    fun finished(job: Job, now: Double, ok: Boolean) {
        job.runs += 1
        if (ok) job.lastOk = now else job.fails += 1
        job.nextDue = now + job.intervalS
    }

    /** Jobs keep their own nextDue, so re-applied jobs are not all due at once. */
    fun setJobs(jobs: List<Job>) { this.jobs = jobs.toList() }

    fun reset() { for (j in jobs) j.nextDue = 0.0 }
}

object Jobs {
    private val ramLog = Logger("ram")

    fun table(tableId: Int, intervalS: Double, enabled: Boolean = true) =
        Job(Fmt.s("tbl%02X", tableId), intervalS, { c -> Event.Table(tableId, c.readTable(tableId), c.clock.wall()) }, enabled)

    /** One RAM variable; 32-bit ones read both halves back to back. */
    fun ram(v: RamVar, intervalS: Double, enabled: Boolean = true) =
        Job("ram:" + v.key, intervalS, { c ->
            val chunks = v.readPlan().map { (addr, _) -> c.readRam(addr) }
            val raw = v.decode(chunks)
            // Parsed by log2csv.py (ram mode); keep the format stable.
            ramLog.d { "RAMVAL ${v.key} raw=$raw value=${v.text(raw)}" }
            Event.Ram(v.key, raw, c.clock.wall())
        }, enabled)
}
