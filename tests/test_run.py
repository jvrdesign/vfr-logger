"""Session and logging run against the simulator. Kotlin: SessionTest.kt, LoggingRunTest.kt."""
import glob
import os
import tempfile
import time
import unittest

from vfrlog import pollconfig, sim
from vfrlog.logrun import RAM, LoggingRun
from vfrlog.ramvars import STOCK
from vfrlog.recorder import create_file
from vfrlog.scheduler import ram_job, table_job
from vfrlog.session import REWAKE_WAIT_S, Session
from vfrlog.sim import SimTransport

from make_vectors import VARIABLES

U16, S32 = "Demo (example)/demo_u16", "Demo (example)/demo_s32"


class FakeClock:
    """Time passes only when somebody waits, and then at once. at() plans what happens meanwhile."""

    def __init__(self):
        self.now = 1000.0
        self.plan = []

    def at(self, t, action):
        self.plan.append((1000.0 + t, action))
        self.plan.sort(key=lambda p: p[0])

    def mono(self):
        return self.now

    def wall(self):
        return 1765650000.0 + self.now

    def sleep(self, s):
        self.wait(None, s)

    def wait(self, event, s):
        end = self.now + max(0.0, s)
        while self.plan and self.plan[0][0] <= end:
            t, action = self.plan.pop(0)
            self.now = max(self.now, t)
            action()
            if event is not None and event.is_set():
                return
        self.now = end


class SessionFaults(unittest.TestCase):
    """Runs on the test's own thread; each scenario is minutes of bike time."""

    def run_session(self, until, *faults, fault=None):
        """faults: (seconds, fault or None). Returns (events, simulator) with times from the start."""
        clock = FakeClock()
        t = SimTransport(clock=clock)
        t.fault = fault
        events = []
        s = Session(lambda: t, lambda ev: events.append((clock.now - 1000.0, ev)), [table_job(0x16, 0.1)], clock=clock)
        for at, f in faults:
            clock.at(at, lambda f=f: setattr(t, "fault", f))
        clock.at(until, s.stop)
        s.run()
        t.wakes = [w - 1000.0 for w in t.wakes]
        return events, t

    def times(self, events, kind, text=""):
        return [t for t, ev in events if ev[0] == kind and text in str(ev[1])]

    def test_lost_link_waits_for_silence_then_wakes_again(self):
        events, t = self.run_session(60, (10, sim.ECU_OFF), (12, None))
        self.assertEqual(len(self.times(events, "id")), 2)
        self.assertEqual(len(self.times(events, "error", "3 consecutive failures")), 1)
        self.assertEqual(len(t.wakes), 2)                       # the first wake after the silence worked
        self.assertAlmostEqual(t.wakes[1], 10 + REWAKE_WAIT_S, delta=0.2)
        self.assertGreater(self.times(events, "table")[-1], 59)

    def test_short_noise_reconnects_without_a_wake(self):
        clock = FakeClock()
        t = SimTransport(clock=clock)
        events = []
        s = Session(lambda: t, events.append, [table_job(0x16, 0.1)], clock=clock)
        clock.at(10, lambda: setattr(t, "drop_next", 3))
        clock.at(20, s.stop)
        s.run()
        self.assertEqual(len([e for e in events if e[0] == "id"]), 2)
        self.assertEqual(len(t.wakes), 1)

    def test_ignition_off_is_retried_until_it_is_on(self):
        events, t = self.run_session(60, (30, None), fault=sim.ECU_OFF)
        self.assertGreaterEqual(len(self.times(events, "error", "no ECU reply after wake")), 3)
        self.assertEqual(len(self.times(events, "id")), 1)
        self.assertGreaterEqual(min(b - a for a, b in zip(t.wakes, t.wakes[1:])), REWAKE_WAIT_S)

    def test_wiring_faults_are_named(self):
        for fault, text in ((sim.NO_12V, "no 12 V"), (sim.NOT_FOLLOWING, "not following TX")):
            events, _ = self.run_session(5, fault=fault)
            self.assertEqual(len(self.times(events, "error", text)), 1, fault)
            self.assertEqual(self.times(events, "id"), [])

    def test_adapter_unplugged_and_back(self):
        events, _ = self.run_session(40, (10, sim.UNPLUGGED), (15, None))
        lost = self.times(events, "error", "adapter: ")
        self.assertGreaterEqual(len(lost), 2)
        self.assertAlmostEqual(lost[1] - lost[0], 2.0, delta=0.1)
        self.assertEqual(len(self.times(events, "id")), 2)
        self.assertGreater(self.times(events, "table")[-1], 39)

    def test_nothing_selected_keeps_the_link_alive(self):
        clock = FakeClock()
        t = SimTransport(clock=clock)
        events = []
        s = Session(lambda: t, events.append, [], clock=clock)
        clock.at(60, s.stop)
        s.run()
        self.assertEqual(len(t.wakes), 1)
        self.assertEqual(len([e for e in events if e[0] == "error"]), 0)

    def test_ram_and_tables(self):
        clock = FakeClock()
        t = SimTransport(ram=VARIABLES.sim, clock=clock)
        events = []
        s = Session(lambda: t, events.append, [table_job(0x16, 0.0), ram_job(VARIABLES.by_key[U16], 0.0)], clock=clock)
        clock.at(3, s.stop)
        s.run()
        self.assertEqual({e[2] for e in events if e[0] == "ram"}, {456})
        self.assertGreater(len([e for e in events if e[0] == "table"]), 5)


