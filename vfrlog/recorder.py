"""Record decoded values to CSV for graphing, plus a raw stream for replay.

One recording = three files in logs/, sharing a name rec_YYYYMMDD_HHMMSS:

  .csv        wide, one row per received update (any table or RAM variable).
              Columns: t (s since start), time (wall clock), src (what just
              updated), then one column per value. Values are sample-and-hold:
              each row carries the latest value of every column, empty until
              the first one arrives. Opens as-is in a spreadsheet, pandas,
              MegaLogViewer etc. Only the `src` column says which value is new.
  .units.csv  column, unit, source, note  (one row per data column).
  .raw.csv    t, time, kind, id, addr, data: the undecoded stream
              (table: id = table hex, data = payload hex; ram: id = group/name
              key, addr, data = raw int) plus status and error lines.
              Lets a log be re-decoded after a scaling fix, and is the input
              for a later replay.

Column names: "<table hex>.<field>" (e.g. 16.rpm, D0.knock_1),
"ram.<name>" and, when started with gps=True (the phone), the GPS_COLUMNS
"gps.*" after the RAM columns (data rows with src "gps", raw kind "gps" with
the six values space separated, "-" for a missing one). Numbers are written plain (hex fields as decimal, gear N as 0,
"between gears" as empty).

If the polled tables / RAM selection change while recording, the recorder
closes the current files and starts a new set (columns are fixed per file);
t keeps counting from the original Record press across the parts.

Plain classes, csv module only: ports to Kotlin as a writer + data classes.
"""
import csv
import os
import time

from .ramvars import BY_KEY
from .tables import TABLES

FLUSH_S = 1.0       # flush at most once a second (crash leaves <= 1 s unwritten)


def number(fmt, v):
    if v is None:
        return ""
    if fmt[-1] in "xXd":
        return str(int(round(v)))
    return fmt % v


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


def table_column(tid, field):
    return "%02X.%s" % (tid, field.name)


def ram_column(key):
    return "ram." + BY_KEY[key].name


