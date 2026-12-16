"""What a logging run polls: which tables (each with its interval) and which RAM
variables (one shared interval). Port: android/core PollConfig.kt, checked by
the "poll" section of tests/vectors.json.

An interval of 0 means "as often as possible" (round-robin with the other 0
jobs). A selection only names tables and variables; kwp.py checks every request
again before sending.
"""
import math
from collections import namedtuple

from .scheduler import ram_job, table_job
from .tables import TABLES

BYTE_MS = 0.96                              # 10400 baud 8N1
TURNAROUND_MS = 7.0                         # ECU ~4 ms + USB/latency (measured)
RAM_TXN_MS = 17 * BYTE_MS + TURNAROUND_MS   # req 6 + echo 6 + reply 5


def table_txn_ms(n):
    return (15 + n) * BYTE_MS + TURNAROUND_MS      # req 5 + echo 5 + reply 5+n


def parse_interval(text):
    """Seconds typed by the user: negative becomes 0, None if it is not a number."""
    try:
        v = float(text)
    except ValueError:
        return None
    return max(0.0, v) if math.isfinite(v) else None


TableSetting = namedtuple("TableSetting", "id enabled interval_s")


class PollConfig(namedtuple("PollConfig", "tables ram_enabled ram_interval_s ram_keys")):
    __slots__ = ()

    def normalized(self, variables):
        """Known RAM keys only, in display order, no duplicates."""
        wanted = set(self.ram_keys)
        return self._replace(ram_keys=tuple(v.key() for v in variables.all if v.key() in wanted))

    @property
    def record_tables(self):
        return [t.id for t in self.tables if t.enabled]

    @property
    def record_ram(self):
        return list(self.ram_keys) if self.ram_enabled else []

    def jobs(self, variables):
        c = self.normalized(variables)
        return ([table_job(t.id, t.interval_s) for t in c.tables if t.enabled]
                + [ram_job(variables.by_key[k], c.ram_interval_s) for k in c.record_ram])

    def line_load(self, variables):
        """(share of line time needed by jobs with an interval, number of 0-interval
        jobs sharing the rest). Above 1.0 the intervals stretch."""
        c = self.normalized(variables)
        costs = [(table_txn_ms(TABLES[t.id].length), t.interval_s) for t in c.tables if t.enabled]
        costs += [(RAM_TXN_MS * len(variables.by_key[k].read_plan()), c.ram_interval_s) for k in c.record_ram]
        load, fill = 0.0, 0
        for ms, interval in costs:
            if interval > 0:
                load += ms / (interval * 1000.0)
            else:
                fill += 1
        return load, fill


DEFAULT = PollConfig(
    (TableSetting(0x16, True, 0.0), TableSetting(0x21, True, 0.25),
     TableSetting(0xD0, True, 0.25), TableSetting(0xD1, True, 0.1)),
    ram_enabled=True, ram_interval_s=0.0, ram_keys=())
