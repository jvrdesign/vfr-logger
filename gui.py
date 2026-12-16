"""Minimal Tkinter live viewer. Run: .venv\\Scripts\\python gui.py

Tables 0x16/0x21/0xD0/0xD1 and any selected RAM variables are polled as
separate scheduler jobs, each with its own interval (0 = as often as possible,
sharing the line round-robin with the other 0-interval jobs). Change the
selection or intervals and press Apply; it takes effect live. Variables of a
modified ECU image are added from a .vfrvars file at start (VARS.md).

Record writes logs/rec_<date>.csv (wide, for graphing), .units.csv and
.raw.csv (undecoded, for re-decode/replay); see vfrlog/recorder.py.
"""
import logging
import os
import queue
import sys
import time
import tkinter as tk
from tkinter import ttk

from vfrlog import kwp, local, logsetup, ramvars, transport, varfile
from vfrlog.ramvars import BY_KEY, RAM_VARS
from vfrlog.recorder import Recorder
from vfrlog.scheduler import ram_job, table_job
from vfrlog.session import Session
from vfrlog.tables import TABLES

# (table id, enabled by default, default interval s)
TABLE_JOBS = [(0x16, True, "0"), (0x21, True, "0.25"), (0xD0, True, "0.25"), (0xD1, True, "0.1")]
TICK, PARTIAL, UNTICK = "\u2611 ", "\u25a3 ", "\u2610 "   # checked, some, unchecked
BYTE_MS = 0.96          # 10400 baud 8N1
TURNAROUND_MS = 7.0     # ECU ~4 ms + USB/latency (measured)
log = logging.getLogger("gui")


def table_txn_ms(n):
    return (15 + n) * BYTE_MS + TURNAROUND_MS      # req 5 + echo 5 + reply 5+n


RAM_TXN_MS = 17 * BYTE_MS + TURNAROUND_MS           # req 6 + echo 6 + reply 5


