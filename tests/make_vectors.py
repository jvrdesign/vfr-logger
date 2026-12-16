"""Write tests/vectors.json: the Python decoders' exact output, which the
Kotlin port (android/core VectorsTest) must reproduce byte for byte.

    .venv\\Scripts\\python tests\\make_vectors.py

Run it after any change to vfrlog/tables.py, ramvars.py, varfile.py, pollconfig.py, layout.py,
recorder.py, example.vfrvars or kwp framing; test_core.Vectors fails until vectors.json is current,
and the Kotlin VectorsTest then fails until the Kotlin port matches.
Deterministic: fixed payloads plus a seeded RNG.
"""
import json
import os
import random
import re
import shutil
import sys
import tempfile

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))

from vfrlog import kwp, pollconfig, varfile             # noqa: E402
from vfrlog.layout import RecordingLayout               # noqa: E402
from vfrlog.pollconfig import PollConfig, TableSetting  # noqa: E402
from vfrlog.ramvars import Variables                    # noqa: E402
from vfrlog.recorder import Recorder, number            # noqa: E402
from vfrlog.tables import EXPECTED_ID_PREFIX, TABLES    # noqa: E402

PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "vectors.json")
EXAMPLE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "example.vfrvars")


# Tests run with the stock variables plus tests/example.vfrvars, never with a private file.
VARIABLES = Variables(varfile.load(EXAMPLE))
BY_KEY = VARIABLES.by_key


def hexs(b):
    return kwp.hexs(b)


def field_meta(f):
    return {
        "name": f.name, "offset": f.offset, "size": f.size, "scale": f.scale, "add": f.add,
        "unit": f.unit, "fmt": f.fmt, "note": f.note, "bit": f.bit,
        "bits_priority": [list(p) for p in f.bits_priority] if f.bits_priority is not None else None,
        "labels": {str(int(k)): v for k, v in sorted(f.labels.items())},
    }


