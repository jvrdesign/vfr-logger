"""Run: .venv\\Scripts\\python -m unittest discover -s tests -v"""
import os
import sys
import unittest

from vfrlog import kwp
from vfrlog.scheduler import Job, Scheduler
from vfrlog.sim import SimTransport
from vfrlog.tables import T16, TD1
from vfrlog.layout import RecordingLayout
from vfrlog.ramvars import RamVar, Variables
from vfrlog.scheduler import ram_job
from vfrlog import pollconfig, ramvars, varfile

from make_vectors import EXAMPLE, VARIABLES     # stock variables + tests/example.vfrvars

BY_KEY, RAM_VARS = VARIABLES.by_key, VARIABLES.all


def client(echo=True):
    t = SimTransport(ram=VARIABLES.sim, echo=echo)
    t.open()
    t.wake()
    return t, kwp.KwpClient(t, echo_timeout_s=0.05, reply_timeout_s=0.05)


class Framing(unittest.TestCase):
    def test_known_frames(self):
        # Known frames: ping FE 04 72 8C -> 0E 04 72 7C
        self.assertEqual(kwp.build_frame(0xFE, [0x72]), bytes([0xFE, 0x04, 0x72, 0x8C]))
        self.assertEqual(kwp.build_frame(0x0E, [0x72]), bytes([0x0E, 0x04, 0x72, 0x7C]))
        f = kwp.build_frame(0x72, [0x71, 0x16])
        self.assertEqual(f[:4], bytes([0x72, 0x05, 0x71, 0x16]))
        self.assertEqual(sum(f) & 0xFF, 0)


class Client(unittest.TestCase):
    def test_ping_with_and_without_echo(self):
        for echo in (True, False):
            t, c = client(echo)
            c.ping()
            self.assertEqual(c.echo_seen, echo)

    def test_read_table16(self):
        t, c = client()
        data = c.read_table(0x16)
        self.assertEqual(len(data), 26)

    def test_unsupported_table_is_empty(self):
        t, c = client()
        self.assertEqual(c.read_table(0x10), b"")

    def test_bad_checksum(self):
        t, c = client()
        t.corrupt_next = 1
        with self.assertRaises(kwp.KwpError):
            c.read_table(0x16)
        self.assertEqual(c.stats["bad_checksum"], 1)
        self.assertEqual(len(c.read_table(0x16)), 26)   # recovers next frame

    def test_timeout(self):
        t, c = client()
        t.drop_next = 1
        with self.assertRaises(kwp.KwpError):
            c.ping()
        self.assertEqual(c.stats["timeout"], 1)

    def test_echo_on_mode_rejects_missing_echo(self):
        t, c = client(echo=False)
        c.echo_mode = kwp.ECHO_ON
        with self.assertRaises(kwp.KwpError):
            c.ping()


class Decode(unittest.TestCase):
    def test_t16_fields(self):
        d = bytearray(26)
        d[0], d[1] = 0x0B, 0xB8      # 3000 rpm
        d[12] = 125                  # 85 C
        d[19] = 138                  # 13.8 V
        d[20] = 97                   # km/h
        d[23] = 0x80 + 30            # 15 deg (x/2-64)
        f = {x.name: x for x in T16.fields}
        self.assertEqual(f["rpm"].value(d), 3000)
        self.assertEqual(f["ect"].value(d), 85)
        self.assertAlmostEqual(f["batt"].value(d), 13.8)
        self.assertEqual(f["speed"].value(d), 97)
        self.assertEqual(f["ign"].value(d), 15.0)
        self.assertIsNone(f["ign"].value(d[:10]))   # short table -> None, not crash


