# AGENTS.md: VFR1200F K-line logger

Instructions for coding agents and contributors. If the folder `private/` exists, read `private/README.md` too.

## Layout

| Path | What |
| --- | --- |
| `vfrlog/`, `gui.py`, `log2csv.py`, `echo_test.py` | PC logger (Windows, Python, FTDI D2XX, Tkinter). |
| `android/core/` | Kotlin port of `vfrlog/`. Pure JVM, no Android imports. |
| `android/app/` | Android app: USB transport, service, UI. |
| `viewer/` | Log viewer (plain JS, no libraries), see `viewer/README.md`. |
| `tests/` | Python tests, `make_vectors.py` and the shared `vectors.json`. |
| `BOUNDARIES.md` | The only requests that may be sent to the ECU. |
| `VARS.md` | The `.vfrvars` file format for custom RAM variables. |
| `GLOSSARY.md` | The names used for the parts of the program. |
| `CHANGELOG.md` | What changed, for users. |
| `vfrlog.spec`, `.github/workflows/` | Windows `.exe` recipe; tests and builds on each push, release on a version tag. |

## Rules

1. **Read-only ECU access.** Send only what `BOUNDARIES.md` lists. Never add a write, flash, erase, clear-codes or unlock path, or another `0x27` selector. Keep the range check before sending in both `kwp.py` and `Kwp.kt`. UI input and `.vfrvars` files never build frames; a file only names addresses, checked on loading and again before sending.
2. **Problems must be traceable from the diagnostic log:** raw TX/RX hex, timings and the stage that failed. It is off by default. A problem the user must act on also goes to the error list.
3. **Changes must work against the simulator** (`vfrlog/sim.py`, `SimTransport.kt`).
4. **Dependencies:** Python `ftd2xx` only, PyInstaller only to build the `.exe`; Android usb-serial-for-android and AndroidX/Compose. Ask before adding another. A bundled library needs its licence in `android/app/src/main/assets/licenses.txt` or `vfrlog.spec`.
5. **FTDI's D2XX library or driver is never included**, in the repository or a download. The PC logger must start without it (`transport.driver_problem`).
6. **Android files:** sharing several files goes through `ShareFiles.forSharing` (one zip). Every kind of file the app accumulates has a delete action with a confirmation, which never deletes a file still being written.
7. **No personal data:** no cable serials, local paths, positions or recordings. Tests use only `tests/example.vfrvars`.
8. **Changelog:** add a line to `CHANGELOG.md` if users notice the change.

## Keep Python and Kotlin the same

A change on one side is also made on the other.

| Python | Kotlin / other | Checked by |
| --- | --- | --- |
| `tables.py` | `Tables.kt` | `VectorsTest` |
| `ramvars.py` | `RamVars.kt` | `VectorsTest` |
| `varfile.py` (rules and messages), `tests/example.vfrvars` | `VarFile.kt`, `VARS.md` | `VectorsTest.varFile` / `badVarFiles` |
| `pollconfig.py` (job defaults, line budget) | `PollConfig.kt` | `VectorsTest.polling` |
| `layout.py` (columns, which update fills them) | `RecordingLayout.kt` | `VectorsTest.recording` / `recordingGps`, `RecorderTest` |
| `kwp.py` (framing, checksum, allowed requests) | `Kwp.kt` | `KwpTest`, `VectorsTest.frames` |
| `recorder.py` (file names, columns, number and time format, CSV dialect) | `Recorder.kt` | `RecorderTest`, `VectorsTest.recording` / `recordingGps`: identical files apart from the wall-clock column |
| the recording format | `viewer/core.js` | `viewer/tests/test.html` |
| `session.py` (connect, wake, identity, reconnect), `clock.py` | `Session.kt`, `Clock.kt` | the same scenarios in `test_run.SessionFaults` and `SessionTest` |
| `logrun.py` (rules joining session, recording and live values) | `LoggingRun.kt` | the same scenarios in `test_run.Run` and `LoggingRunTest` |
| `sim.py` | `SimTransport.kt` | both suites |
| log line texts that `log2csv.py` parses, and the line prefix | Kotlin log calls, `RunLog.kt` | by hand: run `log2csv.py` on a phone log |

In Kotlin, format values for a CSV or the UI with `Fmt` (Python `%` semantics), never with `String.format` or `toString()`.

After changing tables, RAM variables, the variable file rules, the poll selection, the layout or the recorder: run `tests\make_vectors.py`, then `viewer\tests\make_fixture.py`, then all the tests.

The user interfaces (`gui.py`, `android/app`) only show a run's state and pass on button presses. A rule about connecting, recording or polling goes into the modules above.

## Test and build

From the repository folder, in PowerShell:

```powershell
.\.venv\Scripts\python -m unittest discover -s tests -v       # Python
.\.venv\Scripts\python gui.py --selftest                      # 4 s against the simulator, exit code 0 = data came in
```

From `android\`, with `JAVA_HOME` set to a JDK such as Android Studio's `jbr` folder:

```powershell
.\gradlew :core:test                # no phone needed
.\gradlew :app:lintDebug :app:assembleDebug
```

Viewer: open `viewer\tests\test.html`; it shows `PASS n checks`.

Windows `.exe`: `python -m pip install -r requirements-build.txt`, then `python -m PyInstaller --noconfirm vfrlog.spec`. The result is `dist\vfr-logger`; `vfr-logger.exe --selftest` writes its result to `logs\` beside it.

Run every suite that a change touches, and give the results in the pull request. Say so if something was not run.