def table_payloads(t, rng):
    n = t.length
    out = [bytes(n), bytes([0xFF] * n), bytes((i * 37 + 11) & 0xFF for i in range(n)),
           bytes(n)[:max(0, n // 2)]]                                     # short reply
    for v in (0x7F, 0x80, 0x81, 0x01, 0xFE):
        out.append(bytes([v] * n))
    for _ in range(12):
        out.append(bytes(rng.randrange(256) for _ in range(n)))
    if t.table_id == 0xD1:                                                # every gear byte case
        for g in (0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x21, 0x40, 0x80, 0xA0, 0x18):
            out.append(bytes([0x03, 0, g, 0, 0x0D, 1]))
    return out


REC_T0 = 1765650000.0          # fixed time base for the recording vector
REC_TABLES = [0x16, 0x21, 0xD0, 0xD1]
REC_RAM = ["Demo (example)/demo_s16", "Demo (example)/demo_s32", "Ignition (stock)/ign_base_map",
           "Demo (example)/shared", "Other/two (example)/shared"]


def recording_events(rng):
    """(kind, id, data, dt): table payload hex / RAM raw int / note text, at REC_T0 + dt."""
    ev = [("table", 0x16, hexs(bytes(26)), -0.5)]                          # before Record: dropped
    ev.append(("note", "status", "ECU answered ping (connect #1, echo=True)", 0.010))
    for k in range(12):
        tid = REC_TABLES[k % len(REC_TABLES)]
        n = {0x16: 26, 0x21: 6, 0xD0: 20, 0xD1: 6}[tid]
        ev.append(("table", tid, hexs(bytes(rng.randrange(256) for _ in range(n))), 0.05 * (k + 1)))
        if k % 3 == 2:
            key = REC_RAM[(k // 3) % len(REC_RAM)]
            raw = BY_KEY[key].decode([bytes([rng.randrange(256), rng.randrange(256)])] * len(BY_KEY[key].read_plan()))
            ev.append(("ram", key, raw, 0.05 * (k + 1) + 0.01))
    ev.append(("table", 0xD1, hexs(bytes([0, 0, 0x00, 0, 0, 0])), 0.7))   # between gears
    ev.append(("table", 0x16, hexs(bytes(10)), 0.75))                     # short reply
    ev.append(("note", "error", 'tbl16 failed [timeout] after 250.0ms: x, "quoted" | TX=72 05 71 16 62', 0.8))
    ev.append(("table", 0x10, "", 0.85))                                  # table not in layout
    return ev


def gps_events():
    """GPS fixes for the recording_gps vector: rounding edges, negatives, missing values."""
    return [
        ("gps", "", [-0.5, 0.0, 0.0, None, None, None], -0.2),                        # before Record: dropped
        ("gps", "", [50.85034567891, 4.35171234565, 0.04, 61.25, 359.95, 3.75], 0.12),
        ("gps", "", [-33.92486, 18.42405, 123.456, -12.05, None, 4.0], 0.32),
        ("gps", "", [50.8503457, 4.3517123, 87.35, None, 182.25, None], 0.52),
    ]


def blank_time(text):
    """Drop the wall-clock column (time zone dependent) from data/raw rows."""
    out = []
    for line in text.split("\r\n"):
        out.append(line if line.startswith("t,time") or not line else re.sub(r"^([^,]*),[^,]*,", r"\1,,", line))
    return "\r\n".join(out)


def recording_vector(rng, gps=False):
    events = recording_events(rng)
    if gps:
        events = sorted(events + gps_events(), key=lambda e: e[3])
    d = tempfile.mkdtemp()
    try:
        rec = Recorder(d)
        base = rec.start(RecordingLayout(REC_TABLES, REC_RAM, VARIABLES, gps), t0=REC_T0)
        for kind, ident, data, dt in events:
            ts = REC_T0 + dt
            if kind == "table":
                rec.on_table(ident, bytes.fromhex(data), ts)
            elif kind == "ram":
                rec.on_ram(ident, data, ts)
            elif kind == "gps":
                rec.on_gps(tuple(data), ts)
            else:
                rec.note(ident, data, ts)
        rec.stop()
        files = {}
        for ext in ("csv", "units.csv", "raw.csv"):
            with open(base + "." + ext, encoding="utf-8", newline="") as f:
                files[ext] = f.read()
    finally:
        shutil.rmtree(d, ignore_errors=True)
    files["csv"] = blank_time(files["csv"])
    files["raw.csv"] = blank_time(files["raw.csv"])
    return {"t0": REC_T0, "tables": REC_TABLES, "ram": REC_RAM, "gps": gps,
            "events": [list(e) for e in events], "files": files}


def poll_cases():
    """Selections and what must follow from them: jobs, recorded tables and variables, line budget."""
    d = pollconfig.DEFAULT
    long, a, b = "Demo (example)/demo_s32", "Demo (example)/demo_u16", "Demo (example)/shared"
    no_tables = tuple(t._replace(enabled=False) for t in d.tables)
    configs = [
        d,
        PollConfig(no_tables, True, 0.05, (long, b, a, "nope/unknown", b)),     # unknown, twice, other order
        PollConfig(no_tables, False, 0.05, (long, a)),                          # RAM off: selection kept, not polled
        PollConfig((TableSetting(0x16, False, 0.0), TableSetting(0x21, True, 0.5), TableSetting(0xD0, True, 0.0),
                    TableSetting(0xD1, True, 0.02)), True, 0.0, (a, "Ignition (stock)/ign_base_map")),
        PollConfig(no_tables, True, 0.0, ()),
    ]
    out = []
    for c in configs:
        n = c.normalized(VARIABLES)
        load, fill = c.line_load(VARIABLES)
        out.append({"tables": [list(t) for t in c.tables], "ram_enabled": c.ram_enabled,
                    "ram_interval_s": c.ram_interval_s, "ram_keys": list(c.ram_keys),
                    "normalized_keys": list(n.ram_keys), "record_tables": n.record_tables, "record_ram": n.record_ram,
                    "jobs": [[j.name, j.interval_s] for j in c.jobs(VARIABLES)], "load": load, "fill": fill})
    return out


def bad_var_files():
    """Files both loaders must refuse: [text, message]. A JSON syntax error only has to start with "not valid JSON"."""
    var = {"group": "G", "name": "n", "address": "0xFFFFA000", "kind": "u8"}

    def one(**change):
        return {"variables": [{k: v for k, v in {**var, **change}.items() if v is not None}]}

    def two(**change):
        return {"variables": [var, {**var, **change}]}

    roots = [
        {"type": "other"}, {"version": 2}, {"version": 1.0}, {"version": True}, {"extra": 1}, {"variables": {}},
        {"name": "x" * 61}, {"name": 5}, {"name": "two\nlines"}, {"variables": [1]},
        one(group=None), one(name=None), one(address=None), one(kind=None), one(scal=2),
        one(group="a;b"), one(group=""), one(name="a b"), one(name="a.b"), one(name="\u00e9"),
        one(address=4294942720), one(address="FFFFA000"), one(address="0xFFFFC000"), one(address="0xFFFFBFFF", kind="u16"),
        one(address="0xFFFFBFFE", kind="u32"), one(address="0x00001000"), one(address="0xFFFEFFFF"), one(kind="u64"), one(kind=8),
        one(scale="2"), one(scale=True), one(scale=1e10), one(add=[]), one(unit="x" * 13), one(note="a\tb"),
        one(fmt="%s"), one(fmt="%.9f"), one(fmt="%d"), one(sim=256), one(sim=-1), one(sim=1.5), one(kind="s8", sim=128),
        two(), two(group="G two"), one(group="Ignition (stock)", name="ign_base_map"), one(group="Fuel x", name="map_sel_tps"),
        {"presets": 3}, {"presets": [{"name": "p"}]}, {"presets": [{"name": "p", "variables": ["no/such"]}]},
        {"presets": [{"name": "p", "variables": [1]}]}, {"presets": [{"name": "p", "variables": [], "interval_s": -1}]},
    ]
    good = {"type": "vfrvars", "version": 1, "name": "bad", "variables": []}
    texts = [json.dumps({**good, **r}) for r in roots]
    texts += ["[]", "3", "{}", "", "{", "hello", '{"type": "vfrvars",}', '{"a": NaN}', '{"a": 01}', '{"a": "\t"}',
              '{"a": 1} x', "[" * 20000]
    out = []
    for text in texts:
        try:
            varfile.parse(text.encode("utf-8"))
        except varfile.VarFileError as e:
            out.append([text, "not valid JSON" if str(e).startswith("not valid JSON") else str(e)])
        else:
            raise AssertionError("accepted: " + text[:200])
    return out


def build():
    custom = VARIABLES.custom
    rng = random.Random(1200)
    frames = []
    for msg_type, payload in ((0xFE, [0x72]), (0x0E, [0x72]), (0x72, [0x71, 0x16]),
                              (0x72, [0x71, 0x00]), (0x72, [0x72, 0x16, 4, 8]),
                              (0x27, [0x00, 0xA0, 0x10]), (0x02, [0x71, 0x21, 1, 2, 3, 4, 5, 6])):
        frames.append({"type": msg_type, "payload": payload, "frame": hexs(kwp.build_frame(msg_type, payload))})

    tables = []
    for tid, t in TABLES.items():
        cases = []
        for data in table_payloads(t, rng):
            cases.append({
                "data": hexs(data),
                "fields": [[f.raw(data), f.text(data), number(f.fmt, f.value(data))] for f in t.fields],
            })
        tables.append({"id": tid, "name": t.name, "length": t.length,
                       "fields": [field_meta(f) for f in t.fields], "cases": cases})

    ram = []
    for v in VARIABLES.all:
        cases = []
        reads = len(v.read_plan())
        chunk_sets = [[b"\x00\x00"] * reads, [b"\xff\xff"] * reads, [b"\x80\x00"] * reads, [b"\x7f\xff"] * reads]
        for _ in range(6):
            chunk_sets.append([bytes([rng.randrange(256), rng.randrange(256)]) for _ in range(reads)])
        for chunks in chunk_sets:
            raw = v.decode(chunks)
            cases.append({"chunks": [hexs(c) for c in chunks], "raw": raw, "text": v.text(raw),
                          "number": number(v.fmt, v.value(raw))})
        ram.append({"group": v.group, "name": v.name, "key": v.key(), "address": v.address, "kind": v.kind,
                    "scale": v.scale, "add": v.add, "unit": v.unit, "fmt": v.fmt, "note": v.note,
                    "plan": [list(p) for p in v.read_plan()], "cases": cases})

    return {"_comment": "Generated by tests/make_vectors.py; do not edit by hand.",
            "expected_id_prefix": hexs(EXPECTED_ID_PREFIX),
            "frames": frames, "tables": tables, "ram": ram,
            "var_file": {"name": custom.name, "count": len(custom.variables),
                         "presets": [list(p) for p in custom.presets],
                         "sim": [[a, b] for a, b in sorted(custom.sim.items())]},
            "poll": poll_cases(),
            "bad_var_files": bad_var_files(),
            "recording": recording_vector(random.Random(1201)),
            "recording_gps": recording_vector(random.Random(1202), gps=True)}


def render():
    return json.dumps(build(), indent=1, ensure_ascii=False) + "\n"


if __name__ == "__main__":
    text = render()         # first: a failure must not leave an empty file
    with open(PATH, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    print("wrote", PATH)