class Ram(unittest.TestCase):
    def test_frame_format(self):
        # Must be exactly 27 06 00 HH LL ck (selector 0x00 = plain RAM read).
        t, c = client()
        sent = []
        orig = t.write
        t.write = lambda d: (sent.append(bytes(d)), orig(d))
        c.read_ram(0xFFFFA010)
        self.assertEqual(sent[0][:5], bytes([0x27, 0x06, 0x00, 0xA0, 0x10]))
        self.assertEqual(sum(sent[0]) & 0xFF, 0)

    def test_range_refused_before_sending(self):
        t, c = client()
        for bad in (0xFFFFBFFF, 0xFFFFC000, 0xFFFEFFFF, 0x00001000):
            with self.assertRaises(ValueError):
                c.read_ram(bad)
        self.assertEqual(c.stats["tx"], 0)

    def test_decode_kinds(self):
        v = RamVar("g", "s32", 0xFFFFA020, "s32")
        self.assertEqual(v.decode([b"\xff\xff", b"\xfb\x2e"]), -1234)
        v = RamVar("g", "s16", 0xFFFFA010, "s16")
        self.assertEqual(v.decode([b"\xff\x80"]), -128)
        v = RamVar("g", "u8", 0xFFFFA001, "u8")
        self.assertEqual(v.decode([b"\x01\x99"]), 1)
        v = RamVar("g", "last", 0xFFFFBFFF, "u8")       # only reachable as 2nd byte
        self.assertEqual(v.read_plan(), [(0xFFFFBFFE, 1)])
        self.assertEqual(v.decode([b"\x11\x22"]), 0x22)
        with self.assertRaises(ValueError):
            RamVar("g", "io", 0xFFFFC000, "u16")

    def test_all_defined_vars_valid(self):
        self.assertGreater(len(RAM_VARS), 20)
        for v in RAM_VARS:
            for a, _ in v.read_plan():
                self.assertTrue(0xFFFF0000 <= a <= 0xFFFFBFFE, v.key())

    def test_ram_job_against_sim(self):
        t, c = client()
        ev = ram_job(BY_KEY["Demo (example)/demo_s32"], 0).action(c)
        self.assertEqual(ev[0], "ram")
        self.assertEqual(ev[2], -1234)
        ev = ram_job(BY_KEY["Demo (example)/demo_s16"], 0).action(c)
        self.assertEqual(BY_KEY["Demo (example)/demo_s16"].value(ev[2]), 100.0)


class VarFiles(unittest.TestCase):
    def test_custom_variables_come_after_stock(self):
        n = len(ramvars.STOCK_VARS)
        self.assertEqual([v.key() for v in RAM_VARS[:n]], [v.key() for v in ramvars.STOCK_VARS])
        self.assertEqual(len(RAM_VARS), n + 7)
        self.assertEqual(len(Variables().all), n)       # no file: stock only
        self.assertEqual(ramvars.STOCK.sim, {})

    def test_byte_order_mark_is_accepted(self):
        with open(EXAMPLE, "rb") as f:
            self.assertEqual(len(varfile.parse(b"\xef\xbb\xbf" + f.read()).variables), 7)

    def test_not_utf8_and_too_large(self):
        for data in (b"\xff\xfe\x00", b"\x89PNG\r\n", b" " * (varfile.MAX_BYTES + 1)):
            with self.assertRaises(varfile.VarFileError):
                varfile.parse(data)

    def test_private_file_if_present(self):
        path = varfile.PATHS[0]
        if not os.path.isfile(path):
            self.skipTest("no private variable file")
        self.assertGreater(len(varfile.load(path).variables), 0)


