"""One logging run: the session, the recording and the live values together.

The GUI presses its buttons here and shows snapshot(); every rule that joins
the parts lives in this file:
  - session events go to the recording first, then into the state;
  - a recording that cannot be written stops with an error, the session goes on;
  - a new selection changes the polled jobs, the recording's columns (a new file
    set) and the state together;
  - the RAM variables never change under a session or an open recording;
  - events of a session that was given up are ignored.

Recording does not need a session and is not stopped with one; a caller that
wants that calls stop_recording() too.

Thread-safe: the session thread brings the events, any thread may call the
rest. stop() waits for the session thread. Port: android/core LoggingRun.kt.
"""
import copy
import logging
import threading
import time
from collections import deque

from . import kwp, pollconfig, ramvars
from .clock import SYSTEM
from .layout import RecordingLayout
from .recorder import Recorder, create_file
from .session import Session

log = logging.getLogger("run")

MAX_ERRORS = 40
RATE_WINDOW_S = 2.0
RAM = "ram"                 # rates key: all RAM replies together


class RunState:
    def __init__(self, config, variables):
        self.config = config            # what is (or will be) polled; only variables that exist
        self.variables = variables      # ramvars.Variables in use
        self.variables_pending = False  # others are waiting for the session and recording to end
        self.errors = []                # newest first, "HH:MM:SS text", of this session
        self.error_count = 0            # ever; tells a display which errors are new
        self.recording = False
        self.rec_path = None            # base path of the last recording
        self.rec_rows = 0
        self.clear_session()

    def clear_session(self):
        self.running = False
        self.connected = False
        self.status = "idle"
        self.wake = None                # dict, see transport.wake()
        self.id_data = None
        self.id_match = None
        self.stats = {}
        self.tables = {}                # table id -> (bytes, time)
        self.ram = {}                   # RAM key -> (raw int, time)
        self.rates = {}                 # table id, RAM key or RAM -> replies per second
        self.errors = []


