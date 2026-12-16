"""Custom RAM variables from a .vfrvars file (JSON, see VARS.md).

Lets a rider with a modified ECU image read that image's own variables without
putting them in the source. Port: android/core VarFile.kt. KEEP IN STEP: both
must accept and reject the same files with the same messages (VectorsTest).

A file is taken whole or not at all. It can only name RAM addresses inside the
window kwp.read_ram allows; it cannot define a request. Unknown keys are
errors, so a typo ("scal") is reported instead of silently ignored.
"""
import json
import math
import os
import re

from . import local
from .ramvars import KIND_SIZE, STOCK_VARS, RamVar

MAX_BYTES = 256 * 1024
MAX_VARS = 500
# First one that exists is used. Neither is in the public repository.
PATHS = (os.path.join(local.PRIVATE, "patch.vfrvars"), os.path.join(local.ROOT, "custom.vfrvars"))

# No ; | , = " or . : keys go into CSV columns, log lines and the app's settings.
GROUP = re.compile(r"[A-Za-z0-9][A-Za-z0-9 ()/_+&-]{0,39}")
NAME = re.compile(r"[A-Za-z0-9_]{1,40}")
ADDRESS = re.compile(r"0x[0-9A-Fa-f]{8}")
FMT = re.compile(r"%\.[0-6]f")


class VarFileError(ValueError):
    pass


class VarSet:
    def __init__(self, name, variables, presets, sim):
        self.name = name
        self.variables = variables      # [RamVar]
        self.presets = presets          # [(name, interval_s, [keys])]
        self.sim = sim                  # {address: byte} for the simulator


def _no_constant(text):
    raise ValueError("constant " + text)


def _check_keys(o, where, required, optional):
    if not isinstance(o, dict):
        raise VarFileError("%s: must be an object" % where)
    for k in required:
        if k not in o:
            raise VarFileError("%s: \"%s\" is missing" % (where, k))
    for k in o:
        if k not in required and k not in optional:
            raise VarFileError("%s: unknown key \"%s\"" % (where, k))


def _text(o, key, where, limit, default=""):
    v = o.get(key, default)
    if not isinstance(v, str) or len(v) > limit or any(ord(c) < 32 for c in v):
        raise VarFileError("%s: \"%s\" must be text of at most %d characters on one line" % (where, key, limit))
    return v


def _number(o, key, where, default):
    v = o.get(key, default)
    if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v) or abs(v) > 1e9:
        raise VarFileError("%s: \"%s\" must be a number" % (where, key))
    return float(v)


def _match(o, key, where, pattern, what):
    v = o[key]
    if not isinstance(v, str) or not pattern.fullmatch(v):
        raise VarFileError("%s: \"%s\" must be %s" % (where, key, what))
    return v


def _list(o, key, where):
    v = o.get(key, [])
    if not isinstance(v, list):
        raise VarFileError("%s: \"%s\" must be a list" % (where, key))
    return v


def _variable(o, where, sim):
    _check_keys(o, where, ("group", "name", "address", "kind"), ("scale", "add", "unit", "fmt", "note", "sim"))
    group = _match(o, "group", where, GROUP, "1-40 letters, digits, spaces or ()/_+&-")
    name = _match(o, "name", where, NAME, "1-40 letters, digits or _")
    where = "%s/%s" % (group, name)
    address = int(_match(o, "address", where, ADDRESS, "like \"0xFFFF1234\""), 16)
    kind = o["kind"]
    if not isinstance(kind, str) or kind not in KIND_SIZE:
        raise VarFileError("%s: \"kind\" must be u8, s8, u16, s16, u32 or s32" % where)
    fmt = _match(o, "fmt", where, FMT, "like \"%.1f\"") if "fmt" in o else None
    scale, add = _number(o, "scale", where, 1.0), _number(o, "add", where, 0.0)
    unit, note = _text(o, "unit", where, 12), _text(o, "note", where, 300)
    try:
        v = RamVar(group, name, address, kind, scale, add, unit, fmt, note)
    except ValueError:
        raise VarFileError("%s: address 0x%08X is outside the readable RAM" % (where, address)) from None
    if "sim" in o:
        raw, bits = o["sim"], 8 * v.size
        lo, hi = (-(1 << (bits - 1)), (1 << (bits - 1)) - 1) if v.signed else (0, (1 << bits) - 1)
        if isinstance(raw, bool) or not isinstance(raw, int) or not lo <= raw <= hi:
            raise VarFileError("%s: \"sim\" must be a whole number that fits %s" % (where, kind))
        for i in range(v.size):
            sim[address + i] = (raw >> (8 * (v.size - 1 - i))) & 0xFF
    return v


def parse(data):
    """bytes of a .vfrvars file -> VarSet. Raises VarFileError with a message for the user."""
    if len(data) > MAX_BYTES:
        raise VarFileError("file is too large for a .vfrvars file")
    try:
        root = json.loads(data.decode("utf-8-sig"), parse_constant=_no_constant)
    except (ValueError, RecursionError) as e:
        raise VarFileError("not valid JSON: %s" % e) from None
    if not isinstance(root, dict) or root.get("type") != "vfrvars":
        raise VarFileError("not a .vfrvars file (\"type\" is not \"vfrvars\")")
    version = root.get("version")
    if isinstance(version, bool) or version != 1 or not isinstance(version, int):
        raise VarFileError("unsupported \"version\" (this program reads version 1)")
    _check_keys(root, "file", ("type", "version", "name", "variables"), ("presets",))
    title = _text(root, "name", "file", 60)

    variables, sim = [], {}
    items = _list(root, "variables", "file")
    if len(items) > MAX_VARS:
        raise VarFileError("more than %d variables" % MAX_VARS)
    keys = {v.key() for v in STOCK_VARS}
    # The recorder tells equal names apart by the group's first word: must be unique too.
    short = {(v.group.split()[0], v.name) for v in STOCK_VARS}
    for i, o in enumerate(items):
        v = _variable(o, "variable %d" % (i + 1), sim)
        if v.key() in keys:
            raise VarFileError("%s: defined twice" % v.key())
        if (v.group.split()[0], v.name) in short:
            raise VarFileError("%s: another group starting with \"%s\" has this name" % (v.key(), v.group.split()[0]))
        keys.add(v.key())
        short.add((v.group.split()[0], v.name))
        variables.append(v)

    presets = []
    for i, o in enumerate(_list(root, "presets", "file")):
        where = "preset %d" % (i + 1)
        _check_keys(o, where, ("name", "variables"), ("interval_s",))
        interval = _number(o, "interval_s", where, 0.0)
        if interval < 0:
            raise VarFileError("%s: \"interval_s\" must not be negative" % where)
        chosen = _list(o, "variables", where)
        for k in chosen:
            if not isinstance(k, str) or k not in keys:
                raise VarFileError("%s: unknown variable \"%s\"" % (where, k if isinstance(k, str) else "?"))
        presets.append((_text(o, "name", where, 40), interval, list(chosen)))
    return VarSet(title, variables, presets, sim)


def find():
    """Path of the custom file on this PC, or None."""
    return next((p for p in PATHS if os.path.isfile(p)), None)


def load(path):
    with open(path, "rb") as f:
        return parse(f.read(MAX_BYTES + 1))
