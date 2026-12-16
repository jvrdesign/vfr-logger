"""Worker thread: open adapter, wake ECU, verify identity, run the scheduler.

Publishes events as tuples to a callback, on this thread; logrun.py turns them
into the state the GUI shows.
Events:
  ("status", text)          ("error", text)
  ("wake", dict)            ("id", data_bytes, matches_expected)
  ("table", id, data, ts)   ("stats", dict)
  ("ram", key, raw_int, ts)
Kotlin port: Session.kt, with the same events as a sealed class.
"""
import logging
import threading
import traceback

from . import kwp
from .clock import SYSTEM
from .scheduler import Scheduler
from .tables import EXPECTED_ID_PREFIX
from .transport import TransportError

log = logging.getLogger("session")

# The ECU accepts a new wake only after about 5.5 s of silence. Wait a bit longer.
REWAKE_WAIT_S = 6.5
FAILS_BEFORE_RECONNECT = 3


class Session(threading.Thread):
    def __init__(self, open_transport, events, jobs, echo_mode=kwp.ECHO_AUTO, keepalive_s=1.0, clock=SYSTEM):
        """open_transport() makes (does not open) the adapter; called again after it was lost.
        events(event) is called on this thread for every event."""
        threading.Thread.__init__(self, name="kline-session", daemon=True)
        self.make_transport = open_transport
        self.clock = clock
        self.events = events
        self.sched = Scheduler(jobs, keepalive_s)
        self.echo_mode = echo_mode
        self._stop_evt = threading.Event()
        self.transport = None
        self.client = None
        self.connected = False
        self.last_ok = 0.0          # clock.mono() of last successful transaction
        self.consecutive_fails = 0
        self.connects = 0

    def stop(self):
        self._stop_evt.set()

    def set_jobs(self, jobs):
        """Swap the polled job set while running (GUI Apply)."""
        log.info("job set: %s", ", ".join("%s@%.3fs" % (j.name, j.interval_s) for j in jobs))
        self.sched.set_jobs(jobs)

    def post(self, *event):
        self.events(event)

    def status(self, text):
        log.info("STATUS %s", text)
        self.post("status", text)

    def error(self, text):
        log.error("ERROR %s", text)
        self.post("error", text)

    def sleep(self, s):
        self.clock.wait(self._stop_evt, s)

    # ---- main loop -------------------------------------------------------
    def run(self):
        log.info("session start echo=%s", self.echo_mode)
        try:
            while not self._stop_evt.is_set():
                try:
                    if self.transport is None:
                        self.open_transport()
                    if not self.connected:
                        self.connect()
                    else:
                        self.poll_once()
                except TransportError as e:
                    self.error("adapter: %s" % e)
                    self.drop_transport()
                    self.sleep(2.0)
                except Exception as e:
                    # Unknown failure: log everything, back off, keep going.
                    log.error("unexpected: %s\n%s", e, traceback.format_exc())
                    self.post("error", "unexpected: %s" % e)
                    self.connected = False
                    self.drop_transport()
                    self.sleep(2.0)
        finally:
            self.drop_transport()
            self.status("stopped")
            log.info("session end; stats=%s", self.client.stats if self.client else None)

    def open_transport(self):
        t = self.make_transport()
        self.status("opening adapter %s" % t.serial_number)
        t.open()
        self.transport = t
        self.client = kwp.KwpClient(t, echo_mode=self.echo_mode, clock=self.clock)

    def drop_transport(self):
        self.connected = False
        if self.transport is not None:
            try:
                self.transport.close()
            except Exception as e:
                log.warning("close failed: %s", e)
        self.transport = None

    # ---- connect ---------------------------------------------------------
    def try_ping(self, attempts):
        for i in range(attempts):
            try:
                self.client.ping()
                self.last_ok = self.clock.mono()
                return True
            except kwp.KwpError:
                pass
            if self._stop_evt.is_set():
                return False
        return False

    def connect(self):
        # If the ECU link is still alive (e.g. program restarted within ~5 s),
        # a ping works without a wake; a wake pulse would only corrupt a byte.
        self.status("checking for live ECU link (ping without wake)")
        if self.try_ping(1):
            log.info("ECU answered without wake")
        else:
            since = self.clock.mono() - self.last_ok
            if self.last_ok and since < REWAKE_WAIT_S:
                wait = REWAKE_WAIT_S - since
                self.status("waiting %.1fs for ECU K-line timeout before re-wake" % wait)
                self.sleep(wait)
                if self._stop_evt.is_set():
                    return
            self.status("waking ECU (70 ms low / 130 ms high)")
            w = self.transport.wake()
            self.post("wake", w)
            if not w["rxd_high_during_high"]:
                # With no 12 V the Si9241A holds RXD low permanently.
                self.error("RXD low while K-line should idle high: adapter K-line side has no 12 V, "
                           "or K-line shorted to ground")
            elif not w["rxd_low_during_low"]:
                self.error("RXD stayed high while TXD drove low: K-line pulled up but not following TX "
                           "(wiring/transceiver fault)")
            else:
                log.info("RXD followed TXD during wake: transceiver powered, line OK")
            if not self.try_ping(3):
                self.error("no ECU reply after wake; retry in %.0fs (ignition on? cable on K-line?)"
                           % REWAKE_WAIT_S)
                self.sleep(REWAKE_WAIT_S)
                return
        self.connects += 1
        self.status("ECU answered ping (connect #%d, echo=%s)" % (self.connects, self.client.echo_seen))
        self.check_identity()
        self.connected = True
        self.consecutive_fails = 0
        self.sched.reset()

    def check_identity(self):
        try:
            data = self.client.read_table(0x00)
        except kwp.KwpError as e:
            self.error("identity read failed: %s" % e)
            return
        self.last_ok = self.clock.mono()
        match = data[:5] == EXPECTED_ID_PREFIX
        log.info("ECU ID table 0x00 = %s (expected prefix %s -> %s)", kwp.hexs(data),
                 kwp.hexs(EXPECTED_ID_PREFIX), "MATCH" if match else "MISMATCH")
        if not match:
            self.error("ECU ID %s differs from the expected %s: table layouts may not apply"
                       % (kwp.hexs(data), kwp.hexs(EXPECTED_ID_PREFIX)))
        self.post("id", data, match)

    # ---- polling ---------------------------------------------------------
    def poll_once(self):
        now = self.clock.mono()
        job = self.sched.pick(now)
        if job is None:
            if now - self.last_ok >= self.sched.keepalive_s:
                self.run_action("ping", lambda c: (c.ping() and None), None)
            else:
                self.sleep(min(self.sched.seconds_until_next(now), 0.05))
            return
        self.run_action(job.name, job.action, job)

    def run_action(self, name, action, job):
        ok = False
        try:
            event = action(self.client)
            ok = True
            self.last_ok = self.clock.mono()
            self.consecutive_fails = 0
            if event:
                self.post(*event)
        except kwp.KwpError as e:
            self.consecutive_fails += 1
            self.post("error", "%s: %s" % (name, e))
            # Give the line a moment to go idle so we resync on the next frame.
            self.sleep(0.05)
            if self.consecutive_fails >= FAILS_BEFORE_RECONNECT:
                self.error("%d consecutive failures: reconnecting" % self.consecutive_fails)
                self.connected = False
        if job is not None:
            self.sched.finished(job, self.clock.mono(), ok)
        stats = dict(self.client.stats)
        stats["echo"] = self.client.echo_seen
        stats["connects"] = self.connects
        self.post("stats", stats)
