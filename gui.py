"""Minimal Tkinter live viewer. Run: .venv\\Scripts\\python gui.py

Tables 0x16/0x21/0xD0/0xD1 and any selected RAM variables are polled as
separate scheduler jobs, each with its own interval (0 = as often as possible,
sharing the line round-robin with the other 0-interval jobs). Change the
selection or intervals and press Apply; it takes effect live. Variables of a
modified ECU image are added from a .vfrvars file at start (VARS.md).

This file is widgets only. What is polled is a PollConfig (vfrlog/pollconfig.py);
connecting, recording and the live values are a LoggingRun (vfrlog/logrun.py).

Record writes logs/rec_<date>.csv (wide, for graphing), .units.csv and
.raw.csv (undecoded, for re-decode/replay); see vfrlog/recorder.py.
"""
import logging
import os
import sys
import time
import tkinter as tk
from tkinter import ttk

from vfrlog import kwp, local, logrun, logsetup, pollconfig, ramvars, transport, varfile
from vfrlog.logrun import LoggingRun
from vfrlog.pollconfig import PollConfig, TableSetting, parse_interval
from vfrlog.sim import SimTransport
from vfrlog.tables import TABLES
from vfrlog.transport import D2xxTransport

TABLE_IDS = [s.id for s in pollconfig.DEFAULT.tables]
TICK, PARTIAL, UNTICK = "\u2611 ", "\u25a3 ", "\u2610 "   # checked, some, unchecked
log = logging.getLogger("gui")