class App:
    def __init__(self, root, log_path):
        self.root = root
        self.events = queue.Queue()
        self.session = None
        self.counts = {}        # group iid -> frames since last rate update
        self.last_seen = {}     # group iid -> time of last data
        self.rate_t0 = time.time()
        self.ram_rows = []      # keys currently shown in the tree
        self.recorder = Recorder(logsetup.LOG_DIR)
        root.title("VFR1200 K-line viewer")

        # ---- row 1: adapter ----------------------------------------------
        top = ttk.Frame(root, padding=4)
        top.pack(fill="x")
        ttk.Label(top, text="Adapter").pack(side="left")
        self.dev_var = tk.StringVar()
        self.dev_box = ttk.Combobox(top, textvariable=self.dev_var, width=36, state="readonly")
        self.dev_box.pack(side="left", padx=2)
        ttk.Button(top, text="Refresh", command=self.refresh_devices).pack(side="left")
        ttk.Label(top, text=" Echo").pack(side="left")
        self.echo_var = tk.StringVar(value=kwp.ECHO_AUTO)
        ttk.Combobox(top, textvariable=self.echo_var, width=5, state="readonly",
                     values=[kwp.ECHO_AUTO, kwp.ECHO_ON, kwp.ECHO_OFF]).pack(side="left")
        self.conn_btn = ttk.Button(top, text="Connect", command=self.toggle)
        self.conn_btn.pack(side="left", padx=8)
        self.rec_btn = ttk.Button(top, text="Record", command=self.toggle_record)
        self.rec_btn.pack(side="left")
        self.rec_var = tk.StringVar(value="not recording")
        ttk.Label(top, textvariable=self.rec_var, font=("Consolas", 9)).pack(side="left", padx=6)

        # ---- row 2: jobs -------------------------------------------------
        jobs = ttk.Frame(root, padding=(4, 0))
        jobs.pack(fill="x")
        self.table_ctrl = {}
        for tid, en, iv in TABLE_JOBS:
            e = tk.BooleanVar(value=en)
            i = tk.StringVar(value=iv)
            ttk.Checkbutton(jobs, text="0x%02X %s" % (tid, TABLES[tid].name), variable=e).pack(side="left")
            ttk.Entry(jobs, textvariable=i, width=5).pack(side="left", padx=(0, 8))
            self.table_ctrl[tid] = (e, i)
        self.ram_en = tk.BooleanVar(value=True)
        self.ram_iv = tk.StringVar(value="0")
        ttk.Checkbutton(jobs, text="RAM (each var)", variable=self.ram_en).pack(side="left")
        ttk.Entry(jobs, textvariable=self.ram_iv, width=5).pack(side="left")
        ttk.Label(jobs, text=" s ").pack(side="left")
        ttk.Button(jobs, text="Apply", command=self.apply_jobs).pack(side="left", padx=6)

        self.status_var = tk.StringVar(value="idle")
        self.id_var = tk.StringVar(value="ECU ID: -")
        self.stats_var = tk.StringVar(value="")
        self.load_var = tk.StringVar(value="")
        for var in (self.status_var, self.id_var, self.stats_var, self.load_var):
            ttk.Label(root, textvariable=var, anchor="w", font=("Consolas", 9)).pack(fill="x", padx=4)
        row = ttk.Frame(root)
        row.pack(fill="x", padx=4)
        self.diag_on = tk.BooleanVar(value=log_path is not None)
        self.diag_var = tk.StringVar()
        ttk.Checkbutton(row, text="Diagnostic log", variable=self.diag_on, command=self.toggle_diag).pack(side="left")
        ttk.Label(row, textvariable=self.diag_var, foreground="gray").pack(side="left", padx=6)
        self.show_diag(log_path)

        # ---- values tree | RAM selector ------------------------------------
        pane = ttk.PanedWindow(root, orient="horizontal")
        pane.pack(fill="both", expand=True, padx=4, pady=4)
        left = ttk.Frame(pane)
        cols = ("value", "unit", "raw", "note")
        self.tree = ttk.Treeview(left, columns=cols, height=28)
        self.tree.heading("#0", text="field")
        self.tree.column("#0", width=170)
        for c, w in zip(cols, (80, 45, 70, 330)):
            self.tree.heading(c, text=c)
            self.tree.column(c, width=w, anchor="e" if c in ("value", "raw") else "w")
        sb = ttk.Scrollbar(left, orient="vertical", command=self.tree.yview)
        self.tree.configure(yscrollcommand=sb.set)
        self.tree.pack(side="left", fill="both", expand=True)
        sb.pack(side="left", fill="y")
        for tid, _, _ in TABLE_JOBS:
            t = TABLES[tid]
            g = "t%02X" % tid
            self.tree.insert("", "end", iid=g, text="0x%02X %s" % (tid, t.name), open=True,
                             values=("--", "", "", ""))
            for f in t.fields:
                self.tree.insert(g, "end", iid="%s.%s" % (g, f.name), text=f.name,
                                 values=("--", f.unit, "--", f.note))
        self.tree.insert("", "end", iid="ram", text="RAM", open=True, values=("--", "", "", ""))
        pane.add(left, weight=3)

        right = ttk.Frame(pane)
        ttk.Label(right, text="RAM variables: click to tick, click a group to tick all; then Apply").pack(anchor="w")
        # Checklist: a Treeview whose rows carry a tick mark. Clicking a row
        # toggles it; clicking a group header toggles the whole group.
        self.ram_check = ttk.Treeview(right, columns=("addr",), show="tree headings", height=28,
                                      selectmode="none")
        self.ram_check.heading("#0", text="variable")
        self.ram_check.heading("addr", text="address / type")
        self.ram_check.column("#0", width=210)
        self.ram_check.column("addr", width=110)
        rsb = ttk.Scrollbar(right, orient="vertical", command=self.ram_check.yview)
        self.ram_check.configure(yscrollcommand=rsb.set)
        self.ram_ticked = set()
        self.ram_groups = {}            # group iid -> [keys]
        for v in RAM_VARS:
            g = "grp:" + v.group
            if g not in self.ram_groups:
                self.ram_groups[g] = []
                self.ram_check.insert("", "end", iid=g, text=UNTICK + v.group, open=True)
            self.ram_groups[g].append(v.key())
            self.ram_check.insert(g, "end", iid=v.key(), text=UNTICK + v.name,
                                  values=("%08X %s" % (v.address, v.kind),))
        self.ram_check.pack(side="left", fill="both", expand=True)
        rsb.pack(side="left", fill="y")
        self.ram_check.bind("<ButtonRelease-1>", self.on_ram_click)
        pane.add(right, weight=1)

        ttk.Label(root, text="Errors (newest first)", anchor="w").pack(fill="x", padx=4)
        self.err_list = tk.Listbox(root, height=6, font=("Consolas", 8), foreground="red")
        self.err_list.pack(fill="both", padx=4, pady=(0, 4))

        self.refresh_devices()
        if transport.driver_problem:
            self.add_error(transport.driver_problem)
        self.update_load()
        root.protocol("WM_DELETE_WINDOW", self.on_close)
        root.after(50, self.pump)
        root.after(500, self.refresh_rates)

    # ---- controls --------------------------------------------------------
    def toggle_diag(self):
        try:
            self.show_diag(logsetup.set_file(self.diag_on.get(), "viewer"))
        except OSError as e:
            self.diag_on.set(False)
            self.show_diag(None)
            self.add_error("cannot write the diagnostic log: %s" % e)

    def show_diag(self, path):
        self.diag_var.set(path or "off (tick it before reporting a problem)")

    def refresh_devices(self):
        devs = transport.list_devices()
        items = ["%s  %s" % (d["serial"], d["description"]) for d in devs] + ["SIM  simulated ECU"]
        self.dev_box["values"] = items
        serial = local.pick_cable([d["serial"] for d in devs], local.cable_serial())
        # Several unknown FTDI devices: leave it empty, the user has to choose.
        self.dev_var.set(next((i for i in items if serial and i.startswith(serial + " ")), "" if devs else items[-1]))
        log.info("FTDI devices: %s", devs)

    def interval(self, var, what):
        try:
            return max(0.0, float(var.get()))
        except ValueError:
            self.add_error("bad interval for %s: %r, using 0" % (what, var.get()))
            return 0.0

    def selected_ram(self):
        """Ticked keys, in RAM_VARS order (stable job order)."""
        return [v.key() for v in RAM_VARS if v.key() in self.ram_ticked]

    def on_ram_click(self, event):
        if self.ram_check.identify_region(event.x, event.y) not in ("tree", "cell"):
            return                       # ignore clicks on headings / expander gaps
        if "indicator" in self.ram_check.identify_element(event.x, event.y):
            return                       # expand/collapse arrow, not a tick
        iid = self.ram_check.identify_row(event.y)
        if not iid:
            return
        if iid in self.ram_groups:
            keys = self.ram_groups[iid]
            tick = not all(k in self.ram_ticked for k in keys)
        else:
            keys = [iid]
            tick = iid not in self.ram_ticked
        for k in keys:
            if tick:
                self.ram_ticked.add(k)
            else:
                self.ram_ticked.discard(k)
        self.redraw_ram_ticks()
        self.update_load()

    def redraw_ram_ticks(self):
        for g, keys in self.ram_groups.items():
            n = sum(1 for k in keys if k in self.ram_ticked)
            mark = TICK if n == len(keys) else (PARTIAL if n else UNTICK)
            self.ram_check.item(g, text=mark + g[4:] + ("  (%d/%d)" % (n, len(keys)) if n else ""))
            for k in keys:
                self.ram_check.item(k, text=(TICK if k in self.ram_ticked else UNTICK) + BY_KEY[k].name)

    def current_layout(self):
        """(table ids, RAM keys) that build_jobs() would poll: the recorder's columns."""
        tids = [tid for tid, (en, _) in self.table_ctrl.items() if en.get()]
        keys = self.selected_ram() if self.ram_en.get() else []
        return tids, keys

    def toggle_record(self):
        if self.recorder.active:
            log.info("recording stopped: %s (%d rows)", self.recorder.path, self.recorder.rows)
            self.recorder.stop()
            self.rec_btn.config(text="Record")
            self.rec_var.set("not recording")
        else:
            try:
                path = self.recorder.start(*self.current_layout())
            except OSError as e:
                self.recorder.stop()
                self.add_error("cannot record: %s" % e)
                return
            log.info("recording to %s.csv, columns=%d", path, len(self.recorder.columns))
            self.rec_btn.config(text="Stop rec")
            self.show_rec()

    def show_rec(self):
        if self.recorder.active:
            self.rec_var.set("REC %s.csv  %d rows" % (os.path.basename(self.recorder.path), self.recorder.rows))

    def build_jobs(self):
        jobs = []
        for tid, (en, iv) in self.table_ctrl.items():
            if en.get():
                jobs.append(table_job(tid, self.interval(iv, "0x%02X" % tid)))
        if self.ram_en.get():
            iv = self.interval(self.ram_iv, "RAM")
            for key in self.selected_ram():
                jobs.append(ram_job(BY_KEY[key], iv))
        return jobs

    def update_load(self):
        """Rough line budget: share of time needed by jobs with an interval;
        0-interval jobs just fill whatever is left."""
        load, fill = 0.0, 0
        for tid, (en, iv) in self.table_ctrl.items():
            if en.get():
                try:
                    i = float(iv.get())
                except ValueError:
                    i = 0.0
                ms = table_txn_ms(TABLES[tid].length)
                if i > 0:
                    load += ms / (i * 1000.0)
                else:
                    fill += 1
        if self.ram_en.get():
            try:
                i = float(self.ram_iv.get())
            except ValueError:
                i = 0.0
            for key in self.selected_ram():
                ms = RAM_TXN_MS * len(BY_KEY[key].read_plan())
                if i > 0:
                    load += ms / (i * 1000.0)
                else:
                    fill += 1
        self.load_var.set("line budget: timed jobs %.0f%%%s; %d as-fast-as-possible jobs share the rest"
                          % (load * 100, "  (OVERLOADED: intervals will stretch)" if load > 1 else "", fill))

    def sync_ram_rows(self):
        keys = self.selected_ram() if self.ram_en.get() else []
        for k in self.ram_rows:
            if k not in keys:
                self.tree.delete("ram:" + k)
        for k in keys:
            if k not in self.ram_rows:
                v = BY_KEY[k]
                self.tree.insert("ram", "end", iid="ram:" + k, text="%s %s" % (v.group.split()[0], v.name),
                                 values=("--", v.unit, "--", "%08X %s %s" % (v.address, v.kind, v.note)))
        self.ram_rows = keys

    def apply_jobs(self):
        jobs = self.build_jobs()
        self.sync_ram_rows()
        self.update_load()
        log.info("apply: %d jobs, RAM=%s", len(jobs), self.selected_ram())
        new = self.recorder.set_layout(*self.current_layout())
        if new:
            log.info("recording continues in %s.csv (columns changed)", new)
        if self.session is not None:
            self.session.set_jobs(jobs)

    def toggle(self):
        if self.session is None:
            serial = self.dev_var.get().split(" ")[0]
            if not serial:
                self.add_error("no FTDI device selected")
                return
            jobs = self.build_jobs()
            self.sync_ram_rows()
            self.update_load()
            self.session = Session(serial, self.events, jobs, echo_mode=self.echo_var.get())
            self.session.start()
            self.conn_btn.config(text="Disconnect")
            log.info("connect pressed: serial=%s echo=%s jobs=%s", serial, self.echo_var.get(),
                     [j.name for j in jobs])
        else:
            log.info("disconnect pressed")
            self.stop_session()
            self.conn_btn.config(text="Connect")

    def stop_session(self):
        """Stop the worker and wait until it has closed the FTDI handle, so a
        quick re-Connect does not find the device still open."""
        s = self.session
        self.session = None
        if s is None:
            return
        s.stop()
        s.join(5.0)
        if s.is_alive():
            log.error("session thread did not stop within 5 s; FTDI handle may still be open")
            self.add_error("worker did not stop in 5 s (see log)")
        else:
            log.info("session thread stopped")

    def on_close(self):
        self.stop_session()
        self.recorder.stop()
        self.root.destroy()

    def add_error(self, text):
        self.err_list.insert(0, time.strftime("%H:%M:%S ") + text)
        if self.err_list.size() > 200:
            self.err_list.delete(200, "end")

    # ---- event pump ------------------------------------------------------
    def pump(self):
        # Never let one bad event stop the display loop: log it and carry on.
        try:
            for _ in range(300):
                ev = self.events.get_nowait()
                try:
                    self.handle(ev)
                except Exception:
                    log.exception("GUI failed to handle event %r", ev[:2])
                    self.add_error("GUI error on %s event (see log)" % ev[0])
        except queue.Empty:
            pass
        finally:
            self.root.after(50, self.pump)

    def refresh_rates(self):
        try:
            self._refresh_rates()
        except Exception:
            log.exception("rate refresh failed")
        finally:
            self.root.after(2000, self.refresh_rates)

    def _refresh_rates(self):
        now = time.time()
        dt = now - self.rate_t0
        groups = ["t%02X" % t for t, _, _ in TABLE_JOBS] + ["ram"]
        for g in groups:
            n = self.counts.get(g, 0)
            seen = self.last_seen.get(g)
            if seen is None:
                text = "--"
            elif now - seen > 3.0:
                text = "STALE %.0fs" % (now - seen)
            else:
                text = "%.1f Hz" % (n / dt) if dt > 0 else "--"
            vals = list(self.tree.item(g, "values"))
            vals[0] = text
            self.tree.item(g, values=vals)
            self.counts[g] = 0
        self.rate_t0 = now
        self.show_rec()

    def handle(self, ev):
        kind = ev[0]
        if kind == "status":
            self.status_var.set(ev[1])
            self.recorder.note("status", ev[1], time.time())
        elif kind == "error":
            self.add_error(ev[1])
            self.recorder.note("error", ev[1], time.time())
        elif kind == "wake":
            w = ev[1]
            self.status_var.set("wake low=%.0fms high=%.0fms RXD followed TXD: %s"
                                % (w["low_ms"], w["high_ms"], w["rxd_followed_txd"]))
        elif kind == "id":
            self.id_var.set("ECU ID: %s  (%s)" % (kwp.hexs(ev[1]), "known ECU version" if ev[2] else "MISMATCH"))
        elif kind == "stats":
            s = ev[1]
            self.stats_var.set("tx=%d ok=%d timeout=%d badsum=%d badreply=%d echo_mismatch=%d echo=%s connects=%d"
                               % (s["tx"], s["ok"], s["timeout"], s["bad_checksum"], s["bad_reply"],
                                  s["echo_mismatch"], s["echo"], s["connects"]))
        elif kind == "table":
            tid, data = ev[1], ev[2]
            self.recorder.on_table(tid, data, ev[3])
            t = TABLES.get(tid)
            g = "t%02X" % tid
            if t is None or not self.tree.exists(g):
                return
            self.counts[g] = self.counts.get(g, 0) + 1
            self.last_seen[g] = ev[3]
            if len(data) != t.length:
                self.add_error("0x%02X length %d, expected %d" % (tid, len(data), t.length))
            vals = list(self.tree.item(g, "values"))
            vals[3] = kwp.hexs(data)
            self.tree.item(g, values=vals)
            for f in t.fields:
                raw = f.raw(data)
                self.tree.item("%s.%s" % (g, f.name),
                               values=(f.text(data), f.unit, "--" if raw is None else raw, f.note))
        elif kind == "ram":
            key, raw = ev[1], ev[2]
            self.recorder.on_ram(key, raw, ev[3])
            iid = "ram:" + key
            self.counts["ram"] = self.counts.get("ram", 0) + 1
            self.last_seen["ram"] = ev[3]
            if self.tree.exists(iid):
                v = BY_KEY[key]
                self.tree.item(iid, values=(v.text(raw), v.unit, raw,
                                            "%08X %s %s" % (v.address, v.kind, v.note)))


