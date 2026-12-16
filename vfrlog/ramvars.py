"""RAM variables readable with KWP 0x27 (two bytes per request).

STOCK_VARS below are the stock image's variables in display order. EDIT HERE to add a stock variable:
  RamVar(group, name, address, kind, scale, add, unit, fmt, note)
  kind: u8 s8 u16 s16 u32 s32  (big-endian; 32-bit = two reads, high word first)
  value shown = raw * scale + add
Every address must be in 0xFFFF0000..0xFFFFBFFF (checked at import).

Variables of a modified image never go in this file: they come from a .vfrvars
file (varfile.py, VARS.md) through install().

Cost: one 2-byte read is ~17 bytes on the wire, ~22-25 ms. 32-bit variables
take two reads back to back, so a value that changes between them can tear.

Cylinders: 1 and 4 are the front pair, 2 and 3 the rear pair.
"""
from .kwp import RAM_FIRST, RAM_LAST_READ_START

KIND_SIZE = {"u8": 1, "s8": 1, "u16": 2, "s16": 2, "u32": 4, "s32": 4}

IGN = 0.4                   # internal ignition byte -> deg (not confirmed)


class RamVar:
    def __init__(self, group, name, address, kind="u8", scale=1.0, add=0.0, unit="", fmt=None, note=""):
        if kind not in KIND_SIZE:
            raise ValueError("%s: unknown kind %s" % (name, kind))
        self.group = group
        self.name = name
        self.address = address
        self.kind = kind
        self.size = KIND_SIZE[kind]
        self.signed = kind.startswith("s")
        self.scale = scale
        self.add = add
        self.unit = unit
        self.fmt = fmt or ("%.0f" if scale == 1.0 and add == 0.0 else "%.2f")
        self.note = note
        for a, _ in self.read_plan():
            if a < RAM_FIRST or a > RAM_LAST_READ_START:
                raise ValueError("%s: address 0x%08X not readable" % (name, address))

    def key(self):
        return "%s/%s" % (self.group, self.name)

    def read_plan(self):
        """List of (read_start_address, bytes_to_take_from_offset) per 2-byte read."""
        if self.size == 4:
            return [(self.address, 0), (self.address + 2, 0)]
        if self.size == 1 and self.address == 0xFFFFBFFF:      # last RAM byte: only reachable as 2nd byte
            return [(self.address - 1, 1)]
        return [(self.address, 0)]

    def decode(self, chunks):
        """chunks: list of 2-byte replies matching read_plan(). Returns raw int."""
        if self.size == 4:
            b = bytes(chunks[0]) + bytes(chunks[1])
        else:
            start = self.read_plan()[0][1]
            b = bytes(chunks[0])[start:start + self.size]
        raw = 0
        for x in b:
            raw = (raw << 8) | x
        if self.signed and raw >= 1 << (8 * self.size - 1):
            raw -= 1 << (8 * self.size)
        return raw

    def value(self, raw):
        return raw * self.scale + self.add

    def text(self, raw):
        return self.fmt % self.value(raw)


STOCK_VARS = [
    # ---- Fuel map selection (stock) ---------------
    RamVar("Fuel map (stock)", "map_sel_tps", 0xFFFF2046, "u8",
           note="0 = IAP map, 1 = TPS map"),
    RamVar("Fuel map (stock)", "fuel_c1_front", 0xFFFF2048, "u16", note="fuel map output"),
    RamVar("Fuel map (stock)", "fuel_c2_rear", 0xFFFF204A, "u16"),
    RamVar("Fuel map (stock)", "fuel_c3_rear", 0xFFFF204C, "u16"),
    RamVar("Fuel map (stock)", "fuel_c4_front", 0xFFFF204E, "u16"),
    # ---- Ignition (stock) -------------------------------------------------------
    RamVar("Ignition (stock)", "ign_base_map", 0xFFFF2260, "u8", IGN, -10.0, "deg", "%.1f",
           "advance from the map; scale not confirmed"),
    RamVar("Ignition (stock)", "ign_final_c1_front", 0xFFFF22CC, "u8", IGN, -10.0, "deg", "%.1f",
           "final advance per cylinder; scale not confirmed"),
    RamVar("Ignition (stock)", "ign_final_c2_rear", 0xFFFF22CD, "u8", IGN, -10.0, "deg", "%.1f"),
    RamVar("Ignition (stock)", "ign_final_c3_rear", 0xFFFF22CE, "u8", IGN, -10.0, "deg", "%.1f"),
    RamVar("Ignition (stock)", "ign_final_c4_front", 0xFFFF22CF, "u8", IGN, -10.0, "deg", "%.1f"),
    RamVar("Ignition (stock)", "ign_retard_c1_front", 0xFFFF22F8, "u8", note="per-cyl retard from map (raw)"),
    RamVar("Ignition (stock)", "ign_retard_c2_rear", 0xFFFF22F9, "u8"),
    RamVar("Ignition (stock)", "ign_retard_c3_rear", 0xFFFF22FA, "u8"),
    RamVar("Ignition (stock)", "ign_retard_c4_front", 0xFFFF22FB, "u8"),
]

RAM_VARS = []       # stock + custom, in display order; changed in place by install()
BY_KEY = {}
SIM_RAM = {}        # {address: byte}: what the simulator answers for custom variables


def install(custom=None):
    """Use the stock variables plus those of a varfile.VarSet (None = stock only).
    Not while a session or recording is running: they look variables up by key."""
    new = STOCK_VARS + (custom.variables if custom else [])
    by_key = {v.key(): v for v in new}
    if len(by_key) != len(new):
        raise ValueError("duplicate RAM variable names within a group")
    RAM_VARS[:] = new
    BY_KEY.clear()
    BY_KEY.update(by_key)
    SIM_RAM.clear()
    SIM_RAM.update(custom.sim if custom else {})


install()
