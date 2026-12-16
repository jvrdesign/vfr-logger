"""FTDI D2XX transport for a KKL K-line cable (FT232R + Si9241A).

Kotlin/Android port: this class maps 1:1 onto FTDI's D2xx Android library
(com.ftdi.j2xx.FT_Device): setBitMode, setBaudRate, setDataCharacteristics,
setFlowControl, setLatencyTimer, purge, getQueueStatus, read, write.
Keep every other module free of ftd2xx so only this file changes when porting.
"""
import atexit
import ctypes
import logging
import threading
import time

# The package loads FTDI's D2XX DLL on import and fails without it. The DLL comes
# with the FTDI driver, so it can be missing; the simulator must work anyway.
try:
    import ftd2xx
    import ftd2xx.defines as fd
    driver_problem = None
except (ImportError, OSError) as e:
    ftd2xx = fd = None
    driver_problem = ("FTDI D2XX driver not found: install it from https://ftdichip.com/drivers/d2xx-drivers/ "
                      "and restart (%s)" % str(e).strip().split("\n")[0])

log = logging.getLogger("transport")

# Every D2xxTransport that is currently open, so shutdown() can close leftovers
# (e.g. a worker thread that did not finish before the GUI exited).
_open_lock = threading.Lock()
_open = set()
_unloaded = False

BAUD = 10400
BITMODE_RESET = 0x00          # back to normal UART mode
BITMODE_ASYNC_BITBANG = 0x01  # pins follow the bytes written
PIN_TXD = 0x01                # FT232R D0 = TXD
PIN_RXD = 0x02                # FT232R D1 = RXD


class TransportError(Exception):
    pass


def list_devices():
    """Return a list of dicts: index, serial, description. Never raises."""
    out = []
    if driver_problem:
        log.error("%s", driver_problem)
        return out
    with _open_lock:
        if _unloaded:
            log.error("list_devices after D2XX unload")
            return out
        try:
            n = ftd2xx.createDeviceInfoList()
            for i in range(n):
                info = ftd2xx.getDeviceInfoDetail(i)
                out.append({
                    "index": i,
                    "serial": info["serial"].decode("ascii", "replace"),
                    "description": info["description"].decode("ascii", "replace"),
                    "flags": info["flags"],
                })
        except Exception:
            log.exception("listing FTDI devices failed")
    return out


class D2xxTransport:
    def __init__(self, serial_number):
        self.serial_number = serial_number
        self.dev = None

    # ---- lifecycle -------------------------------------------------------
    def open(self):
        if driver_problem:
            raise TransportError(driver_problem)
        log.info("opening FTDI serial=%s", self.serial_number)
        # Held across the check and openEx so shutdown() cannot free the DLL in between.
        with _open_lock:
            if _unloaded:
                raise TransportError("D2XX library already unloaded (program shutting down)")
            try:
                self.dev = ftd2xx.openEx(self.serial_number.encode("ascii"), fd.OPEN_BY_SERIAL_NUMBER)
            except Exception as e:
                raise TransportError(
                    "cannot open FTDI %s (%s). Is it unplugged, or open in another program "
                    "(such as a COM port terminal)?" % (self.serial_number, e))
            _open.add(self)
        try:
            self._configure()
        except Exception as e:
            log.exception("configure after open failed")
            self.close()
            raise TransportError("FTDI %s opened but setup failed: %s" % (self.serial_number, e))

    def _configure(self):
        dev = self.dev
        dev.resetDevice()
        dev.setBitMode(0x00, BITMODE_RESET)
        dev.setBaudRate(BAUD)
        dev.setDataCharacteristics(fd.BITS_8, fd.STOP_BITS_1, fd.PARITY_NONE)
        dev.setFlowControl(fd.FLOW_NONE, 0, 0)
        dev.setLatencyTimer(2)        # default 16 ms would dominate every transaction
        dev.setTimeouts(20, 500)      # ms; our read() loop enforces its own deadline
        dev.purge(fd.PURGE_RX | fd.PURGE_TX)
        try:
            com = dev.getComPortNumber()
        except Exception:
            com = None
        try:
            drv = dev.getDriverVersion()
        except Exception:
            drv = None
        log.info("opened: COM=%s driver=0x%s latency=%sms info=%s", com,
                 "%08X" % drv if drv is not None else "?", dev.getLatencyTimer(), dev.getDeviceInfo())

    def close(self):
        """Leave the chip in UART mode and release the handle (FT_Close).

        Each step is tried on its own, so a failed reset (e.g. cable yanked)
        never skips FT_Close.
        """
        dev = self.dev
        if dev is None:
            return
        self.dev = None
        if not _unloaded:
            try:
                dev.setBitMode(0x00, BITMODE_RESET)
            except Exception as e:
                log.warning("close: bitmode reset failed: %s", e)
            try:
                dev.purge(fd.PURGE_RX | fd.PURGE_TX)
            except Exception as e:
                log.warning("close: purge failed: %s", e)
            try:
                dev.close()
                log.info("closed FTDI serial=%s (FT_Close ok)", self.serial_number)
            except Exception:
                log.exception("close: FT_Close failed for serial=%s", self.serial_number)
        with _open_lock:
            _open.discard(self)

    def is_open(self):
        return self.dev is not None

    # ---- K-line wake -----------------------------------------------------
    def wake(self, low_s=0.070, high_s=0.130):
        """Honda K-line wake: TXD low for low_s, then high, then UART mode.

        Returns measured timings
        (seconds) and the RXD pin level seen during the low phase, which shows
        whether the transceiver is powered and echoing (RXD follows TXD).
        """
        dev = self.dev
        t0 = time.perf_counter()
        dev.setBitMode(PIN_TXD, BITMODE_ASYNC_BITBANG)
        dev.write(b"\x00")
        t_low = time.perf_counter()
        time.sleep(0.005)
        pins_low = dev.getBitMode()
        remaining = low_s - (time.perf_counter() - t_low)
        if remaining > 0:
            time.sleep(remaining)
        dev.write(b"\x01")
        t_high = time.perf_counter()
        time.sleep(0.005)
        pins_high = dev.getBitMode()
        dev.setBitMode(0x00, BITMODE_RESET)
        dev.purge(fd.PURGE_RX | fd.PURGE_TX)
        remaining = high_s - (time.perf_counter() - t_high)
        if remaining > 0:
            time.sleep(remaining)
        t_end = time.perf_counter()
        result = {
            "low_ms": (t_high - t_low) * 1000.0,
            "high_ms": (t_end - t_high) * 1000.0,
            "setup_ms": (t_low - t0) * 1000.0,
            "pins_during_low": pins_low,
            "pins_during_high": pins_high,
            "rxd_low_during_low": (pins_low & PIN_RXD) == 0,
            "rxd_high_during_high": (pins_high & PIN_RXD) != 0,
        }
        result["rxd_followed_txd"] = result["rxd_low_during_low"] and result["rxd_high_during_high"]
        log.info("wake: low=%.1fms high=%.1fms setup=%.1fms pins(low)=0x%02X pins(high)=0x%02X",
                 result["low_ms"], result["high_ms"], result["setup_ms"], pins_low, pins_high)
        return result

    # ---- byte I/O --------------------------------------------------------
    def write(self, data):
        n = self.dev.write(bytes(data))
        if n != len(data):
            raise TransportError("short write %d/%d" % (n, len(data)))

    def read(self, n, timeout_s):
        """Read up to n bytes, returning early once n arrive. May return fewer."""
        dev = self.dev
        buf = bytearray()
        deadline = time.perf_counter() + timeout_s
        while len(buf) < n:
            avail = dev.getQueueStatus()
            if avail > 0:
                buf += dev.read(min(avail, n - len(buf)))
                continue
            if time.perf_counter() >= deadline:
                break
            time.sleep(0.0005)
        return bytes(buf)

    def purge_rx(self):
        """Drop any pending input; returns what was dropped (for logging)."""
        dev = self.dev
        avail = dev.getQueueStatus()
        junk = dev.read(avail) if avail else b""
        dev.purge(fd.PURGE_RX)
        return junk

    def pins(self):
        return self.dev.getBitMode()