def load_custom_vars():
    """Add the variables of private/patch.vfrvars or custom.vfrvars, if there is one.
    Returns an error text for the GUI, or None."""
    path = varfile.find()
    if path is None:
        log.info("custom variables: none (no .vfrvars file)")
        return None
    try:
        custom = varfile.load(path)
    except (OSError, ValueError) as e:
        log.error("custom variables: %s refused: %s", path, e)
        return "%s not used: %s" % (os.path.basename(path), e)
    ramvars.install(custom)
    log.info("custom variables: %s from %s, %d variables", custom.name, path, len(custom.variables))
    return None


def selftest(root, app):
    """--selftest: 4 s against the simulator, never a real cable. Returns the exit code.
    The build runs it on the .exe, to see that everything it needs was packed."""
    logsetup.set_file(True, "selftest")     # the .exe has no console to report to
    app.dev_var.set("SIM  simulated ECU")
    app.toggle()
    ok = []
    root.after(4000, lambda: (ok.append(app.last_seen.get("t16") is not None), root.quit()))
    root.mainloop()
    log.info("selftest: %s, %s", "ok" if ok and ok[0] else "NO DATA", app.status_var.get())
    return 0 if ok and ok[0] else 1


def main():
    path = logsetup.setup("viewer")
    problem = load_custom_vars()       # before App: it builds the variable list once
    root = tk.Tk()
    app = App(root, path)
    if problem:
        app.add_error(problem)
    code = 0
    try:
        if "--selftest" in sys.argv:
            code = selftest(root, app)
        else:
            root.mainloop()
    finally:
        app.stop_session()
        app.recorder.stop()
        transport.shutdown()   # close leftovers, unload the D2XX DLL
    return code


if __name__ == "__main__":
    sys.exit(main())
