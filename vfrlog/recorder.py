"""Record decoded values to CSV for graphing, plus a raw stream for replay.

One recording = three files in logs/, sharing a name rec_YYYYMMDD_HHMMSS:

  .csv        wide, one row per received update (any table or RAM variable).
              Columns: t (s since start), time (wall clock), src (what just
              updated), then one column per value. Values are sample-and-hold:
              each row carries the latest value of every column, empty until
              the first one arrives. Opens as-is in a spreadsheet, pandas,
              MegaLogViewer etc. Only the `src` column says which value is new.
  .units.csv  column, unit, source, note, src  (one row per data column; src =
              the data rows that bring a new value for it).
  .raw.csv    t, time, kind, id, addr, data: the undecoded stream
              (table: id = table hex, data = payload hex; ram: id = group/name
              key, addr, data = raw int) plus status and error lines.
              Lets a log be re-decoded after a scaling fix, and is the input
              for a later replay.

Column names and sources: layout.py. Phone recordings with gps=True also have
rows with src "gps" and raw kind "gps" (the six values space separated, "-" for
a missing one). Numbers are written plain (hex fields as decimal, gear N as 0,
"between gears" as empty).

If the polled tables / RAM selection change while recording, the recorder
closes the current files and starts a new set (columns are fixed per file);
t keeps counting from the original Record press across the parts.

Plain classes, csv module only: ports to Kotlin as a writer + data classes.
"""
import csv
import os
import time

from .clock import SYSTEM
from .layout import GPS_COLUMNS, GPS_SRC, table_src

FLUSH_S = 1.0       # flush at most once a second (crash leaves <= 1 s unwritten)


def number(fmt, v):
    if v is None:
        return ""
    if fmt[-1] in "xXd":
        return str(int(round(v)))
    return fmt % v


def create_file(path):
    return open(path, "w", newline="", encoding="utf-8")


class Recorder:
    def __init__(self, directory="logs", prefix="rec", clock=SYSTEM, create=create_file):
        """create(path) opens a file for writing; tests pass one that fails."""
        self.directory = directory
        self.prefix = prefix
        self.clock = clock
        self.create = create
        self.path = None        # base path without extension, None when not recording
        self.rows = 0
        self.layout = None      # RecordingLayout of the current file set
        self._files = []

    @property
    def active(self):
        return self.path is not None

    # ---- lifecycle -------------------------------------------------------
    def start(self, layout, t0=None):
        """layout: RecordingLayout. t0: time base for the t column (set_layout passes
        the old one so t keeps running across file parts). If a file cannot be
        written, nothing is recording afterwards and the OSError is passed on."""
        self.stop()
        os.makedirs(self.directory, exist_ok=True)
        stamp = time.strftime("%Y%m%d_%H%M%S", time.localtime(self.clock.wall()))
        base = os.path.join(self.directory, "%s_%s" % (self.prefix, stamp))
        n = 1
        while os.path.exists(base + ".csv"):
            n += 1
            base = os.path.join(self.directory, "%s_%s_%d" % (self.prefix, stamp, n))
        self.layout = layout
        self.values = [""] * len(layout.columns)
        self.rows = 0
        self.t0 = self.clock.wall() if t0 is None else t0
        self._last_flush = self.clock.wall()
        try:
            with self.create(base + ".units.csv") as f:
                w = csv.writer(f)
                w.writerow(["column", "unit", "source", "note", "src"])
                w.writerows(layout.columns)
            self._data = csv.writer(self._open(base + ".csv"))
            self._data.writerow(["t", "time", "src"] + [c.name for c in layout.columns])
            self._raw = csv.writer(self._open(base + ".raw.csv"))
            self._raw.writerow(["t", "time", "kind", "id", "addr", "data"])
            self._raw_row(self.t0, "layout", "", "", " ".join(c.name for c in layout.columns))
        except Exception:
            self._close()
            raise
        self.path = base
        return base

    def stop(self):
        self._close()
        self.path = None

    def set_layout(self, layout):
        """Starts a new file set if the columns change; returns its base path, else None."""
        if self.active and layout.columns != self.layout.columns:
            self.note("status", "layout changed, continuing in a new file", self.clock.wall())
            return self.start(layout, t0=self.t0)
        return None

    def _open(self, path):
        f = self.create(path)
        self._files.append(f)
        return f

    def _close(self):
        files, self._files = self._files, []
        for f in files:
            try:
                f.close()
            except OSError:
                pass

    # ---- data ------------------------------------------------------------
    def on_table(self, tid, data, ts):
        if not self.active or ts < self.t0:    # polled before Record was pressed
            return
        self._raw_row(ts, "table", table_src(tid), "", data.hex(" ").upper())
        cols = self.layout.table_cols.get(tid)
        if cols is None:
            return
        for i, f in cols:
            self.values[i] = number(f.fmt, f.value(data))
        self._data_row(ts, table_src(tid))

    def on_ram(self, key, raw, ts):
        if not self.active or ts < self.t0:
            return
        v = self.layout.variables.by_key[key]
        self._raw_row(ts, "ram", key, "%08X" % v.address, raw)
        i = self.layout.ram_cols.get(key)
        if i is None:
            return
        self.values[i] = number(v.fmt, v.value(raw))
        self._data_row(ts, self.layout.columns[i].src)

    def on_gps(self, fix, ts):
        """fix: (lat, lon, speed_kmh, alt_m, heading, acc_m), None for a missing value."""
        if not self.active or not self.layout.gps or ts < self.t0:
            return
        cells = [number(c[2], v) for c, v in zip(GPS_COLUMNS, fix)]
        self._raw_row(ts, "gps", "", "", " ".join(c or "-" for c in cells))
        at = self.layout.gps_col
        self.values[at:at + len(cells)] = cells
        self._data_row(ts, GPS_SRC)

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
        now = self.clock.wall()
        if now - self._last_flush >= FLUSH_S:
            for f in self._files:
                f.flush()
            self._last_flush = now