# ---- process shutdown ----------------------------------------------------
def _d2xx_library():
    """The ctypes handle ftd2xx loaded at import (ftd2xx64.dll or ftd2xx.dll)."""
    import sys
    mod = sys.modules.get("ftd2xx._ftd2xx")
    libs = getattr(mod, "_libraries", None) or {}
    return libs.get("ftd2xx.dll")


def shutdown():
    """Close any device still open, then unload the D2XX DLL from the process.

    Call once, after the worker thread has finished. Also registered with
    atexit as a fallback. Returns True if the DLL is no longer loaded.

    If a device was still open here, some thread may still be inside a D2XX
    call, so the handles are closed but the DLL is left loaded: freeing code
    another thread is running would crash the process. The log says so.

    Kotlin port: nothing to unload; call FT_Device.close() on every open device
    and D2xxManager has no further cleanup.
    """
    global _unloaded
    if driver_problem:
        return True                 # never loaded
    with _open_lock:
        if _unloaded:
            return True
        leftovers = list(_open)
    if leftovers:
        log.warning("shutdown: %d FTDI device(s) still open (%s); closing them now. "
                    "D2XX DLL stays loaded because another thread may still be using it.",
                    len(leftovers), ", ".join(t.serial_number for t in leftovers))
        for t in leftovers:
            t.close()
        return False

    with _open_lock:
        if _open:
            log.warning("shutdown: a device was opened during shutdown; D2XX DLL stays loaded")
            return False
        lib = _d2xx_library()
        if lib is None:
            log.warning("shutdown: D2XX library handle not found; nothing to unload")
            return False
        _unloaded = True   # from here on, no ftd2xx call is allowed
        name = lib._name
        base = name.replace("/", "\\").split("\\")[-1]
        k32 = ctypes.WinDLL("kernel32", use_last_error=True)
        k32.FreeLibrary.argtypes = [ctypes.c_void_p]
        k32.FreeLibrary.restype = ctypes.c_int
        k32.GetModuleHandleW.argtypes = [ctypes.c_wchar_p]
        k32.GetModuleHandleW.restype = ctypes.c_void_p
        # ctypes loaded it once (refcount 1); loop in case anything in this
        # process loaded it again, but stop at a sane bound.
        frees = 0
        while frees < 8 and k32.GetModuleHandleW(base):
            if not k32.FreeLibrary(lib._handle):
                log.error("shutdown: FreeLibrary(%s) failed, winerror=%d", name, ctypes.get_last_error())
                break
            frees += 1
        still = bool(k32.GetModuleHandleW(base))
        if still:
            log.error("shutdown: %s still loaded after %d FreeLibrary call(s)", name, frees)
        else:
            log.info("shutdown: %s unloaded (%d FreeLibrary call(s))", name, frees)
        return not still


atexit.register(shutdown)
