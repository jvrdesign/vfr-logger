"""Simulated ECU + adapter for tests and for checking the GUI without a bike.
Same method set as D2xxTransport. Behaves like the stock image:
supported tables reply with data, unsupported with an empty reply, echo on."""
import math

from . import kwp
from .clock import SYSTEM
from .transport import TransportError

LINK_TIMEOUT_S = 5.5        # the ECU drops a silent link after this, and only then accepts a wake

# SimTransport.fault: what is broken at the moment.
ECU_OFF = "ecu off"                 # ignition off: adapter fine, no replies, link lost
NO_12V = "no 12 V"                  # K-line side unpowered: RXD stuck low
NOT_FOLLOWING = "not following"     # K-line pulled up but not driven: RXD stuck high
UNPLUGGED = "unplugged"             # no adapter


class SimTransport:
    def __init__(self, ram=None, echo=True, reply_delay_s=0.005, clock=SYSTEM):
        """ram: {address: byte} answered for custom variables (Variables.sim)."""
        self.serial_number = "SIM"
        self.ram = ram or {}
        self.clock = clock
        self.echo = echo
        self.reply_delay_s = reply_delay_s
        self.rx = bytearray()
        self.ready_at = 0.0
        self.opened = False
        self.awake = False
        self.heard = float("-inf")  # time of the last request the ECU took
        self.fault = None
        self.wakes = []            # tests: time of every wake
        self.corrupt_next = 0      # tests: number of replies to corrupt
        self.drop_next = 0         # tests: number of replies to drop
        self.t0 = self.clock.wall()

    def _check_plugged(self):
        if self.fault == UNPLUGGED:
            raise TransportError("simulated adapter is unplugged")

    def open(self):
        self._check_plugged()
        self.opened = True

    def close(self):
        self.opened = False

    def is_open(self):
        return self.opened

    def wake(self, low_s=0.070, high_s=0.130):
        self._check_plugged()
        now = self.clock.mono()
        self.wakes.append(now)
        if self.fault is None and now - self.heard >= LINK_TIMEOUT_S:
            self.awake = True
            self.heard = now
        low, high = {NO_12V: (0xFC, 0xFD), NOT_FOLLOWING: (0xFE, 0xFF)}.get(self.fault, (0xFC, 0xFF))
        low_ok, high_ok = not low & 0x02, bool(high & 0x02)
        return {"low_ms": low_s * 1000, "high_ms": high_s * 1000, "setup_ms": 0.0,
                "pins_during_low": low, "pins_during_high": high, "rxd_low_during_low": low_ok,
                "rxd_high_during_high": high_ok, "rxd_followed_txd": low_ok and high_ok}

    def pins(self):
        return 0xFF

    def purge_rx(self):
        junk = bytes(self.rx)
        self.rx = bytearray()
        return junk

    def write(self, data):
        data = bytes(data)
        self._check_plugged()
        if self.fault in (NO_12V, NOT_FOLLOWING):
            return                              # not even the echo comes back
        if self.echo:
            self.rx += data
        now = self.clock.mono()
        if self.fault == ECU_OFF or now - self.heard > LINK_TIMEOUT_S:
            self.awake = False
        reply = self.respond(data) if self.awake else None
        if reply is None:
            return
        self.heard = now
        if self.drop_next:
            self.drop_next -= 1
            return
        if self.corrupt_next:
            self.corrupt_next -= 1
            reply = reply[:-1] + bytes([(reply[-1] + 1) & 0xFF])
        self.ready_at = self.clock.mono() + self.reply_delay_s
        self.rx += reply

    def read(self, n, timeout_s):
        # Echo bytes are immediate; reply bytes appear after reply_delay_s.
        deadline = self.clock.mono() + timeout_s
        while len(self.rx) < n and self.clock.mono() < deadline:
            self.clock.sleep(0.001)
        if self.clock.mono() < self.ready_at:
            self.clock.sleep(max(0.0, min(self.ready_at, deadline) - self.clock.mono()))
        out = bytes(self.rx[:n])
        del self.rx[:n]
        return out

    # ---- fake ECU --------------------------------------------------------
    def respond(self, frame):
        if kwp.checksum(frame[:-1]) != frame[-1]:
            return None
        if frame[0] == 0xFE and frame[2] == 0x72:
            return kwp.build_frame(0x0E, [0x72])
        if frame[0] == 0x27 and frame[1] == 0x06 and frame[2] == 0x00:
            addr = 0xFFFF0000 + (frame[3] << 8) + frame[4]
            if addr >= 0xFFFFBFFF:
                return None                      # ECU stays silent out of range
            return kwp.build_frame(0x07, [self.ram_byte(addr), self.ram_byte(addr + 1)])
        if frame[0] == 0x72 and frame[2] == 0x71:
            tid = frame[3]
            return kwp.build_frame(0x02, [0x71, tid] + list(self.table(tid)))
        return None

    def ram_byte(self, addr):
        """Fake RAM: a few stock variables, the "sim" values of a .vfrvars file, everything else 0."""
        t = self.clock.wall() - self.t0
        spd = int((100 + 5 * math.sin(t)) * 128)        # VSS counts
        words = {0xFFFF2472: 4000,                      # rpm
                 0xFFFF24C8: spd}
        for base, v in words.items():
            if base <= addr < base + 2:
                return (v >> (8 * (1 - (addr - base)))) & 0xFF
        if addr == 0xFFFF2046:
            return 1 if math.sin(t) > 0 else 0          # map_sel_tps
        return self.ram.get(addr, 0)

    def table(self, tid):
        t = self.clock.wall() - self.t0
        if tid == 0x00:
            return bytes([0x01, 0x01, 0x19, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00])
        if tid == 0x16:
            rpm = int(3000 + 2000 * math.sin(t))
            d = [0] * 26
            d[0], d[1] = rpm >> 8, rpm & 0xFF
            d[2], d[3], d[4], d[5] = 40, 20, 30, 30
            d[6], d[7], d[8], d[9], d[10] = 50, 200, 25, 25, 60
            d[11], d[12] = 40, 125          # ECT 85 C
            d[13], d[14] = 160, 65          # IAT 25 C
            d[15], d[16] = 90, 45           # MAP 45 kPa
            d[17], d[18] = 0xFF, 0xFF
            d[19] = 138                     # 13.8 V
            d[20] = int(60 + 40 * math.sin(t / 3))
            d[21], d[22] = 0x05, 0x00       # ~5.2 ms
            d[23] = 0x80 + 30               # 15 deg
            return bytes(d)
        if tid == 0x21:
            return bytes([115, 128, 1, 20, 127, 1])
        if tid == 0xD0:
            d = [0] * 20
            d[1], d[2], d[3], d[4] = 12, 14, 0, 2
            d[5], d[6], d[7] = 100, 90, 40
            d[11], d[12] = 0x03, 0x20
            d[19] = 180
            return bytes(d)
        if tid == 0xD1:
            return bytes([0b001, 0, 0b100, 0, 0b0101, 0])
        if tid in (0x66, 0x71):
            return bytes({0x21: 6, 0x66: 26, 0x71: 6, 0xD0: 20, 0xD1: 6}[tid])
        return b""
