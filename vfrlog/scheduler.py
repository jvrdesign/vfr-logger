"""Interleaving scheduler: each job has its own interval.

interval_s = 0 means "as often as possible"; such jobs round-robin among
themselves while timed jobs (e.g. table 0x16 once a second) still get their
turn because the most-overdue job always runs first.
"""
import logging


class Job:
    def __init__(self, name, interval_s, action, enabled=True):
        self.name = name
        self.interval_s = interval_s
        self.action = action      # callable(client) -> event tuple to publish
        self.enabled = enabled
        self.next_due = 0.0
        self.runs = 0
        self.fails = 0
        self.last_ok = None


class Scheduler:
    def __init__(self, jobs, keepalive_s=1.0):
        self.jobs = list(jobs)
        self.keepalive_s = keepalive_s

    def pick(self, now):
        best = None
        for j in self.jobs:
            if j.enabled and j.next_due <= now:
                if best is None or j.next_due < best.next_due:
                    best = j
        return best

    def seconds_until_next(self, now):
        waits = [j.next_due - now for j in self.jobs if j.enabled]
        if not waits:
            return self.keepalive_s
        return max(0.0, min(waits))

    def finished(self, job, now, ok):
        job.runs += 1
        if ok:
            job.last_ok = now
        else:
            job.fails += 1
        job.next_due = now + job.interval_s

    def set_jobs(self, jobs):
        """Replace the job list (called from the GUI thread). Jobs keep their
        own next_due, so re-applied jobs are not all due at once. A single list
        assignment is atomic, so the worker sees either the old or the new list."""
        self.jobs = list(jobs)

    def reset(self):
        for j in self.jobs:
            j.next_due = 0.0


def table_job(table_id, interval_s, enabled=True):
    def action(client):
        data = client.read_table(table_id)
        return ("table", table_id, data, client.clock.wall())
    return Job("tbl%02X" % table_id, interval_s, action, enabled)


def ram_job(var, interval_s, enabled=True):
    """One RAM variable; 32-bit ones read both halves back to back."""
    log = logging.getLogger("ram")

    def action(client):
        chunks = [client.read_ram(addr) for addr, _ in var.read_plan()]
        raw = var.decode(chunks)
        # Parsed by log2csv.py (ram mode); keep the format stable.
        log.debug("RAMVAL %s raw=%d value=%s", var.key(), raw, var.text(raw))
        return ("ram", var.key(), raw, client.clock.wall())
    return Job("ram:" + var.key(), interval_s, action, enabled)