class App:
    def __init__(self, root, log_path, variables=ramvars.STOCK):
        self.root = root
        self.variables = variables
        self.run = LoggingRun(variables)
        self.shown = {}         # tree group or row -> the (data, time) it shows
        self.last_seen = {}     # group iid -> time of last data
        self.shown_status = self.shown_wake = None
        self.shown_errors = 0
        self.ram_rows = []      # keys currently shown in the tree
        root.title("VFR1200 K-line viewer, version %s" % local.version())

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
        for tid, en, iv in pollconfig.DEFAULT.tables:
            e = tk.BooleanVar(value=en)
            i = tk.StringVar(value="%g" % iv)
            ttk.Checkbutton(jobs, text="0x%02X %s" % (tid, TABLES[tid].name), variable=e).pack(side="left")
            ttk.Entry(jobs, textvariable=i, width=5).pack(side="left", padx=(0, 8))
            self.table_ctrl[tid] = (e, i)
        self.ram_en = tk.BooleanVar(value=pollconfig.DEFAULT.ram_enabled)
        self.ram_iv = tk.StringVar(value="%g" % pollconfig.DEFAULT.ram_interval_s)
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
        for tid in TABLE_IDS:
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
        for v in variables.all:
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

    def selection(self, report=False):
        """The PollConfig the widgets show. report: complain about intervals that are not numbers."""
        def interval(var, what, used):
            v = parse_interval(var.get())
            if v is None and report and used:
                self.add_error("bad interval for %s: %r, using 0" % (what, var.get()))
            return v or 0.0
        return PollConfig(
            tuple(TableSetting(tid, en.get(), interval(iv, "0x%02X" % tid, en.get()))
                  for tid, (en, iv) in self.table_ctrl.items()),
            self.ram_en.get(), interval(self.ram_iv, "RAM", self.ram_en.get()),
            tuple(self.ram_ticked)).normalized(self.variables)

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
                self.ram_check.item(k, text=(TICK if k in self.ram_ticked else UNTICK) + self.variables.by_key[k].name)

    def toggle_record(self):
        if self.run.snapshot().recording:
            self.run.stop_recording()
        else:
            if not self.run.snapshot().running:
                self.apply_jobs()           # what the next Connect will poll
            self.run.start_recording(logsetup.LOG_DIR)
        self.render()

    def update_load(self):
        """Rough line budget: share of time needed by jobs with an interval;
        0-interval jobs just fill whatever is left."""
        load, fill = self.selection().line_load(self.variables)
        self.load_var.set("line budget: timed jobs %.0f%%%s; %d as-fast-as-possible jobs share the rest"
                          % (load * 100, "  (OVERLOADED: intervals will stretch)" if load > 1 else "", fill))

    def sync_ram_rows(self):
        keys = self.run.snapshot().config.record_ram
        for k in self.ram_rows:
            if k not in keys:
                self.tree.delete("ram:" + k)
                self.shown.pop("ram:" + k, None)
        for k in keys:
            if k not in self.ram_rows:
                v = self.variables.by_key[k]
                self.tree.insert("ram", "end", iid="ram:" + k, text="%s %s" % (v.group.split()[0], v.name),
                                 values=("--", v.unit, "--", "%08X %s %s" % (v.address, v.kind, v.note)))
        self.ram_rows = keys

    def apply_jobs(self):
        self.run.apply(self.selection(report=True))
        self.sync_ram_rows()
        self.update_load()

    def toggle(self):
        if not self.run.snapshot().running:
            serial = self.dev_var.get().split(" ")[0]
            if not serial:
                self.add_error("no FTDI device selected")
                return
            log.info("connect pressed: serial=%s echo=%s", serial, self.echo_var.get())
            self.apply_jobs()
            if serial == "SIM":
                adapter = lambda: SimTransport(ram=self.variables.sim)      # noqa: E731
            else:
                adapter = lambda: D2xxTransport(serial)                     # noqa: E731
            self.render()                   # errors of the last session, before they are cleared
            self.run.start(adapter, echo_mode=self.echo_var.get())
        else:
            log.info("disconnect pressed")
            self.run.stop()
        self.render()

    def close_run(self):
        self.run.stop()
        self.run.stop_recording()

    def on_close(self):
        self.close_run()
        self.root.destroy()

    def add_error(self, text):
        """A problem of the window itself; those of the run come with its state."""
        self.insert_error(time.strftime("%H:%M:%S ") + text)

    def insert_error(self, line):
        self.err_list.insert(0, line)
        if self.err_list.size() > 200:
            self.err_list.delete(200, "end")

    # ---- display ---------------------------------------------------------
    def pump(self):
        # Never let a display problem stop the display loop: log it and carry on.
        try:
            self.render()
        except Exception as e:
            log.exception("GUI failed to show the state")
            self.add_error("GUI error (see log): %s" % e)
        finally:
            self.root.after(50, self.pump)

    def render(self):
        """Show the run's state; only what changed since the last time."""
        st = self.run.snapshot()
        self.conn_btn.config(text="Disconnect" if st.running else "Connect")
        self.rec_btn.config(text="Stop rec" if st.recording else "Record")
        self.rec_var.set("REC %s.csv  %d rows" % (os.path.basename(st.rec_path), st.rec_rows)
                         if st.recording else "not recording")
        new = min(st.error_count - self.shown_errors, len(st.errors))
        self.shown_errors = st.error_count
        for line in reversed(st.errors[:new]):
            self.insert_error(line)
        if st.wake is not None and st.wake is not self.shown_wake:
            w = st.wake
            self.status_var.set("wake low=%.0fms high=%.0fms RXD followed TXD: %s"
                                % (w["low_ms"], w["high_ms"], w["rxd_followed_txd"]))
        self.shown_wake = st.wake
        if st.status != self.shown_status:
            self.status_var.set(st.status)
            self.shown_status = st.status
        if st.id_data is not None:
            self.id_var.set("ECU ID: %s  (%s)" % (kwp.hexs(st.id_data),
                                                  "known ECU version" if st.id_match else "MISMATCH"))
        if st.stats:
            s = st.stats
            self.stats_var.set("tx=%d ok=%d timeout=%d badsum=%d badreply=%d echo_mismatch=%d echo=%s connects=%d"
                               % (s["tx"], s["ok"], s["timeout"], s["bad_checksum"], s["bad_reply"],
                                  s["echo_mismatch"], s["echo"], s["connects"]))
        for tid, reply in st.tables.items():
            g = "t%02X" % tid
            if self.shown.get(g) is not reply:
                self.shown[g] = reply
                self.show_table(g, tid, *reply)
        for key, reply in st.ram.items():
            iid = "ram:" + key
            if self.shown.get(iid) is not reply and self.tree.exists(iid):
                self.shown[iid] = reply
                raw, ts = reply
                self.last_seen["ram"] = max(ts, self.last_seen.get("ram", 0.0))
                v = self.variables.by_key[key]
                self.tree.item(iid, values=(v.text(raw), v.unit, raw, "%08X %s %s" % (v.address, v.kind, v.note)))

    def show_table(self, g, tid, data, ts):
        t = TABLES[tid]
        self.last_seen[g] = ts
        if len(data) != t.length:
            self.add_error("0x%02X length %d, expected %d" % (tid, len(data), t.length))
        vals = list(self.tree.item(g, "values"))
        vals[3] = kwp.hexs(data)
        self.tree.item(g, values=vals)
        for f in t.fields:
            raw = f.raw(data)
            self.tree.item("%s.%s" % (g, f.name), values=(f.text(data), f.unit, "--" if raw is None else raw, f.note))

    def refresh_rates(self):
        try:
            rates, now = self.run.snapshot().rates, time.time()
            for g, key in [("t%02X" % t, t) for t in TABLE_IDS] + [("ram", logrun.RAM)]:
                seen = self.last_seen.get(g)
                if seen is None:
                    text = "--"
                elif now - seen > 3.0:
                    text = "STALE %.0fs" % (now - seen)
                else:
                    text = "%.1f Hz" % rates[key] if key in rates else "--"
                vals = list(self.tree.item(g, "values"))
                vals[0] = text
                self.tree.item(g, values=vals)
        except Exception:
            log.exception("rate refresh failed")
        finally:
            self.root.after(2000, self.refresh_rates)


def load_custom_vars():
    """(Variables, error text or None): stock plus those of private/patch.vfrvars or
    custom.vfrvars, if there is one."""
    path = varfile.find()
    if path is None:
        log.info("custom variables: none (no .vfrvars file)")
        return ramvars.STOCK, None
    try:
        custom = varfile.load(path)
    except (OSError, ValueError) as e:
        log.error("custom variables: %s refused: %s", path, e)
        return ramvars.STOCK, "%s not used: %s" % (os.path.basename(path), e)
    log.info("custom variables: %s from %s, %d variables", custom.name, path, len(custom.variables))
    return ramvars.Variables(custom), None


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
    variables, problem = load_custom_vars()
    root = tk.Tk()
    app = App(root, path, variables)
    if problem:
        app.add_error(problem)
    code = 0
    try:
        if "--selftest" in sys.argv:
            code = selftest(root, app)
        else:
            root.mainloop()
    finally:
        app.close_run()
        transport.shutdown()   # close leftovers, unload the D2XX DLL
    return code


if __name__ == "__main__":
    sys.exit(main())
