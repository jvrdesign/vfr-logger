/*
 * VFR log viewer: UI. One graph ("lane") per selected channel, all sharing
 * the time axis; a cursor line across every lane shows each value at the
 * same instant, and a click drops a marker for time differences.
 * Data model and file reading: core.js.
 */
"use strict";

(function () {
  var LABEL_W = 230, RIGHT = 14, AXIS_H = 46, EV_H = 16, MIN_LANE = 64, MIN_SPAN = 0.02;
  var DEFAULT = ["16.rpm", "16.tps_pct", "16.speed", "D1.gear", "D1.clutch", "gps.speed_kmh"];
  var STORE = "vfrviewer.selection", STORE_Y = "vfrviewer.autoY";

  var $ = function (id) { return document.getElementById(id); };
  var axis = $("axis"), lanes = $("lanes"), wrap = $("lanesWrap"), tip = $("tip");

  var rec = null;                // current recording (VfrCore.buildRecording)
  var files = {};                // name -> text of the opened files
  var selected = [];             // channel names, in lane order
  var slots = {};                // channel name -> palette slot 0..7 (kept while selected)
  var view = { x0: 0, x1: 1 };
  var cursorT = null, markerT = null, hoverEvent = null;
  var drag = null;               // {x, x0, x1, box, moved}
  var css = {}, laneH = MIN_LANE, frame = 0;

  var autoY = true;              // false: each lane keeps the whole recording's y range
  try { selected = JSON.parse(localStorage.getItem(STORE)) || []; } catch (e) { selected = []; }
  try { autoY = localStorage.getItem(STORE_Y) !== "0"; } catch (e) { autoY = true; }

  // ---- loading ---------------------------------------------------------------
  async function open(fileList) {
    try {
      var got = await VfrCore.readFiles(fileList);
      files = got;
      var bases = VfrCore.recordingBases(files);
      if (!bases.length) throw new Error("no recording .csv in " + Array.prototype.map.call(fileList, function (f) { return f.name; }).join(", "));
      var pick = $("pick");
      pick.innerHTML = "";
      bases.forEach(function (b) { var o = document.createElement("option"); o.value = o.textContent = b; pick.appendChild(o); });
      pick.hidden = bases.length < 2;
      load(bases[bases.length - 1]);
    } catch (e) {
      $("info").innerHTML = '<span class="err">' + esc(String(e.message || e)) + "</span>";
    }
  }

  function load(base) {
    rec = VfrCore.buildRecording(base, files[base + ".csv"], files[base + ".units.csv"], files[base + ".raw.csv"]);
    $("pick").value = base;
    var known = {};
    rec.channels.forEach(function (c) { known[c.name] = true; });
    var keep = selected.filter(function (n) { return known[n]; });
    if (!keep.length) keep = DEFAULT.filter(function (n) { return known[n]; });
    selected = [];
    slots = {};
    keep.forEach(select);
    var missing = [];
    if (!files[base + ".units.csv"]) missing.push("units");
    if (!files[base + ".raw.csv"]) missing.push("raw (no event markers)");
    var errs = rec.events.filter(function (e) { return e.kind === "error"; }).length;
    var rates = rec.sources.filter(function (s) { return s.count > 1; })
      .sort(function (a, b) { return b.count - a.count; }).slice(0, 6)
      .map(function (s) { return (/^[0-9A-F]{2}$/.test(s.src) ? "0x" + s.src : s.src) + " " + s.rate.toFixed(1) + " Hz"; });
    $("info").innerHTML =
      "<b>" + esc(base) + "</b><br>" + duration(rec.t1 - rec.t0) + " · " + rec.rows.toLocaleString() + " rows · " +
      rec.events.length + " events" + (errs ? ' (<span class="err">' + errs + " errors</span>)" : "") +
      "<br>" + esc(rates.join(" · ")) +
      (missing.length ? '<br><span class="err">missing: ' + missing.join(", ") + "</span>" : "");
    $("title").textContent = base;
    $("empty").hidden = true;
    markerT = null;
    fit();
    buildList();
  }

  // ---- channel list ------------------------------------------------------------
  function buildList() {
    var box = $("channels"), filter = $("filter").value.trim().toLowerCase();
    box.innerHTML = "";
    if (!rec) return;
    var groups = {}, order = [];
    rec.channels.forEach(function (c) {
      if (filter && (c.name + " " + c.note).toLowerCase().indexOf(filter) < 0) return;
      if (!groups[c.group]) { groups[c.group] = []; order.push(c.group); }
      groups[c.group].push(c);
    });
    order.forEach(function (g) {
      var d = document.createElement("details");
      d.open = true;
      var s = document.createElement("summary");
      s.textContent = g;
      d.appendChild(s);
      groups[g].forEach(function (c) {
        var on = selected.indexOf(c.name) >= 0;
        var row = document.createElement("div");
        row.className = "ch" + (on ? " on" : "") + (c.count ? "" : " nodata");
        row.title = [c.name, c.note, c.source, c.count ? c.count.toLocaleString() + " samples" : "no data"]
          .filter(Boolean).join("\n");
        var sw = document.createElement("span");
        sw.className = "sw";
        if (on) sw.style.background = color(c.name);
        var nm = document.createElement("span");
        nm.className = "nm";
        nm.textContent = shortName(c.name);
        var un = document.createElement("span");
        un.className = "un";
        un.textContent = c.unit === "raw" ? "" : c.unit;
        row.appendChild(sw); row.appendChild(nm); row.appendChild(un);
        row.onclick = function () { toggle(c.name); };
        d.appendChild(row);
      });
      box.appendChild(d);
    });
  }

  function shortName(n) {
    if (n.indexOf("ram.") === 0 || n.indexOf("gps.") === 0) return n.slice(4);
    return n.slice(n.indexOf(".") + 1);
  }

  function select(name) {
    if (selected.indexOf(name) >= 0) return;
    selected.push(name);
    // Colour follows the channel: the first palette slot no other graph uses, kept until removed.
    var used = {};
    selected.forEach(function (n) { if (slots[n] !== undefined) used[slots[n]] = (used[slots[n]] || 0) + 1; });
    var best = 0;
    for (var s = 0; s < 8; s++) { if (!used[s]) { best = s; break; } if ((used[s] || 0) < (used[best] || 0)) best = s; }
    slots[name] = best;
  }

  function toggle(name) {
    var i = selected.indexOf(name);
    if (i >= 0) { selected.splice(i, 1); delete slots[name]; } else select(name);
    save();
    buildList();
    schedule();
  }

  function save() { try { localStorage.setItem(STORE, JSON.stringify(selected)); } catch (e) { /* private mode */ } }

  function color(name) { return css["s" + ((slots[name] || 0) + 1)]; }

  function channel(name) {
    for (var i = 0; i < rec.channels.length; i++) if (rec.channels[i].name === name) return rec.channels[i];
    return null;
  }

  // ---- view ----------------------------------------------------------------------
  function fit() {
    var pad = Math.max(0.01, (rec.t1 - rec.t0) * 0.01);
    view = { x0: rec.t0 - pad, x1: rec.t1 + pad };
    schedule();
  }

  function clampView() {
    var span = view.x1 - view.x0, full = (rec.t1 - rec.t0) * 1.2 + 1;
    if (span < MIN_SPAN) { var c = (view.x0 + view.x1) / 2; view.x0 = c - MIN_SPAN / 2; view.x1 = c + MIN_SPAN / 2; span = MIN_SPAN; }
    if (span > full) { var m = (rec.t0 + rec.t1) / 2; view.x0 = m - full / 2; view.x1 = m + full / 2; span = full; }
    var lo = rec.t0 - span * 0.5, hi = rec.t1 + span * 0.5;
    if (view.x0 < lo) { view.x0 = lo; view.x1 = lo + span; }
    if (view.x1 > hi) { view.x1 = hi; view.x0 = hi - span; }
  }

  function zoom(factor, aboutT) {
    view.x0 = aboutT - (aboutT - view.x0) * factor;
    view.x1 = aboutT + (view.x1 - aboutT) * factor;
    clampView();
    schedule();
  }

  function pan(dt) { view.x0 += dt; view.x1 += dt; clampView(); schedule(); }

  function plotW() { return Math.max(10, axis.clientWidth - LABEL_W - RIGHT); }
  function xOf(t) { return LABEL_W + (t - view.x0) / (view.x1 - view.x0) * plotW(); }
  function tOf(x) { return view.x0 + (x - LABEL_W) / plotW() * (view.x1 - view.x0); }

  // ---- drawing ---------------------------------------------------------------------
  function schedule() { if (!frame) frame = requestAnimationFrame(function () { frame = 0; draw(); }); }

  function readCss() {
    var st = getComputedStyle(document.documentElement);
    ["surface-1", "surface-2", "text-primary", "text-secondary", "grid", "axis", "critical", "gap", "cursor", "marker",
      "s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8"].forEach(function (k) { css[k] = st.getPropertyValue("--" + k).trim(); });
  }

  function setup(canvas, h) {
    var dpr = window.devicePixelRatio || 1, w = canvas.clientWidth;
    canvas.style.height = h + "px";
    if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
      canvas.width = Math.round(w * dpr);
      canvas.height = Math.round(h * dpr);
    }
    var ctx = canvas.getContext("2d");
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);
    return ctx;
  }

  function draw() {
    readCss();
    var n = selected.length;
    laneH = Math.max(MIN_LANE, Math.floor(wrap.clientHeight / Math.max(1, n)));
    var a = setup(axis, AXIS_H), l = setup(lanes, Math.max(1, n * laneH));
    if (!rec) return;
    var ticks = timeTicks();
    drawAxis(a, ticks);
    drawGaps(l, n * laneH);
    for (var i = 0; i < n; i++) {
      var ch = channel(selected[i]);
      if (ch) drawLane(l, ch, i * laneH, laneH, ticks);
    }
    drawLines(a, AXIS_H, true);
    drawLines(l, n * laneH, false);
    if (drag && drag.box) {
      l.fillStyle = css.gap; a.fillStyle = css.gap;
      var xa = Math.min(drag.bx0, drag.bx1), xb = Math.max(drag.bx0, drag.bx1);
      l.fillRect(xa, 0, xb - xa, n * laneH);
      a.fillRect(xa, 0, xb - xa, AXIS_H);
    }
    readout();
  }

  function niceStep(span, count) {
    var raw = span / Math.max(1, count), p = Math.pow(10, Math.floor(Math.log10(raw)));
    var steps = [1, 2, 5, 10];
    for (var i = 0; i < steps.length; i++) if (steps[i] * p >= raw) return steps[i] * p;
    return 10 * p;
  }

  function timeTicks() {
    var span = view.x1 - view.x0, step = niceStep(span, plotW() / 110);
    if (step > 1) {   // minutes and seconds read better in 1/2/5/10/15/30/60 s steps
      var nice = [1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600];
      for (var i = 0; i < nice.length; i++) if (nice[i] >= span / Math.max(1, plotW() / 110)) { step = nice[i]; break; }
    }
    var out = [], t = Math.ceil(view.x0 / step) * step;
    for (; t <= view.x1; t += step) out.push(t);
    return { step: step, list: out };
  }

  function fmtT(t, step) {
    var neg = t < 0; t = Math.abs(t);
    var dec = step >= 1 ? 0 : Math.min(3, Math.ceil(-Math.log10(step) - 1e-9));
    var s;
    if (t >= 60) {
      var m = Math.floor(t / 60), sec = t - m * 60;
      s = m + ":" + (sec < 10 ? "0" : "") + sec.toFixed(dec);
    } else s = t.toFixed(dec) + " s";
    return (neg ? "−" : "") + s;
  }

  function drawAxis(ctx, ticks) {
    var w = axis.clientWidth;
    ctx.fillStyle = css["surface-1"];
    ctx.fillRect(0, 0, w, AXIS_H);
    ctx.strokeStyle = css.axis;
    ctx.lineWidth = 1;
    ctx.beginPath(); ctx.moveTo(LABEL_W, AXIS_H - 0.5); ctx.lineTo(w - RIGHT, AXIS_H - 0.5); ctx.stroke();
    ctx.font = "11px system-ui, 'Segoe UI', sans-serif";
    ctx.fillStyle = css["text-secondary"];
    ctx.textBaseline = "alphabetic";
    ctx.textAlign = "center";
    ticks.list.forEach(function (t) {
      var x = Math.round(xOf(t)) + 0.5;
      ctx.beginPath(); ctx.moveTo(x, AXIS_H - 6); ctx.lineTo(x, AXIS_H); ctx.stroke();
      ctx.fillText(fmtT(t, ticks.step), x, AXIS_H - 10);
    });
    ctx.textAlign = "left";
    ctx.fillText("Events", 12, EV_H - 3);
    ctx.fillText("Time (recording t)", 12, AXIS_H - 10);
    // status / error notes from .raw.csv: ticks, errors in the critical colour; hover for the text
    rec.events.forEach(function (e) {
      var x = xOf(e.t);
      if (x < LABEL_W - 2 || x > w - RIGHT + 2) return;
      ctx.fillStyle = e.kind === "error" ? css.critical : css["text-secondary"];
      ctx.fillRect(Math.round(x) - 1, 3, e === hoverEvent ? 4 : 2, EV_H - 5);
    });
  }

  /** Shade pauses of the busiest source (disconnects, re-wakes) across every lane. */
  function drawGaps(ctx, h) {
    var src = rec.sources.slice().sort(function (a, b) { return b.count - a.count; })[0];
    if (!src) return;
    var ch = rec.channels.filter(function (c) { return c.src === src.src; })[0];
    if (!ch) return;
    var T = ch.times, i0 = Math.max(1, VfrCore.indexAt(T, view.x0)), i1 = Math.min(T.length - 1, VfrCore.indexAt(T, view.x1) + 1);
    ctx.fillStyle = css.gap;
    for (var i = i0; i <= i1; i++) {
      if (T[i] - T[i - 1] > ch.gap) {
        var xa = Math.max(LABEL_W, xOf(T[i - 1])), xb = Math.min(axis.clientWidth - RIGHT, xOf(T[i]));
        if (xb > xa) ctx.fillRect(xa, 0, xb - xa, h);
      }
    }
  }

  function setAutoY(on) {
    autoY = on;
    $("autoY").checked = on;
    try { localStorage.setItem(STORE_Y, on ? "1" : "0"); } catch (e) { /* private mode */ }
    schedule();
  }

  function drawLane(ctx, ch, top, h, ticks) {
    var w = axis.clientWidth, L = LABEL_W, R = w - RIGHT, col = color(ch.name);
    var T = ch.times, V = ch.values, n = T.length;
    var i0 = Math.max(0, VfrCore.indexAt(T, view.x0)), i1 = Math.min(n - 1, VfrCore.indexAt(T, view.x1) + 1);

    var r = VfrCore.yRange(ch, i0, i1, autoY), lo = r[0], hi = r[1];
    var y0 = top + 8, y1 = top + h - 8;
    var yOf = function (v) { return y1 - (v - lo) / (hi - lo) * (y1 - y0); };

    // frame, grid
    ctx.strokeStyle = css.grid;
    ctx.lineWidth = 1;
    ctx.beginPath(); ctx.moveTo(0, top + h - 0.5); ctx.lineTo(w, top + h - 0.5); ctx.stroke();
    ticks.list.forEach(function (t) {
      var x = Math.round(xOf(t)) + 0.5;
      ctx.beginPath(); ctx.moveTo(x, top); ctx.lineTo(x, top + h - 1); ctx.stroke();
    });
    var ystep = ch.discrete ? Math.max(1, niceStep(hi - lo, (y1 - y0) / 22)) : niceStep(hi - lo, (y1 - y0) / 26);
    ctx.font = "10px system-ui, 'Segoe UI', sans-serif";
    ctx.textAlign = "right";
    ctx.textBaseline = "middle";
    for (var yv = Math.ceil(lo / ystep) * ystep; yv <= hi; yv += ystep) {
      var yy = Math.round(yOf(yv)) + 0.5;
      ctx.strokeStyle = css.grid;
      ctx.beginPath(); ctx.moveTo(L, yy); ctx.lineTo(R, yy); ctx.stroke();
      ctx.fillStyle = css["text-secondary"];
      ctx.fillText(fmtNum(yv, ystep), L - 6, yy);
    }

    // data: step line (sample-and-hold), min/max per pixel when samples outnumber pixels
    ctx.save();
    ctx.beginPath(); ctx.rect(L, top, R - L, h); ctx.clip();
    ctx.strokeStyle = col;
    ctx.lineJoin = "round";
    ctx.beginPath();
    var dense = (i1 - i0) > (R - L) * 1.5;
    ctx.lineWidth = dense ? 1.25 : 2;
    var pen = false, prevY = 0;
    if (!dense) {
      for (var k = i0; k <= i1; k++) {
        var val = V[k];
        if (val !== val) { if (pen) ctx.lineTo(xOf(T[k]), prevY); pen = false; continue; }
        var x = xOf(T[k]), y = yOf(val);
        if (!pen || T[k] - T[k - 1] > ch.gap) { if (pen) ctx.lineTo(xOf(T[k - 1] + Math.min(ch.gap, 0.25)), prevY); ctx.moveTo(x, y); pen = true; }
        else { ctx.lineTo(x, prevY); ctx.lineTo(x, y); }
        prevY = y;
      }
      if (pen && i1 === n - 1) ctx.lineTo(Math.min(R, xOf(T[n - 1] + Math.min(ch.gap, 0.25))), prevY);
    } else {
      var px = null, bF = 0, bMin = 0, bMax = 0, bL = 0;
      var flush = function () {
        if (px === null) return;
        if (!pen) { ctx.moveTo(px, yOf(bF)); pen = true; } else ctx.lineTo(px, yOf(bF));
        ctx.lineTo(px, yOf(bMin)); ctx.lineTo(px, yOf(bMax)); ctx.lineTo(px, yOf(bL));
        px = null;
      };
      for (var j = i0; j <= i1; j++) {
        var vj = V[j];
        if (vj !== vj || (j > i0 && T[j] - T[j - 1] > ch.gap)) { flush(); pen = false; if (vj !== vj) continue; }
        var p = Math.round(xOf(T[j]));
        if (p !== px) { flush(); px = p; bF = bMin = bMax = bL = vj; }
        else { if (vj < bMin) bMin = vj; if (vj > bMax) bMax = vj; bL = vj; }
      }
      flush();
    }
    ctx.stroke();
    ctx.restore();

    // label column: swatch, name, unit, value at the cursor (or marker)
    ctx.fillStyle = css["surface-1"];
    ctx.fillRect(0, top, L - 34, h - 1);
    ctx.fillStyle = col;
    ctx.fillRect(10, top + 10, 4, Math.min(28, h - 20));
    ctx.textAlign = "left";
    ctx.textBaseline = "alphabetic";
    ctx.fillStyle = css["text-primary"];
    ctx.font = "600 12px system-ui, 'Segoe UI', sans-serif";
    ctx.fillText(clip(ctx, ch.name, L - 116), 22, top + 21);
    var at = cursorT !== null ? cursorT : markerT;
    var shown = at === null ? NaN : VfrCore.valueAt(ch, at);
    ctx.font = "600 17px system-ui, 'Segoe UI', sans-serif";
    var vtxt = shown === shown ? fmtValue(shown, ch) : "–";
    ctx.fillText(vtxt, 22, top + 42);
    var vw = ctx.measureText(vtxt).width;
    ctx.font = "11px system-ui, 'Segoe UI', sans-serif";
    ctx.fillStyle = css["text-secondary"];
    if (ch.unit && ch.unit !== "raw" && ch.unit !== "hex") ctx.fillText(ch.unit, 26 + vw, top + 42);
    if (!ch.count) ctx.fillText("no data in this recording", 22, top + 58);
    // remove button
    ctx.fillText("✕", L - 84, top + 21);
  }

  function clip(ctx, s, maxW) {
    if (ctx.measureText(s).width <= maxW) return s;
    while (s.length > 3 && ctx.measureText(s + "…").width > maxW) s = s.slice(0, -1);
    return s + "…";
  }

  function fmtNum(v, step) {
    var dec = step >= 1 ? 0 : Math.min(4, Math.ceil(-Math.log10(step) - 1e-9));
    return (Math.abs(v) < step / 2 ? 0 : v).toFixed(dec);
  }

  /** Value text: integers as is, others with up to 3 significant decimals. */
  function fmtValue(v, ch) {
    if (ch.name === "D1.gear") return v === 0 ? "N" : String(v);
    if (ch.unit === "hex") return "0x" + Math.round(v).toString(16).toUpperCase().padStart(2, "0") + " (" + Math.round(v) + ")";
    if (v === Math.round(v)) return String(v);
    var a = Math.abs(v), dec = a >= 100 ? 1 : a >= 1 ? 2 : 3;
    return (+v.toFixed(dec)).toString();
  }

  /** Cursor (follows the pointer) and marker (click) lines. */
  function drawLines(ctx, h, isAxis) {
    [[markerT, css.marker], [cursorT, css.cursor]].forEach(function (p) {
      if (p[0] === null) return;
      var x = Math.round(xOf(p[0])) + 0.5;
      if (x < LABEL_W || x > axis.clientWidth - RIGHT) return;
      ctx.strokeStyle = p[1];
      ctx.lineWidth = 1;
      ctx.setLineDash(p[1] === css.marker ? [4, 3] : []);
      ctx.beginPath(); ctx.moveTo(x, isAxis ? EV_H : 0); ctx.lineTo(x, h); ctx.stroke();
      ctx.setLineDash([]);
    });
  }

  function readout() {
    var parts = [];
    var at = cursorT !== null ? cursorT : markerT;
    if (at !== null) {
      parts.push("t " + (at).toFixed(3) + " s" + (rec.wallAt(at) ? " · " + rec.wallAt(at) : ""));
      if (markerT !== null && cursorT !== null) parts.push("Δ " + (cursorT - markerT).toFixed(3) + " s from marker");
    }
    parts.push("view " + fmtT(view.x1 - view.x0, (view.x1 - view.x0) / 100) + " wide");
    $("readout").textContent = parts.join("   ·   ");
  }

  // ---- interaction -------------------------------------------------------------------
  function localX(e, el) { return e.clientX - el.getBoundingClientRect().left; }
  function inPlot(x) { return x >= LABEL_W && x <= axis.clientWidth - RIGHT; }

  function onDown(e) {
    if (!rec || e.button !== 0) return;
    var el = e.currentTarget, x = localX(e, el);
    drag = { el: el, startX: x, x0: view.x0, x1: view.x1, box: e.shiftKey, bx0: x, bx1: x, moved: false, y: e.clientY };
    el.classList.toggle("dragging", !e.shiftKey);
    e.preventDefault();
  }

  function onMove(e) {
    if (!rec) return;
    var x = localX(e, axis);
    if (drag) {
      var dx = x - drag.startX;
      if (Math.abs(dx) > 3) drag.moved = true;
      if (drag.box) drag.bx1 = Math.max(LABEL_W, Math.min(axis.clientWidth - RIGHT, x));
      else {
        var dt = dx / plotW() * (drag.x1 - drag.x0);
        view.x0 = drag.x0 - dt; view.x1 = drag.x1 - dt; clampView();
      }
    }
    var overPlot = e.target === axis || e.target === lanes;
    cursorT = overPlot && inPlot(x) ? tOf(x) : null;
    // event tooltip on the axis strip
    hoverEvent = null;
    if (e.target === axis && !drag) {
      var y = e.clientY - axis.getBoundingClientRect().top;
      if (y < EV_H + 2) {
        var best = 6;
        rec.events.forEach(function (ev) { var d = Math.abs(xOf(ev.t) - x); if (d < best) { best = d; hoverEvent = ev; } });
      }
    }
    if (hoverEvent) showTip(e, fmtT(hoverEvent.t, 0.001) + "  " + hoverEvent.kind + "\n" + hoverEvent.text);
    else if (e.target === lanes && localX(e, lanes) < LABEL_W && !drag) laneTip(e);
    else tip.hidden = true;
    schedule();
  }

  function laneTip(e) {
    var y = e.clientY - lanes.getBoundingClientRect().top, i = Math.floor(y / laneH);
    var ch = selected[i] && channel(selected[i]);
    if (!ch) { tip.hidden = true; return; }
    showTip(e, [ch.name + (ch.unit ? " [" + ch.unit + "]" : ""), ch.note, ch.source,
      ch.count.toLocaleString() + " samples · range " + fmtValue(ch.min, ch) + " … " + fmtValue(ch.max, ch)].filter(Boolean).join("\n"));
  }

  function showTip(e, text) {
    tip.textContent = text;
    tip.hidden = false;
    var x = e.clientX + 14, y = e.clientY + 14;
    if (x + tip.offsetWidth > innerWidth - 8) x = e.clientX - tip.offsetWidth - 14;
    if (y + tip.offsetHeight > innerHeight - 8) y = e.clientY - tip.offsetHeight - 14;
    tip.style.left = x + "px"; tip.style.top = y + "px";
  }

  function onUp(e) {
    if (!drag) return;
    var d = drag;
    drag = null;
    d.el.classList.remove("dragging");
    if (d.box && Math.abs(d.bx1 - d.bx0) > 5) {
      var a = tOf(Math.min(d.bx0, d.bx1)), b = tOf(Math.max(d.bx0, d.bx1));
      view = { x0: a, x1: b };
      clampView();
    } else if (!d.moved) click(e, d);
    schedule();
  }

  function click(e, d) {
    var x = d.startX;
    if (d.el === lanes && x < LABEL_W) {        // ✕ in a lane label removes the graph
      var y = d.y - lanes.getBoundingClientRect().top, i = Math.floor(y / laneH), yin = y - i * laneH;
      if (x > LABEL_W - 92 && x < LABEL_W - 66 && yin < 30 && selected[i]) toggle(selected[i]);
      return;
    }
    if (!inPlot(x)) return;
    var t = tOf(x);
    markerT = markerT !== null && Math.abs(xOf(markerT) - x) < 5 ? null : t;
  }

  function onWheel(e) {
    if (!rec || e.altKey) return;     // Alt+wheel scrolls the graph list
    e.preventDefault();
    var scale = e.deltaMode === 1 ? 16 : e.deltaMode === 2 ? 400 : 1;
    var dx = e.deltaX * scale, dy = e.deltaY * scale;
    var span = view.x1 - view.x0;
    if (e.shiftKey || Math.abs(dx) > Math.abs(dy)) pan((e.shiftKey ? dy || dx : dx) / plotW() * span);
    else {
      var x = localX(e, axis);
      zoom(Math.exp(dy * 0.0015), inPlot(x) ? tOf(x) : (view.x0 + view.x1) / 2);
    }
  }

  function onKey(e) {
    if (!rec || e.target.tagName === "INPUT" || e.target.tagName === "SELECT") return;
    var span = view.x1 - view.x0, mid = cursorT !== null ? cursorT : (view.x0 + view.x1) / 2;
    switch (e.key) {
      case "ArrowLeft": pan(-span * 0.2); break;
      case "ArrowRight": pan(span * 0.2); break;
      case "ArrowUp": case "+": case "=": zoom(0.7, mid); break;
      case "ArrowDown": case "-": zoom(1 / 0.7, mid); break;
      case "f": case "F": case "Home": fit(); break;
      case "Escape": markerT = null; schedule(); break;
      case "y": case "Y": setAutoY(!autoY); break;
      default: return;
    }
    e.preventDefault();
  }

  function duration(s) {
    s = Math.max(0, Math.round(s));
    var h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60, sec = s % 60;
    return (h ? h + " h " : "") + (h || m ? m + " min " : "") + sec + " s";
  }

  function esc(s) { return s.replace(/[&<>"]/g, function (c) { return { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]; }); }

  // ---- wiring --------------------------------------------------------------------------
  $("open").onclick = function () { $("file").click(); };
  $("file").onchange = function () {
    var list = Array.prototype.slice.call(this.files);   // copy before the reset below empties it
    this.value = "";                                     // so picking the same files again still fires
    if (list.length) open(list);
  };
  $("pick").onchange = function () { load(this.value); };
  $("autoY").checked = autoY;
  $("autoY").onchange = function () { setAutoY(this.checked); };
  $("clear").onclick = function () { selected = []; slots = {}; save(); buildList(); schedule(); };
  $("filter").oninput = buildList;
  [axis, lanes].forEach(function (el) {
    el.addEventListener("mousedown", onDown);
    el.addEventListener("wheel", onWheel, { passive: false });
    el.addEventListener("dblclick", function () { if (rec) fit(); });
    el.addEventListener("mouseleave", function () { if (!drag) { cursorT = null; hoverEvent = null; tip.hidden = true; schedule(); } });
  });
  window.addEventListener("mousemove", onMove);
  window.addEventListener("mouseup", onUp);
  window.addEventListener("keydown", onKey);
  window.addEventListener("resize", schedule);
  if (window.ResizeObserver) new ResizeObserver(schedule).observe(wrap);
  if (window.matchMedia) matchMedia("(prefers-color-scheme: dark)").addEventListener("change", schedule);
  document.addEventListener("dragover", function (e) { e.preventDefault(); document.body.classList.add("dragover"); });
  document.addEventListener("dragleave", function (e) { if (!e.relatedTarget) document.body.classList.remove("dragover"); });
  document.addEventListener("drop", function (e) {
    e.preventDefault();
    document.body.classList.remove("dragover");
    if (e.dataTransfer.files.length) open(e.dataTransfer.files);
  });

  // For tests and the headless screenshot: window.VfrViewer.openTexts({name: text}).
  window.VfrViewer = {
    openTexts: function (texts, base, viewRange, cursor, marker) {
      files = texts;
      var bases = VfrCore.recordingBases(files);
      load(base || bases[bases.length - 1]);
      if (viewRange) { view = { x0: viewRange[0], x1: viewRange[1] }; }
      if (cursor !== undefined) cursorT = cursor;
      if (marker !== undefined) markerT = marker;
      draw();
    },
    select: function (names) { selected = []; slots = {}; names.forEach(select); buildList(); draw(); },
    state: function () { return { view: view, selected: selected.slice(), rec: rec, autoY: autoY }; },
    setAutoY: setAutoY,
  };
  schedule();
})();