class Failing:
    """Opens recording files until broken; then neither new files nor writes work."""

    def __init__(self):
        self.broken = False

    def __call__(self, path):
        if self.broken:
            raise OSError(28, "No space left on device")
        f, me = create_file(path), self

        class File:
            def write(self, text):
                if me.broken:
                    raise OSError(28, "No space left on device")
                return f.write(text)

            def flush(self):
                f.flush()

            def close(self):
                f.close()

            def __enter__(self):
                return self

            def __exit__(self, *a):
                f.close()
        return File()


class Run(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.files = Failing()
        self.run_ = LoggingRun(VARIABLES, create=self.files)
        self.addCleanup(self.dir.cleanup)
        self.addCleanup(self.run_.stop_recording)
        self.addCleanup(self.run_.stop)

    def connect(self):
        self.assertTrue(self.run_.start(lambda: SimTransport(ram=VARIABLES.sim)))

    def wait(self, what, seconds=5.0):
        end = time.time() + seconds
        while not what(self.run_.snapshot()):
            self.assertLess(time.time(), end, "timed out")
            time.sleep(0.005)
        return self.run_.snapshot()

    def only(self, *tables, ram=()):
        d = pollconfig.DEFAULT
        return d._replace(tables=tuple(t._replace(enabled=t.id in tables) for t in d.tables), ram_keys=ram)

    def test_connect_show_disconnect(self):
        self.run_.apply(self.only(0x16, ram=(U16,)))
        self.connect()
        self.assertFalse(self.run_.start(lambda: None))         # one session at a time
        st = self.wait(lambda s: 0x16 in s.tables and s.rates.get(RAM, 0) > 0)
        self.assertTrue(st.running and st.connected and st.id_match)
        self.assertEqual(st.ram[U16][0], 456)
        self.assertTrue(self.run_.stop())
        st = self.run_.snapshot()
        self.assertEqual((st.running, st.connected, st.status), (False, False, "stopped"))

    def test_write_failure_stops_the_recording_not_the_session(self):
        self.connect()
        self.assertTrue(self.run_.start_recording(self.dir.name))
        self.wait(lambda s: s.rec_rows > 5)
        self.files.broken = True
        st = self.wait(lambda s: not s.recording)
        self.assertIn("recording stopped, write failed", st.errors[0])
        before = st.tables[0x16][1]
        self.wait(lambda s: s.tables[0x16][1] > before)         # values go on
        self.assertEqual(len([e for e in self.run_.snapshot().errors if "write failed" in e]), 1)

    def test_apply_reaches_the_session_when_the_new_file_fails(self):
        self.connect()
        self.run_.start_recording(self.dir.name)
        self.files.broken = True
        self.run_.apply(self.only(0x21, ram=(S32,)))
        st = self.run_.snapshot()
        self.assertFalse(st.recording)
        self.assertNotIn(0x16, st.tables)
        st = self.wait(lambda s: S32 in s.ram and 0x21 in s.tables)
        self.assertEqual(st.ram[S32][0], -1234)
        self.assertNotIn(0x16, st.tables)

    def test_apply_continues_the_recording_in_a_new_file_set(self):
        self.connect()
        self.run_.start_recording(self.dir.name, note="run log x.log")
        first = self.run_.snapshot().rec_path
        self.run_.apply(self.only(0x16, 0x21, 0xD0, 0xD1))      # same columns: same files
        self.assertEqual(self.run_.snapshot().rec_path, first)
        self.run_.apply(self.only(0x21))
        st = self.run_.snapshot()
        self.assertTrue(st.recording)
        self.assertNotEqual(st.rec_path, first)
        self.run_.stop()
        self.assertTrue(self.run_.snapshot().recording)         # not tied to the session
        self.run_.stop_recording()
        raw = glob.glob(os.path.join(self.dir.name, "*.raw.csv"))
        self.assertEqual(len(raw), 2)
        for path in raw:
            with open(path, encoding="utf-8") as f:
                self.assertIn("run log x.log", f.read())

    def test_cannot_start_recording(self):
        self.files.broken = True
        self.assertFalse(self.run_.start_recording(self.dir.name))
        st = self.run_.snapshot()
        self.assertFalse(st.recording)
        self.assertIn("cannot record", st.errors[0])
        self.files.broken = False
        self.assertTrue(self.run_.start_recording(self.dir.name))

    def test_variables_wait_for_session_and_recording(self):
        self.run_.apply(self.only(0x16, ram=(U16,)))
        self.connect()
        self.run_.start_recording(self.dir.name)
        self.assertFalse(self.run_.set_variables(STOCK))
        self.run_.stop()
        st = self.run_.snapshot()
        self.assertTrue(st.variables_pending)
        self.assertIs(st.variables, VARIABLES)
        self.run_.stop_recording()
        st = self.run_.snapshot()
        self.assertIs(st.variables, STOCK)
        self.assertEqual((st.variables_pending, st.config.ram_keys), (False, ()))
        self.assertTrue(self.run_.set_variables(VARIABLES))     # the selection comes back with its variables
        self.assertEqual(self.run_.snapshot().config.ram_keys, (U16,))

    def test_session_that_does_not_end_is_reported_and_then_ignored(self):
        class Stuck(SimTransport):
            def close(self):
                time.sleep(0.5)
        self.run_.start(Stuck)
        self.wait(lambda s: 0x16 in s.tables)
        self.assertFalse(self.run_.stop(0.05))
        st = self.run_.snapshot()
        self.assertFalse(st.running)
        self.assertIn("did not end", st.errors[0])
        time.sleep(0.7)
        self.assertNotEqual(self.run_.snapshot().status, "stopped")     # its late events do not count


if __name__ == "__main__":
    unittest.main()