class Local(unittest.TestCase):
    def test_pick_cable_never_guesses(self):
        from vfrlog.local import pick_cable
        self.assertEqual(pick_cable(["A", "B"], "B"), "B")
        self.assertEqual(pick_cable(["A"], "B"), "A")       # the only one
        self.assertIsNone(pick_cable(["A", "C"], "B"))
        self.assertIsNone(pick_cable(["A", "C"]))
        self.assertIsNone(pick_cable([], "B"))

    def test_diagnostic_log_default_and_switch(self):
        import logging
        import tempfile
        from unittest import mock
        from vfrlog import local, logsetup
        root = logging.getLogger()
        level, hook, handlers = root.level, sys.excepthook, root.handlers[:]
        with tempfile.TemporaryDirectory() as d, mock.patch.object(logsetup, "LOG_DIR", os.path.join(d, "logs")), \
                mock.patch.object(sys, "stdout", None):
            try:
                with mock.patch.object(local, "PRIVATE", os.path.join(d, "none")):
                    self.assertIsNone(logsetup.setup("t"))
                    self.assertFalse(os.path.exists(logsetup.LOG_DIR))      # off: nothing on disk
                with mock.patch.object(local, "PRIVATE", d):
                    path = logsetup.setup("t")
                logging.getLogger("x").debug("raw bytes")
                self.assertIsNone(logsetup.set_file(False))
                logging.getLogger("x").error("after")
                with open(path, encoding="utf-8") as f:
                    text = f.read()
                self.assertIn("raw bytes", text)
                self.assertNotIn("after", text)
            finally:
                logsetup.set_file(False)
                root.setLevel(level)
                root.handlers[:] = handlers
                sys.excepthook = hook


class NoDriver(unittest.TestCase):
    def test_transport_without_the_d2xx_dll(self):
        # Own process: the DLL is loaded once, at import. None in sys.modules makes the import fail.
        import subprocess
        code = ("import sys; sys.modules['ftd2xx'] = None\n"
                "from vfrlog import transport as t\n"
                "assert t.list_devices() == []\n"
                "try: t.D2xxTransport('X').open()\n"
                "except t.TransportError as e: assert 'driver not found' in str(e), e\n"
                "else: raise SystemExit('open did not fail')\n"
                "assert t.shutdown() is True\n")
        root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        p = subprocess.run([sys.executable, "-c", code], cwd=root, capture_output=True, text=True)
        self.assertEqual(p.returncode, 0, p.stderr)


class Bits(unittest.TestCase):
    def test_d1_bits(self):
        f = {x.name: x for x in TD1.fields}
        d = bytes([0b011, 0, 0b100000, 0, 0b1101, 1])
        self.assertEqual(f["clutch"].value(d), 1)
        self.assertEqual(f["sidestand"].value(d), 1)
        self.assertEqual(f["sw_unknown"].value(d), 0)
        self.assertEqual(f["neutral"].value(d), 1)
        self.assertEqual(f["status_b3"].value(d), 1)
        self.assertEqual(f["fan"].value(d), 1)


    def test_d1_gear(self):
        f = {x.name: x for x in TD1.fields}
        g = f["gear"]
        cases = {0x01: "1", 0x02: "2", 0x04: "3", 0x08: "4", 0x10: "5", 0x80: "6",
                 0x20: "N", 0x21: "N",          # neutral wins, as in SetGlobalGearVal
                 0x00: "--"}                    # between gears
        for byte, want in cases.items():
            d = bytes([0, 0, byte, 0, 0, 0])
            self.assertEqual(g.text(d), want, hex(byte))
            self.assertEqual(f["gear_bits"].raw(d), byte)   # raw kept for logging
        self.assertEqual(g.value(bytes([0, 0, 0x10, 0, 0, 0])), 5)


class Scheduling(unittest.TestCase):
    def test_interleave(self):
        fast = Job("fast", 0.0, None)
        slow = Job("slow", 1.0, None)
        s = Scheduler([fast, slow])
        order = []
        now = 0.0
        for _ in range(30):
            j = s.pick(now)
            order.append(j.name)
            now += 0.1
            s.finished(j, now, True)
        # slow runs about once per second of simulated time, fast fills the rest
        self.assertIn(order.count("slow"), (3, 4))
        self.assertGreater(order.count("fast"), 20)


class Polling(unittest.TestCase):
    def test_interval_text(self):
        for text, want in (("0.25", 0.25), ("0", 0.0), ("-3", 0.0), (" 1 ", 1.0), ("", None), ("x", None),
                           ("nan", None), ("inf", None)):
            self.assertEqual(pollconfig.parse_interval(text), want, text)