class LoggingRun:
    def __init__(self, variables=ramvars.STOCK, config=pollconfig.DEFAULT, clock=SYSTEM, create=create_file):
        """create(path) opens a recording file; tests pass one that fails."""
        self._lock = threading.RLock()
        self._clock = clock
        self._create = create
        self._wanted = config           # as given: may name variables of another file
        self._pending = None            # Variables waiting to be used
        self._session = None
        self._recorder = None
        self._rec_note = None
        self._times = {}                # rates key -> deque of reply times
        self._st = RunState(config.normalized(variables), variables)

    def snapshot(self):
        with self._lock:
            st = copy.copy(self._st)
            for name in ("stats", "tables", "ram", "rates", "errors"):
                setattr(st, name, copy.copy(getattr(st, name)))
            return st

    # ---- session -----------------------------------------------------------
    def start(self, open_transport, echo_mode=kwp.ECHO_AUTO):
        """Connect with the selection in use. False if a session is still there."""
        with self._lock:
            if self._session is not None:
                return False
            st = self._st
            st.clear_session()
            st.running, st.status = True, "starting"
            self._times.clear()
            s = Session(open_transport, lambda ev: self._on_event(s, ev), st.config.jobs(st.variables),
                        echo_mode=echo_mode, clock=self._clock)
            self._session = s
            s.start()
            return True

    def stop(self, timeout_s=5.0):
        """Disconnect and wait until the adapter is closed, so that a quick re-connect
        does not find it open. Returns False if that took too long."""
        with self._lock:
            s = self._session
        if s is None:
            return True
        s.stop()
        s.join(timeout_s)
        with self._lock:
            if self._session is not s:
                return True             # another stop() was first
            self._session = None
            ended = not s.is_alive()
            if not ended:
                self.error("the connection did not end within %.0f s; the cable may still be in use" % timeout_s)
            self._st.running = self._st.connected = False
            self._use_pending()
            return ended

    # ---- what is polled ------------------------------------------------------
    def apply(self, config):
        """Use a new selection: at once for a session and a recording, else from the next start."""
        with self._lock:
            self._wanted = config
            st = self._st
            st.config = c = config.normalized(st.variables)
            log.info("apply: tables=%s ram=%s@%ss keys=%s",
                     ",".join("%02X@%s" % (t.id, t.interval_s) for t in c.tables if t.enabled),
                     "on" if c.ram_enabled else "off", c.ram_interval_s, ",".join(c.record_ram))
            if self._session is not None:
                self._session.set_jobs(c.jobs(st.variables))
            st.tables = {k: v for k, v in st.tables.items() if k in c.record_tables}
            st.ram = {k: v for k, v in st.ram.items() if k in c.record_ram}
            st.rates = {k: v for k, v in st.rates.items() if k in st.tables or k in st.ram or (k == RAM and st.ram)}
            if self._recorder is None:
                return
            try:
                path = self._recorder.set_layout(self._layout(self._recorder.layout.gps))
                if path:
                    log.info("recording continues in %s.csv (columns changed)", path)
                    self._recording_started(path)
            except Exception as e:
                self._recording_failed("cannot continue the recording with the new columns: %s" % e)

    def set_variables(self, variables):
        """Use other RAM variables. While a session or recording runs they wait until
        both have ended. Returns True if they are in use now."""
        with self._lock:
            self._pending = variables
            self._st.variables_pending = True
            return self._use_pending()

    def _use_pending(self):
        if self._pending is None:
            return True
        if self._session is not None or self._recorder is not None:
            return False
        self._st.variables, self._pending = self._pending, None
        self._st.variables_pending = False
        self._st.config = self._wanted.normalized(self._st.variables)
        return True

    # ---- recording -----------------------------------------------------------
    def start_recording(self, directory, gps=False, note=None):
        """Returns False if it could not start (see errors) or one is running already.
        gps: add the GPS columns. note: status text written into every file set."""
        with self._lock:
            if self._recorder is not None:
                return False
            self._rec_note = note
            self._recorder = Recorder(directory, clock=self._clock, create=self._create)
            try:
                path = self._recorder.start(self._layout(gps))
                log.info("recording to %s.csv, columns=%d", path, len(self._recorder.layout.columns))
                self._recording_started(path)
            except Exception as e:
                self._recording_failed("cannot record: %s" % e)
                return False
            return True

    def stop_recording(self):
        with self._lock:
            r = self._recorder
            if r is None:
                return
            log.info("recording stopped: %s (%d rows)", r.path, r.rows)
            r.stop()
            self._recorder = None
            self._st.recording = False
            self._use_pending()

    def note(self, text):
        """A status line from outside the session: log and recording, not the state."""
        with self._lock:
            log.info(text)
            self._record(lambda r: r.note("status", text, self._clock.wall()))

    def on_gps(self, fix, ts):
        with self._lock:
            self._record(lambda r: r.on_gps(fix, ts))

    def _layout(self, gps):
        c = self._st.config
        return RecordingLayout(c.record_tables, c.record_ram, self._st.variables, gps)

    def _recording_started(self, path):
        if self._rec_note:
            self._recorder.note("status", self._rec_note, self._clock.wall())
        self._st.recording, self._st.rec_path, self._st.rec_rows = True, path, 0

    def _recording_failed(self, text):
        self.error(text)
        self.stop_recording()

    def _record(self, write):
        """One write to the recording, if any."""
        if self._recorder is None:
            return
        try:
            write(self._recorder)
            self._st.rec_rows = self._recorder.rows
        except Exception as e:
            self._recording_failed("recording stopped, write failed: %s" % e)

    # ---- events ----------------------------------------------------------------
    def error(self, text):
        """A problem the user must see, from here or from the program around it."""
        log.error("ERROR %s", text)
        self._add_error(text)

    def _add_error(self, text):
        with self._lock:
            self._st.errors = ([time.strftime("%H:%M:%S ") + text] + self._st.errors)[:MAX_ERRORS]
            self._st.error_count += 1

    def _rate(self, key, ts):
        q = self._times.setdefault(key, deque())
        q.append(ts)
        while q[0] < ts - RATE_WINDOW_S:
            q.popleft()
        self._st.rates[key] = (len(q) - 1) / max(q[-1] - q[0], 1e-3) if len(q) > 1 else 0.0

    def _on_event(self, session, ev):
        with self._lock:
            if session is not self._session:
                return
            st, kind = self._st, ev[0]
            st.connected = session.connected
            if kind in ("status", "error"):
                self._record(lambda r: r.note(kind, ev[1], self._clock.wall()))
                if kind == "status":
                    st.status = ev[1]
                else:
                    self._add_error(ev[1])
            elif kind == "wake":
                st.wake = ev[1]
            elif kind == "id":
                st.id_data, st.id_match = ev[1], ev[2]
            elif kind == "stats":
                st.stats = ev[1]
            elif kind == "table":
                tid, data, ts = ev[1:]
                self._record(lambda r: r.on_table(tid, data, ts))
                if tid in st.config.record_tables:      # not a late reply to a job just removed
                    st.tables[tid] = (data, ts)
                    self._rate(tid, ts)
            elif kind == "ram":
                key, raw, ts = ev[1:]
                self._record(lambda r: r.on_ram(key, raw, ts))
                if key in st.config.record_ram:
                    st.ram[key] = (raw, ts)
                    self._rate(key, ts)
                    self._rate(RAM, ts)