class Recorder:
    def __init__(self, directory="logs", prefix="rec"):
        self.directory = directory
        self.prefix = prefix
        self.path = None        # base path without extension, None when not recording
        self.rows = 0
        self.layout = None      # (table ids, ram keys)
        self.gps = False        # GPS columns in the current file set

    @property
    def active(self):
        return self.path is not None

    # ---- lifecycle -------------------------------------------------------
    def start(self, table_ids, ram_keys, t0=None, gps=False):
        """t0: time base for the t column (set_layout passes the old one so
        t keeps running across file parts). gps: add the GPS_COLUMNS."""
        self.stop()
        os.makedirs(self.directory, exist_ok=True)
        stamp = time.strftime("%Y%m%d_%H%M%S")
        base = os.path.join(self.directory, "%s_%s" % (self.prefix, stamp))
        n = 1
        while os.path.exists(base + ".csv"):
            n += 1
            base = os.path.join(self.directory, "%s_%s_%d" % (self.prefix, stamp, n))
        self.layout = (tuple(t for t in table_ids if t in TABLES), tuple(ram_keys))
        self.columns = []                         # (name, unit, source, note)
        self.table_cols = {}                      # tid -> [(column index, field)]
        self.ram_cols = {}                        # key -> column index
        for tid in self.layout[0]:
            self.table_cols[tid] = []
            for f in TABLES[tid].fields:
                self.table_cols[tid].append((len(self.columns), f))
                self.columns.append((table_column(tid, f), f.unit, "table 0x%02X" % tid, f.note))
        names = set(c[0] for c in self.columns)
        for key in self.layout[1]:
            v = BY_KEY[key]
            name = ram_column(key)
            if name in names:                     # same name in two groups: qualify it
                name = "ram.%s.%s" % (v.group.split()[0], v.name)
            names.add(name)
            self.ram_cols[key] = len(self.columns)
            self.columns.append((name, v.unit, "RAM %08X %s" % (v.address, v.kind), v.note))
        self.gps = bool(gps)
        self.gps_col = len(self.columns)
        if self.gps:
            for name, unit, _fmt, note in GPS_COLUMNS:
                self.columns.append((name, unit, GPS_SOURCE, note))
        self.values = [""] * len(self.columns)

        with open(base + ".units.csv", "w", newline="", encoding="utf-8") as f:
            w = csv.writer(f)
            w.writerow(["column", "unit", "source", "note"])
            w.writerows(self.columns)
        self._data_f = open(base + ".csv", "w", newline="", encoding="utf-8")
        self._data = csv.writer(self._data_f)
        self._data.writerow(["t", "time", "src"] + [c[0] for c in self.columns])
        self._raw_f = open(base + ".raw.csv", "w", newline="", encoding="utf-8")
        self._raw = csv.writer(self._raw_f)
        self._raw.writerow(["t", "time", "kind", "id", "addr", "data"])
        self.path = base
        self.rows = 0
        self.t0 = time.time() if t0 is None else t0
        self._last_flush = time.time()
        self._raw_row(self.t0, "layout", "", "", " ".join(c[0] for c in self.columns))
        return base

    def stop(self):
        if self.path is None:
            return
        for f in (self._data_f, self._raw_f):
            try:
                f.close()
            except OSError:
                pass
        self.path = None

    def set_layout(self, table_ids, ram_keys):
        """Call on Apply. Starts a new file set if the columns would change."""
        new = (tuple(t for t in table_ids if t in TABLES), tuple(ram_keys))
        if self.active and new != self.layout:
            self.note("status", "layout changed, continuing in a new file", time.time())
            return self.start(*new, t0=self.t0, gps=self.gps)
        return None

    # ---- data ------------------------------------------------------------
    def on_table(self, tid, data, ts):
        if not self.active or ts < self.t0:    # polled before Record was pressed
            return
        self._raw_row(ts, "table", "%02X" % tid, "", data.hex(" ").upper())
        cols = self.table_cols.get(tid)
        if cols is None:
            return
        for i, f in cols:
            self.values[i] = number(f.fmt, f.value(data))
        self._data_row(ts, "%02X" % tid)

    def on_ram(self, key, raw, ts):
        if not self.active or ts < self.t0:
            return
        v = BY_KEY[key]
        self._raw_row(ts, "ram", key, "%08X" % v.address, raw)
        i = self.ram_cols.get(key)
        if i is None:
            return
        self.values[i] = number(v.fmt, v.value(raw))
        self._data_row(ts, "ram." + v.name)

    def on_gps(self, fix, ts):
        """fix: (lat, lon, speed_kmh, alt_m, heading, acc_m), None for a missing value."""
        if not self.active or not self.gps or ts < self.t0:
            return
        cells = [number(c[2], v) for c, v in zip(GPS_COLUMNS, fix)]
        self._raw_row(ts, "gps", "", "", " ".join(c or "-" for c in cells))
        self.values[self.gps_col:self.gps_col + len(cells)] = cells
        self._data_row(ts, "gps")

    def note(self, kind, text, ts):
        """status / error lines: raw stream only (marks gaps, reconnects)."""
        if self.active:
            self._raw_row(ts, kind, "", "", text)

    # ---- internals -------------------------------------------------------
    def _stamp(self, ts):
        return ["%.3f" % (ts - self.t0),
                time.strftime("%H:%M:%S", time.localtime(ts)) + ".%03d" % int((ts % 1) * 1000)]

    def _data_row(self, ts, src):
        self._data.writerow(self._stamp(ts) + [src] + self.values)
        self.rows += 1
        self._maybe_flush(ts)

    def _raw_row(self, ts, kind, ident, addr, data):
        self._raw.writerow(self._stamp(ts) + [kind, ident, addr, data])
        self._maybe_flush(ts)

    def _maybe_flush(self, ts):
        now = time.time()
        if now - self._last_flush >= FLUSH_S:
            self._data_f.flush()
            self._raw_f.flush()
            self._last_flush = now
