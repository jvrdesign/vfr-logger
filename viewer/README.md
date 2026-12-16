# VFR log viewer

Graphs of a recording, with pan and zoom, one graph per chosen channel. A cursor line runs across all the graphs so they can be read at the same moment.

**Open it:** double-click `index.html` (Edge or Chrome). It needs no install, no server and no internet; the files stay on the PC.

**Load a recording:**
- the phone's share **.zip**, or
- a PC recording from `logs\`: select `rec_….csv` together with its `.units.csv` and `.raw.csv`,
- by **Open…** or by dropping the files onto the page.

If the files hold several recordings, a list appears to pick one.

## Using it

| Do | Result |
| --- | --- |
| Click a channel in the list | Adds or removes its graph (lanes stay in the order you pick them; the choice is remembered) |
| ✕ on a graph | Removes it |
| Wheel | Zoom time around the pointer |
| Drag, or Shift+wheel | Pan |
| Shift+drag | Zoom to that range |
| Move the pointer | Cursor line; every graph shows its value at that moment, the top bar shows t and the wall-clock time |
| Click | Drops a marker; the bar shows Δt between marker and cursor. Click it again or Esc to clear |
| Double-click, F, Home | Show the whole recording |
| ← → / ↑ ↓ | Pan / zoom |
| Alt+wheel | Scroll the graphs when there are too many to fit |
| "Auto-scale Y" box, or Y | Off: every graph keeps the whole recording's range while you zoom in, so a change shows at its true size. Remembered |
| Hover a graph's label | Its note, source, sample count and range |
| Hover a tick in the Events strip | The status or error note (red = error) from `.raw.csv` |

**What the graphs show:**
- Each channel is drawn only from the rows that updated it (`src` column), as steps (sample-and-hold), so a 3 Hz table is not shown as 15 Hz of repeats.
- Pauses longer than max(1 s, 8× the usual interval) break the line; pauses of the busiest table are shaded across all graphs (disconnects, re-wakes).
- Empty cells (gear between gears, a GPS fix without altitude) break the line too.
- Y ranges follow the visible data while "Auto-scale Y to the visible time" is ticked (the default). Untick it (or press Y) to keep each graph at its whole-recording range. On/off bits and other small integer channels always keep the whole-recording range.

## Files

| File | What |
| --- | --- |
| `index.html`, `viewer.css` | Page and styles (dark/light follows Windows) |
| `core.js` | File reading (CSV, zip) and the data model; no drawing |
| `viewer.js` | Drawing and interaction (canvas) |
| `tests/make_fixture.py` | Builds `tests/fixture.js` from `tests/vectors.json` (`recording_gps`), with expectations computed in Python |
| `tests/test.html` | Checks `core.js` against the fixture: zip, CSV quoting, every sample of every column, events, sample-and-hold lookup |

Plain JavaScript without libraries or a build step, so it opens from disk (`file://`) and needs no dependency approval.

## Tests

From `Logger\`:

```powershell
.\.venv\Scripts\python viewer\tests\make_fixture.py      # after tests\vectors.json changed
$edge = "C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"
Start-Process $edge -ArgumentList "--headless=new","--disable-gpu","--user-data-dir=$env:TEMP\vfr-edge","--virtual-time-budget=5000","--dump-dom","file:///$((Resolve-Path viewer\tests\test.html) -replace '\\','/')" -RedirectStandardOutput $env:TEMP\vfr-test.html -Wait -NoNewWindow
Select-String "PASS|FAIL" $env:TEMP\vfr-test.html | Select-Object -First 5
```

Or just open `viewer\tests\test.html` in a browser: it shows `PASS n checks` or the failures.

**Keep in sync:** the viewer reads the recorder's file format (`recorder.py` / `Recorder.kt`): the `t,time,src` header, the `src` column of `.units.csv` (which rows update a column), empty cells, and the `status`/`error` kinds in `.raw.csv`. If that format changes, regenerate the vectors and the fixture and rerun `test.html`.
