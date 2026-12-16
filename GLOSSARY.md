# Glossary

| Term | Meaning | Code |
| --- | --- | --- |
| **Logging run** | Session, recording and live values together, with the rules that join them. Each logger has one; it lives as long as the program. | `logrun.py`, `LoggingRun.kt` |
| **Session** | One connection to the ECU, from Connect to Disconnect, including its reconnects. | `session.py`, `Session.kt` |
| **Adapter** | What carries the bytes: the cable or the simulator. | `transport.py`, `sim.py`, `Transport.kt` |
| **Poll selection** | Which tables and RAM variables are read, and how often. | `pollconfig.py`, `PollConfig.kt` |
| **Variables** | The RAM variables a run can read: stock plus those of one `.vfrvars` file. Never changed, only replaced, and not during a session or recording. | `ramvars.py`, `RamVars.kt` |
| **Recording** | From Record to Stop. One or more file sets. | `recorder.py`, `Recorder.kt` |
| **File set** | `.csv`, `.units.csv` and `.raw.csv` with the same name. The columns are fixed; other columns need a new set. | |
| **Recording layout** | The columns of a file set and the source of each. | `layout.py`, `RecordingLayout.kt` |
| **Source (`src`)** | The update that brought a data row, and so the columns that are new in it. | |
