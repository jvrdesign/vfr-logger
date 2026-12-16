"""Where this copy of the logger runs, and what differs in a development checkout.

ROOT holds logs/ and custom.vfrvars: the checkout, or the folder of the .exe.

The folder private/ (git-ignored) marks a development checkout. With it, the
diagnostic log files are on by default and private/settings.json is read:
  {"serial": "<FTDI serial of the K-line cable>"}
"""
import json
import logging
import os
import sys

FROZEN = getattr(sys, "frozen", False)      # running as the released .exe (vfrlog.spec)
ROOT = os.path.dirname(os.path.abspath(sys.executable) if FROZEN else os.path.dirname(os.path.abspath(__file__)))
PRIVATE = os.path.join(ROOT, "private")


def is_development():
    return os.path.isdir(PRIVATE)


def version():
    """The released version, or "source". vfrlog.spec puts version.txt in the .exe."""
    if not FROZEN:
        return "source"
    try:
        with open(os.path.join(sys._MEIPASS, "version.txt"), encoding="utf-8") as f:
            return f.read().strip()
    except OSError:
        return "unknown"


def cable_serial():
    """Serial of the preferred cable, or None."""
    path = os.path.join(PRIVATE, "settings.json")
    try:
        with open(path, encoding="utf-8") as f:
            v = json.load(f).get("serial")
        return v if isinstance(v, str) and v else None
    except FileNotFoundError:
        return None
    except (OSError, ValueError, AttributeError) as e:
        logging.getLogger("local").error("%s not used: %s", path, e)
        return None


def pick_cable(serials, preferred=None):
    """The preferred serial if attached, else the only FTDI device. None when it
    is a guess: other FT232R devices must not get the wake pulse."""
    if preferred in serials:
        return preferred
    return serials[0] if len(serials) == 1 else None
