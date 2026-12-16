# Changelog

What changed for users, newest first.

## 0.1.2 (2026-12-16)

- Android app: **Exit** in the ⋮ menu ends the recording and the connection and closes the app, so nothing keeps running in the background.
- Both loggers show their version: the Android app at the bottom of the ⋮ menu, the PC logger in the window title.
- Viewer: two custom variables with the same name in different groups no longer show each other's samples. New recordings state in `.units.csv` (new column `src`) which rows update a column; older recordings still open, but keep the mix-up.
- PC logger: when a recording cannot be written any more (disk full), it stops with an error and the live values go on.
- Both loggers: when Apply cannot open the new recording file, the recording ends with an error and the new selection is still used. The phone used to keep showing "recording".
- The phone reports it when a connection does not end after Disconnect.
- Removed `log2csv.py`, which turned a diagnostic log into CSV. Recordings are CSV already.

## 0.1.1 (2026-12-16)

First public version.

- Android app, PC logger and log viewer.
- Custom RAM variables from `.vfrvars` files. On the phone, open the file from any app.
- The diagnostic log is off by default and can be switched on in both loggers.
- The PC logger starts without the FTDI driver, so the simulator can be tried first. It says when the driver is missing.
- The PC logger can be built as a Windows program that needs no Python.
- The PC logger selects the cable by itself when it is the only FTDI device. With several, you choose.
