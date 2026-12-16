"""Console log, plus one verbose diagnostic log file per run in logs/.

The file is off for normal use and on in a development checkout (local.py);
the GUI has a tick box and echo_test.py always writes it. Every record is
flushed immediately, so a crash or a yanked USB cable loses nothing.
"""
import logging
import os
import platform
import sys
import time

from . import local

LOG_DIR = os.path.join(local.ROOT, "logs")
_file = None        # the open FileHandler


def _formatter():
    return logging.Formatter("%(asctime)s.%(msecs)03d %(levelname)-7s %(threadName)-13s %(name)-9s %(message)s",
                             "%H:%M:%S")


def set_file(on, prefix="vfrlog"):
    """Start a new log file or stop writing one. Returns its path, None when off."""
    global _file
    root = logging.getLogger()
    if _file is not None:
        root.removeHandler(_file)
        _file.close()
        _file = None
    root.setLevel(logging.DEBUG if on else logging.INFO)
    if not on:
        return None
    os.makedirs(LOG_DIR, exist_ok=True)
    path = os.path.join(LOG_DIR, "%s_%s.log" % (prefix, time.strftime("%Y%m%d_%H%M%S")))
    _file = logging.FileHandler(path, encoding="utf-8")
    _file.setLevel(logging.DEBUG)
    _file.setFormatter(_formatter())
    root.addHandler(_file)
    _log_environment(path)
    return path


def setup(prefix="vfrlog", to_file=None):
    """to_file: None = only in a development checkout. Returns the log path or None."""
    if sys.stdout is not None:                  # None in a windowed .exe
        ch = logging.StreamHandler(sys.stdout)
        ch.setLevel(logging.INFO)
        ch.setFormatter(_formatter())
        logging.getLogger().addHandler(ch)

    def excepthook(exc_type, exc, tb):
        logging.getLogger("crash").critical("uncaught exception", exc_info=(exc_type, exc, tb))
    sys.excepthook = excepthook

    return set_file(local.is_development() if to_file is None else to_file, prefix)


def _log_environment(path):
    log = logging.getLogger("env")
    log.info("log file %s", path)
    log.info("vfrlog %s", local.version())
    log.info("python %s on %s", sys.version.replace("\n", " "), platform.platform())
    try:
        import importlib.metadata
        import ftd2xx  # noqa: F401  (import check)
        log.info("ftd2xx module %s", importlib.metadata.version("ftd2xx"))
    except Exception as e:
        log.error("ftd2xx import failed: %s", e)
