# VFR1200F K-line logger

Reads live data from the engine ECU of a Honda VFR1200F over the diagnostic K-line, shows it and records it.

- **Android app:** live values, a dash screen and recording with the screen off, with GPS columns.
- **PC logger** (Windows, Python): live values, recording and raw-data tools.
- **Log viewer:** graphs any recording in the browser, offline.

The loggers **only read**. They do not flash, write or clear fault codes. [BOUNDARIES.md](BOUNDARIES.md) lists every request they send.

## Screenshots

All taken with the simulator, so the values are made up.

**Android app:** live values, the dash screen for the handlebar, and the choice of what to read.

<p>
<img src="docs/screenshots/android-live.png" alt="Android app: live values from the ECU" width="260">
<img src="docs/screenshots/android-dash.png" alt="Android app: dash screen with gear, speed and rpm" width="260">
<img src="docs/screenshots/android-polling.png" alt="Android app: tables and RAM variables to poll" width="260">
</p>

**PC logger:** every field of each table with its raw value, plus RAM variables.

<img src="docs/screenshots/pc-logger.png" alt="PC logger: live table values and RAM variable selection" width="800">

**Log viewer:** a recording as graphs on one time axis.

<img src="docs/screenshots/log-viewer.png" alt="Log viewer: rpm, speed and other channels graphed over time" width="800">

## Before you use it

- It is developed and tested on one bike: a VFR1200F whose ECU identity starts with `01 01 19 01 01`. On another ECU version the values may be wrong. The logger shows whether the identity matches.
- Some values are not confirmed. Their notes say so.
- Do not operate it while riding.
- It comes without any warranty; see the licence. This project is not connected to Honda.

## What you need

- A KKL K-line cable with an FTDI FT232R chip and a real K-line transceiver. Never connect bare TTL serial pins to the bike.
- For the phone: Android 14 or later, and a USB-C OTG adapter for the cable.
- For the PC: Windows and, to use a cable, the [FTDI D2XX driver](https://ftdichip.com/drivers/d2xx-drivers/).

No cable yet? Both loggers have a simulator: choose **Sim** on the phone or **SIM** in the PC logger's adapter list.

## Downloads

The [releases page](https://github.com/jvrdesign/vfr-logger/releases) has the Android app (`.apk`), the PC logger for Windows (`-windows.zip`) and the log viewer.

- **Windows:** unpack the whole zip and start `vfr-logger.exe`. It needs no Python. The program is not code-signed, so Windows may warn about it.
- **Android:** open the `.apk` on the phone and allow the installation.

## PC logger from source

```powershell
py -3.12 -m venv .venv
.\.venv\Scripts\python -m pip install -r requirements.txt
.\.venv\Scripts\python gui.py
```

Choose the cable, then **Connect** and **Record**. Recordings go to `logs\`.

`echo_test.py` checks the cable without the bike.

## Android app

To build it yourself, build and install it with Android Studio (open the `android` folder), or run `gradlew :app:assembleDebug` there.

Recordings leave the phone with **Share**, as one `.zip` that the viewer opens directly.

## Log viewer

Open `viewer/index.html` in Edge or Chrome and drop a recording on it. See [viewer/README.md](viewer/README.md).

## Modified ECUs

If your ECU runs a modified image, you can read its own variables by describing them in a `.vfrvars` file. See [VARS.md](VARS.md).

## Reporting a problem

Turn on the diagnostic log, repeat the problem and attach the log:

- **Phone:** ⋮ → **Diagnostic log**, before connecting. Then ⋮ → **Share run log**.
- **PC:** tick **Diagnostic log** in the window. The file is in `logs\`.

The log holds every byte exchanged with the ECU. Phone recordings can contain your GPS position, so check what you attach.

## Contributing

Read [AGENTS.md](AGENTS.md) first: it has the rules, the parts that must stay the same in Python and Kotlin, and how to run the tests.

## Licence

[MIT](LICENSE).

**Exception: FTDI's D2XX driver.** The PC logger talks to the cable through FTDI's D2XX library, using the Python package `ftd2xx` (MIT). The D2XX library itself is FTDI's property under FTDI's own licence. It is not part of this project, not covered by its licence and not included here: it comes with the FTDI driver you install.

The Android app does not use D2XX. It uses usb-serial-for-android (MIT), AndroidX and the Kotlin libraries (Apache 2.0). The licence texts are in [licenses.txt](android/app/src/main/assets/licenses.txt), which is also inside the app. A built Windows program has the licences of what it contains in `_internal\licenses`.
