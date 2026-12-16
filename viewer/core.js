/*
 * VFR log viewer: file reading and data model (no DOM drawing here).
 *
 * Reads a recording set written by vfrlog/recorder.py or the Android app
 * (android/core Recorder.kt): <base>.csv, <base>.units.csv, <base>.raw.csv,
 * either as loose files or inside the phone's share .zip.
 *
 * Plain browser JavaScript, no libraries, so index.html opens straight from
 * disk (file://). Exposes one global: VfrCore.
 */
"use strict";

var VfrCore = (function () {
  // ---- CSV -----------------------------------------------------------------
  /** Python csv module dialect: ',' separator, '"' quoting with doubled quotes, CRLF or LF. */
  function parseCsv(text) {
    var rows = [], row = [], cell = "", i = 0, n = text.length, q = false;
    while (i < n) {
      var c = text.charCodeAt(i);
      if (q) {
        if (c === 34) {
          if (text.charCodeAt(i + 1) === 34) { cell += '"'; i += 2; continue; }
          q = false; i++; continue;
        }
        cell += text[i]; i++; continue;
      }
      if (c === 34) { q = true; i++; continue; }
      if (c === 44) { row.push(cell); cell = ""; i++; continue; }
      if (c === 13 || c === 10) {
        row.push(cell); rows.push(row); row = []; cell = "";
        if (c === 13 && text.charCodeAt(i + 1) === 10) i++;
        i++; continue;
      }
      cell += text[i]; i++;
    }
    if (cell !== "" || row.length) { row.push(cell); rows.push(row); }
    return rows;
  }

  // ---- ZIP (the phone's share file) ----------------------------------------
  /** {name: text} of every entry; stored and deflated entries (all the app writes). */
  async function unzip(buffer) {
    var dv = new DataView(buffer), bytes = new Uint8Array(buffer), eocd = -1;
    for (var p = bytes.length - 22; p >= Math.max(0, bytes.length - 65557); p--) {
      if (dv.getUint32(p, true) === 0x06054b50) { eocd = p; break; }
    }
    if (eocd < 0) throw new Error("not a zip file (no end-of-directory record)");
    var count = dv.getUint16(eocd + 10, true), pos = dv.getUint32(eocd + 16, true);
    var dec = new TextDecoder("utf-8"), out = {};
    for (var k = 0; k < count; k++) {
      if (dv.getUint32(pos, true) !== 0x02014b50) throw new Error("bad zip central directory");
      var method = dv.getUint16(pos + 10, true), csize = dv.getUint32(pos + 20, true);
      var nlen = dv.getUint16(pos + 28, true), xlen = dv.getUint16(pos + 30, true), clen = dv.getUint16(pos + 32, true);
      var local = dv.getUint32(pos + 42, true);
      var name = dec.decode(bytes.subarray(pos + 46, pos + 46 + nlen));
      pos += 46 + nlen + xlen + clen;
      var start = local + 30 + dv.getUint16(local + 26, true) + dv.getUint16(local + 28, true);
      var data = bytes.subarray(start, start + csize);
      if (method === 0) {
        out[name] = dec.decode(data);
      } else if (method === 8) {
        var stream = new Blob([data]).stream().pipeThrough(new DecompressionStream("deflate-raw"));
        out[name] = await new Response(stream).text();
      } else {
        throw new Error(name + ": unsupported zip method " + method);
      }
    }
    return out;
  }

  /** Files (File objects) -> {basename: text}; zips are opened. */
  async function readFiles(fileList) {
    // Copy first: an <input type=file>'s FileList is live and empties when the input is
    // reset, which would drop every file after the first await.
    var files = Array.prototype.slice.call(fileList);
    var texts = {};
    for (var i = 0; i < files.length; i++) {
      var f = files[i];
      if (/\.zip$/i.test(f.name)) {
        var inner = await unzip(await f.arrayBuffer());
        for (var name in inner) texts[name.split("/").pop()] = inner[name];
      } else {
        texts[f.name] = await f.text();
      }
    }
    return texts;
  }

  /** Recording base names in a file map: every <base>.csv that is not .units/.raw. */
  function recordingBases(texts) {
    return Object.keys(texts)
      .filter(function (n) { return /\.csv$/i.test(n) && !/\.(units|raw)\.csv$/i.test(n); })
      .map(function (n) { return n.replace(/\.csv$/i, ""); })
      .sort();
  }

  // ---- data model -----------------------------------------------------------
  var GROUPS = { "16": "Engine · 0x16", "21": "Lambda · 0x21", "D0": "Auxiliary · 0xD0", "D1": "Switches · 0xD1" };

  /**
   * The `src` value of the data rows that update a column, for recordings whose
   * .units.csv does not state it (made before it had a src column, or file missing):
   * "16.rpm" -> "16", "ram.speed" -> "ram.speed", "gps.lat" -> "gps". Two RAM groups
   * sharing a name both had src "ram.speed" then, so "ram.Group.speed" -> "ram.speed".
   */
  function srcOf(col) {
    if (col.indexOf("ram.") === 0) {
      var parts = col.split(".");
      return parts.length > 2 ? "ram." + parts.slice(2).join(".") : col;
    }
    if (col.indexOf("gps.") === 0) return "gps";
    return col.split(".")[0];
  }

  function groupOf(col) {
    if (col.indexOf("ram.") === 0) return "RAM";
    if (col.indexOf("gps.") === 0) return "GPS · phone";
    var g = col.split(".")[0];
    return GROUPS[g] || "Table 0x" + g;
  }

  function wallSeconds(s) {      // "HH:MM:SS.mmm" -> seconds of day, NaN if absent
    var m = /^(\d\d):(\d\d):(\d\d)(?:\.(\d+))?$/.exec(s || "");
    if (!m) return NaN;
    return +m[1] * 3600 + +m[2] * 60 + +m[3] + (m[4] ? +("0." + m[4]) : 0);
  }

  function median(a) {
    if (!a.length) return 0;
    var s = a.slice().sort(function (x, y) { return x - y; });
    return s[s.length >> 1];
  }

  /**
   * One recording -> {name, channels, t0, t1, events, sources, wallAt(t)}.
   * A channel holds only the samples of rows whose src updated it (the CSV is
   * sample-and-hold, so other rows only repeat the value). Empty cells are NaN
   * (e.g. gear "between gears") and break the line.
   */
  function buildRecording(name, dataText, unitsText, rawText) {
    var meta = {};
    if (unitsText) {
      var u = parseCsv(unitsText);
      for (var i = 1; i < u.length; i++) {
        if (u[i].length >= 3) meta[u[i][0]] = { unit: u[i][1] || "", source: u[i][2] || "", note: u[i][3] || "", src: u[i][4] || "" };
      }
    }
    var nl = dataText.indexOf("\n");
    var header = dataText.slice(0, nl < 0 ? dataText.length : nl).replace(/\r$/, "").split(",");
    if (header[0] !== "t" || header[1] !== "time" || header[2] !== "src") {
      throw new Error(name + ".csv: not a recording (header must start t,time,src)");
    }
    var cols = header.slice(3);
    var groups = {};               // src -> {times: [], cols: [index], vals: [[]]}
    cols.forEach(function (c, ci) {
      var s = (meta[c] && meta[c].src) || srcOf(c);
      var g = groups[s] || (groups[s] = { src: s, times: [], cols: [], vals: [] });
      g.cols.push(ci);
      g.vals.push([]);
    });

    var lines = dataText.split("\n"), wall0 = NaN, tWall0 = NaN, rows = 0;
    for (var li = 1; li < lines.length; li++) {
      var line = lines[li];
      if (line.charCodeAt(line.length - 1) === 13) line = line.slice(0, -1);
      if (!line) continue;
      var cells = line.indexOf('"') >= 0 ? parseCsv(line)[0] : line.split(",");
      var g2 = groups[cells[2]];
      if (!g2) continue;
      var t = +cells[0];
      if (isNaN(wall0)) { wall0 = wallSeconds(cells[1]); tWall0 = t; }
      g2.times.push(t);
      for (var k = 0; k < g2.cols.length; k++) {
        var v = cells[3 + g2.cols[k]];
        g2.vals[k].push(v === "" || v === undefined ? NaN : +v);
      }
      rows++;
    }

    var t0 = Infinity, t1 = -Infinity, channels = [], sources = [];
    Object.keys(groups).forEach(function (s) {
      var g = groups[s];
      var times = Float64Array.from(g.times);
      var dts = [];
      for (var i = 1; i < times.length; i++) dts.push(times[i] - times[i - 1]);
      // A pause longer than this is drawn as a gap (disconnect, wake, recorder stopped).
      var gap = Math.max(1.0, 8 * median(dts));
      if (times.length) { t0 = Math.min(t0, times[0]); t1 = Math.max(t1, times[times.length - 1]); }
      sources.push({ src: s, count: times.length, gap: gap });
      g.cols.forEach(function (ci, k) {
        var values = Float32Array.from(g.vals[k]);
        var lo = Infinity, hi = -Infinity, ints = true, n = 0;
        for (var j = 0; j < values.length; j++) {
          var v = values[j];
          if (v !== v) continue;
          n++;
          if (v < lo) lo = v;
          if (v > hi) hi = v;
          if (ints && v !== Math.round(v)) ints = false;
        }
        var col = cols[ci], m = meta[col] || { unit: "", source: "", note: "" };
        channels.push({
          name: col, unit: m.unit, source: m.source, note: m.note,
          group: groupOf(col), src: s, index: ci,
          times: times, values: values, count: n, gap: gap,
          min: n ? lo : 0, max: n ? hi : 0,
          // On/off bits, gear, selectors: keep the whole-recording y range so steps stay comparable.
          discrete: n > 0 && ints && hi - lo <= 16,
        });
      });
    });
    channels.sort(function (a, b) { return a.index - b.index; });
    if (t0 === Infinity) { t0 = 0; t1 = 1; }

    var events = [];
    if (rawText) {
      var raw = parseCsv(rawText);
      for (var r = 1; r < raw.length; r++) {
        var kind = raw[r][2];
        if (kind === "status" || kind === "error") events.push({ t: +raw[r][0], kind: kind, text: raw[r][5] || "" });
      }
    }
    sources.forEach(function (s) { s.rate = s.count / Math.max(1e-9, t1 - t0); });
    return {
      name: name, channels: channels, t0: t0, t1: t1, rows: rows, events: events, sources: sources,
      /** Wall-clock text for t, from the first row's time column. */
      wallAt: function (t) {
        if (isNaN(wall0)) return "";
        var s = ((wall0 + (t - tWall0)) % 86400 + 86400) % 86400;
        var h = Math.floor(s / 3600), mi = Math.floor(s / 60) % 60, se = s % 60;
        return pad(h) + ":" + pad(mi) + ":" + (se < 10 ? "0" : "") + se.toFixed(3);
      },
    };
  }

  function pad(n) { return (n < 10 ? "0" : "") + n; }

  /** Index of the last sample at or before t, -1 if none. */
  function indexAt(times, t) {
    var lo = 0, hi = times.length - 1, ans = -1;
    while (lo <= hi) {
      var mid = (lo + hi) >> 1;
      if (times[mid] <= t) { ans = mid; lo = mid + 1; } else hi = mid - 1;
    }
    return ans;
  }

  /** Sample-and-hold value at t; NaN before the first sample or inside a gap. */
  function valueAt(ch, t) {
    var i = indexAt(ch.times, t);
    if (i < 0) return NaN;
    if (i === ch.times.length - 1 ? t - ch.times[i] > ch.gap : ch.times[i + 1] - ch.times[i] > ch.gap && t - ch.times[i] > ch.gap) return NaN;
    return ch.values[i];
  }

  /** y range [lo, hi] of a graph lane, padded 10 %. Whole recording for on/off and small integer channels, and
   *  for every channel when auto-scale is off; else the samples i0..i1 (the visible time). */
  function yRange(ch, i0, i1, auto) {
    var V = ch.values, lo = Infinity, hi = -Infinity;
    if (ch.discrete || !auto) { lo = ch.min; hi = ch.max; }
    else for (var i = i0; i <= i1; i++) { var v = V[i]; if (v === v) { if (v < lo) lo = v; if (v > hi) hi = v; } }
    if (!(lo <= hi)) { lo = ch.min; hi = ch.max; }
    if (hi - lo < 1e-9) { lo -= ch.discrete ? 0.5 : Math.max(1, Math.abs(lo) * 0.05); hi += ch.discrete ? 0.5 : Math.max(1, Math.abs(hi) * 0.05); }
    var pad = (hi - lo) * 0.1;
    return [lo - pad, hi + pad];
  }

  return {
    parseCsv: parseCsv, unzip: unzip, readFiles: readFiles, recordingBases: recordingBases,
    buildRecording: buildRecording, srcOf: srcOf, groupOf: groupOf, indexAt: indexAt, valueAt: valueAt, yRange: yRange,
  };
})();