class Recording(unittest.TestCase):
    def test_wide_units_raw(self):
        import csv, os, tempfile
        from vfrlog.recorder import Recorder
        d = tempfile.mkdtemp()
        key = RAM_VARS[0].key()
        rec = Recorder(d)
        rec.start(RecordingLayout([0x16, 0xD1], [key], VARIABLES))
        t0 = rec.t0
        data16 = bytes(26)
        rec.on_ram(key, 5, t0 + 0.1)                       # before any table: table cols empty
        rec.on_table(0x16, bytes([0x0B, 0xB8]) + data16[2:], t0 + 0.2)
        rec.on_table(0xD1, bytes([0, 0, 0x04, 0, 0, 0]), t0 + 0.3)   # 3rd gear
        rec.on_table(0xD1, bytes([0, 0, 0x00, 0, 0, 0]), t0 + 0.4)   # between gears
        rec.note("error", "timeout", t0 + 0.5)
        base = rec.path
        new = rec.set_layout(RecordingLayout([0x16], [], VARIABLES))                    # layout change -> new file set
        self.assertIsNotNone(new)
        self.assertNotEqual(new, base)
        rec.stop()
        with open(base + ".csv", encoding="utf-8") as f:
            rows = list(csv.DictReader(f))
        self.assertEqual(len(rows), 4)
        self.assertEqual(rows[0]["16.rpm"], "")
        self.assertEqual(rows[1]["src"], "16")
        self.assertEqual(rows[1]["16.rpm"], "3000")
        self.assertEqual(rows[2]["D1.gear"], "3")
        self.assertEqual(rows[2]["D1.gear_bits"], "4")
        self.assertEqual(rows[3]["D1.gear"], "")
        self.assertEqual(rows[3]["16.rpm"], "3000")          # sample-and-hold
        self.assertEqual(rows[3]["ram." + BY_KEY[key].name], rows[0]["ram." + BY_KEY[key].name])
        self.assertEqual(rows[1]["t"], "0.200")
        with open(base + ".units.csv", encoding="utf-8") as f:
            units = {r["column"]: r for r in csv.DictReader(f)}
        self.assertEqual(units["16.rpm"]["unit"], "rpm")
        with open(base + ".raw.csv", encoding="utf-8") as f:
            raw = list(csv.DictReader(f))
        kinds = [r["kind"] for r in raw]
        self.assertEqual(kinds, ["layout", "ram", "table", "table", "table", "error", "status"])
        self.assertTrue(raw[2]["data"].startswith("0B B8"))
        self.assertTrue(os.path.exists(new + ".csv"))


    def test_groups_sharing_a_name_have_their_own_src(self):
        import csv, tempfile
        from vfrlog.recorder import Recorder
        one, two = "Demo (example)/shared", "Other/two (example)/shared"
        layout = RecordingLayout([], [one, two, "no/such"], VARIABLES)
        self.assertEqual([(c.name, c.src) for c in layout.columns],
                         [("ram.shared", "ram.shared"), ("ram.Other/two.shared", "ram.Other/two.shared")])
        with tempfile.TemporaryDirectory() as d:
            rec = Recorder(d)
            rec.start(layout, t0=1000.0)
            rec.on_ram(one, 1, 1000.1)
            rec.on_ram(two, 2, 1000.2)
            path = rec.path
            rec.stop()
            with open(path + ".csv", encoding="utf-8") as f:
                self.assertEqual([r["src"] for r in csv.DictReader(f)], ["ram.shared", "ram.Other/two.shared"])


class Vectors(unittest.TestCase):
    def test_vectors_json_is_current(self):
        # tests/vectors.json is what the Kotlin port is checked against. If this
        # fails: run tests/make_vectors.py, then `gradlew :core:test` in android/.
        import os
        import make_vectors
        with open(make_vectors.PATH, encoding="utf-8") as f:
            on_disk = f.read()
        self.assertTrue(on_disk == make_vectors.render(),
                        "tests/vectors.json is stale: run tests/make_vectors.py " + os.linesep +
                        "then re-run the Kotlin tests (android: gradlew :core:test)")


if __name__ == "__main__":
    unittest.main()
