"""Extract table frames from a viewer log into CSV (one row per frame).

    .venv\\Scripts\\python log2csv.py logs\\viewer_XXXX.log [table_hex=16 | ram]

Table mode writes <log>.tblXX.csv next to the log: time, timing ms, raw hex,
then each field's raw value and decoded value (decoded with vfrlog/tables.py).
RAM mode writes <log>.ram.csv in long format: time, variable, raw, value
(one row per read; pivot in a spreadsheet if needed).
"""
import csv
import re
import sys

from vfrlog.tables import TABLES

RAMLINE = re.compile(r"^(\d\d:\d\d:\d\d\.\d{3}) DEBUG .*? RAMVAL (?P<key>.+?) raw=(?P<raw>-?\d+) value=(?P<val>\S+)")
LINE = re.compile(r"^(\d\d:\d\d:\d\d\.\d{3}) DEBUG .*? tbl(?P<tid>[0-9A-F]{2}) RX: (?P<hex>[0-9A-F ]+?) \((?P<extra>[^)]*)\)")


def ram_main(path):
    out = path + ".ram.csv"
    rows = 0
    with open(path, encoding="utf-8") as f, open(out, "w", newline="") as o:
        w = csv.writer(o)
        w.writerow(["time", "variable", "raw", "value"])
        for line in f:
            m = RAMLINE.match(line)
            if m:
                w.writerow([m.group(1), m.group("key"), m.group("raw"), m.group("val")])
                rows += 1
    print("%d RAM reads -> %s" % (rows, out))


def main():
    path = sys.argv[1]
    if len(sys.argv) > 2 and sys.argv[2].lower() == "ram":
        ram_main(path)
        return
    tid = int(sys.argv[2], 16) if len(sys.argv) > 2 else 0x16
    table = TABLES[tid]
    out = "%s.tbl%02X.csv" % (path, tid)
    rows = 0
    with open(path, encoding="utf-8") as f, open(out, "w", newline="") as o:
        w = csv.writer(o)
        hdr = ["time", "echo_ms", "first_reply_ms", "total_ms", "raw"]
        for fd in table.fields:
            hdr += [fd.name + "_raw", fd.name]
        w.writerow(hdr)
        for line in f:
            m = LINE.match(line)
            if not m or int(m.group("tid"), 16) != tid:
                continue
            frame = bytes(int(x, 16) for x in m.group("hex").split())
            data = frame[4:-1]
            timing = dict(kv.split("=") for kv in m.group("extra").split(", ") if "=" in kv)
            row = [m.group(1), timing.get("echo_ms", ""), timing.get("first_reply_ms", ""),
                   timing.get("total_ms", ""), data.hex(" ")]
            for fd in table.fields:
                raw = fd.raw(data)
                row += ["" if raw is None else raw, fd.text(data)]
            w.writerow(row)
            rows += 1
    print("%d frames -> %s" % (rows, out))


if __name__ == "__main__":
    main()
