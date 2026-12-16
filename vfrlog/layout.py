"""The columns of one recording file set, and which update fills each of them.

The only place that names columns and sources. A column's src is the text in
the data rows' src column when that column got a new value; .units.csv states it
per column, so a reader never has to guess it from the name.
Port: android/core RecordingLayout.kt.

Names: "<table hex>.<field>" (src "<table hex>"), "ram.<name>" (src = the column
name) and the GPS_COLUMNS (src "gps"). When two RAM groups share a variable
name, the second one is "ram.<first word of the group>.<name>".
"""
from collections import namedtuple

from .tables import TABLES

Column = namedtuple("Column", "name unit source note src")

# GPS columns (phone): name, unit, fmt, note. A fix is a 6-tuple in this
# order; a value may be None (no altitude / heading / accuracy in that fix).
GPS_COLUMNS = (
    ("gps.lat", "deg", "%.7f", "WGS84 latitude"),
    ("gps.lon", "deg", "%.7f", "WGS84 longitude"),
    ("gps.speed_kmh", "km/h", "%.1f", "GPS ground speed"),
    ("gps.alt_m", "m", "%.1f", "altitude above the WGS84 ellipsoid"),
    ("gps.heading", "deg", "%.1f", "course over ground, 0 = north, clockwise"),
    ("gps.acc_m", "m", "%.1f", "horizontal accuracy (68 % radius)"),
)
GPS_SOURCE = "phone GPS"
GPS_SRC = "gps"


def table_src(tid):
    return "%02X" % tid


class RecordingLayout:
    """Unknown tables and RAM keys are left out."""

    def __init__(self, table_ids, ram_keys, variables, gps=False):
        self.variables = variables
        self.gps = bool(gps)
        self.columns = []
        self.table_cols = {}        # table id -> [(column index, field)]
        self.ram_cols = {}          # RAM key -> column index
        for tid in table_ids:
            if tid not in TABLES:
                continue
            self.table_cols[tid] = []
            for f in TABLES[tid].fields:
                self.table_cols[tid].append((len(self.columns), f))
                self.columns.append(Column("%s.%s" % (table_src(tid), f.name), f.unit, "table 0x%02X" % tid,
                                           f.note, table_src(tid)))
        names = set(c.name for c in self.columns)
        for key in ram_keys:
            v = variables.by_key.get(key)
            if v is None:
                continue
            name = "ram." + v.name
            if name in names:
                name = "ram.%s.%s" % (v.group.split()[0], v.name)
            names.add(name)
            self.ram_cols[key] = len(self.columns)
            self.columns.append(Column(name, v.unit, "RAM %08X %s" % (v.address, v.kind), v.note, name))
        self.gps_col = len(self.columns)
        if self.gps:
            self.columns += [Column(name, unit, GPS_SOURCE, note, GPS_SRC) for name, unit, _fmt, note in GPS_COLUMNS]
