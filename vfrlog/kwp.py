"""Honda K-line (KWP-style) framing and request/response client.

Frame: [type, total_len, data..., checksum]; sum of all bytes == 0 mod 256.
Reply type = request type & 0x0F (0x72 -> 0x02, 0xFE -> 0x0E).
The KKL adapter echoes our own bytes back (single-wire bus) when powered;
echo is auto-detected per transaction and logged.

Pure logic: depends only on a transport object with write(bytes),
read(n, timeout_s) -> bytes and purge_rx() -> bytes.
"""
import logging

from .clock import SYSTEM

log = logging.getLogger("kwp")

RAM_FIRST = 0xFFFF0000            # 0x27 offsets are relative to this
RAM_LAST_READ_START = 0xFFFFBFFE  # the ECU does not answer above this

ECHO_AUTO = "auto"
ECHO_ON = "on"
ECHO_OFF = "off"


def checksum(data):
    total = 0
    for b in data:
        total += b
    return (-total) & 0xFF


def build_frame(msg_type, payload):
    frame = [msg_type & 0xFF, (len(payload) + 3) & 0xFF]
    for b in payload:
        frame.append(b & 0xFF)
    frame.append(checksum(frame))
    return bytes(frame)


def hexs(data):
    return " ".join("%02X" % b for b in data)


class KwpError(Exception):
    pass


class Reply:
    def __init__(self, msg_type, data, raw, timing):
        self.msg_type = msg_type
        self.data = data          # bytes between length and checksum
        self.raw = raw            # whole reply frame
        self.timing = timing      # dict of ms values


class KwpClient:
    def __init__(self, transport, echo_mode=ECHO_AUTO, echo_timeout_s=0.100, reply_timeout_s=0.250,
                 clock=SYSTEM):
        self.t = transport
        self.clock = clock
        self.echo_mode = echo_mode
        self.echo_timeout_s = echo_timeout_s
        self.reply_timeout_s = reply_timeout_s
        self.echo_seen = None     # last observed: True / False / None(unknown)
        self.stats = {"tx": 0, "ok": 0, "timeout": 0, "bad_checksum": 0,
                      "bad_reply": 0, "echo_mismatch": 0, "junk_bytes": 0}

    # ---- core transaction ------------------------------------------------
    def transact(self, msg_type, payload, label=""):
        """Send one request and return a validated Reply, or raise KwpError."""
        frame = build_frame(msg_type, payload)
        expect_type = msg_type & 0x0F
        junk = self.t.purge_rx()
        if junk:
            self.stats["junk_bytes"] += len(junk)
            log.warning("%s: dropped %d stale RX bytes before TX: %s", label, len(junk), hexs(junk))
        self.stats["tx"] += 1
        t0 = self.clock.mono()
        self.t.write(frame)
        log.debug("%s TX: %s", label, hexs(frame))

        # 1) echo handling -------------------------------------------------
        timing = {}
        if self.echo_mode != ECHO_OFF:
            # Wait long enough for either the echo or (no-echo case) the reply's first byte.
            first = self.t.read(1, self.echo_timeout_s + self.reply_timeout_s)
            if not first:
                self._fail("timeout", label, "no byte at all after TX (no echo, no reply)", frame, b"", t0)
            if first[0] == frame[0] and frame[0] != expect_type:
                rest = self.t.read(len(frame) - 1, self.echo_timeout_s)
                echo = first + rest
                timing["echo_ms"] = (self.clock.mono() - t0) * 1000.0
                if echo != frame:
                    self.stats["echo_mismatch"] += 1
                    self._fail("echo_mismatch", label, "echo differs from TX (bus collision / noise)",
                               frame, echo, t0)
                if self.echo_seen is not True:
                    log.info("echo detected: adapter returns our TX bytes")
                self.echo_seen = True
                head = b""
            else:
                if self.echo_mode == ECHO_ON:
                    self._fail("bad_reply", label, "echo expected but first byte is 0x%02X" % first[0],
                               frame, first, t0)
                if self.echo_seen is not False:
                    log.info("no echo: first RX byte 0x%02X is not our TX type", first[0])
                self.echo_seen = False
                head = first
        else:
            head = b""

        # 2) reply header (type + length) -----------------------------------
        head += self.t.read(2 - len(head), self.reply_timeout_s)
        timing["first_reply_ms"] = (self.clock.mono() - t0) * 1000.0
        if len(head) < 2:
            self._fail("timeout", label, "reply header incomplete", frame, head, t0)
        rtype, rlen = head[0], head[1]
        if rtype != expect_type:
            self._fail("bad_reply", label, "reply type 0x%02X, expected 0x%02X" % (rtype, expect_type),
                       frame, head + self.t.read(64, 0.02), t0)
        if rlen < 3:
            self._fail("bad_reply", label, "reply length %d too small" % rlen, frame, head, t0)

        # 3) body ------------------------------------------------------------
        body = self.t.read(rlen - 2, self.reply_timeout_s)
        raw = head + body
        timing["total_ms"] = (self.clock.mono() - t0) * 1000.0
        if len(raw) < rlen:
            self._fail("timeout", label, "reply body incomplete (%d/%d)" % (len(raw), rlen), frame, raw, t0)
        if checksum(raw[:-1]) != raw[-1]:
            self.stats["bad_checksum"] += 1
            self._fail("bad_checksum", label, "checksum mismatch", frame, raw, t0)
        self.stats["ok"] += 1
        log.debug("%s RX: %s (echo=%s, %s)", label, hexs(raw), self.echo_seen,
                  ", ".join("%s=%.1f" % (k, v) for k, v in timing.items()))
        return Reply(rtype, raw[2:-1], raw, timing)

    def _fail(self, kind, label, why, frame, got, t0):
        if kind in ("timeout", "bad_reply"):
            self.stats[kind] += 1
        ms = (self.clock.mono() - t0) * 1000.0
        msg = "%s failed [%s] after %.1fms: %s | TX=%s | RX=%s" % (label, kind, ms, why, hexs(frame), hexs(got))
        log.error(msg)
        raise KwpError(msg)

    # ---- requests (read-only set only; see BOUNDARIES.md) ----------------
    def ping(self):
        r = self.transact(0xFE, [0x72], "ping")
        if r.data != b"\x72":
            raise KwpError("unexpected ping reply %s" % hexs(r.raw))
        return r

    def read_table(self, table_id):
        """72 71 <tbl>: whole table. Returns table bytes (empty if unsupported)."""
        r = self.transact(0x72, [0x71, table_id], "tbl%02X" % table_id)
        if len(r.data) < 2 or r.data[0] != 0x71 or r.data[1] != table_id:
            raise KwpError("table %02X: unexpected reply %s" % (table_id, hexs(r.raw)))
        return r.data[2:]

    def read_ram(self, address):
        """27 06 00 <offHi> <offLo>: two bytes from RAM 0xFFFF0000 + offset.

        Reply 07 05 b0 b1 ck. The selector (third byte) is fixed to 0x00, the
        plain RAM read, and never taken from the caller. Addresses that get no
        reply are refused before sending.
        """
        if address < RAM_FIRST or address > RAM_LAST_READ_START:
            raise ValueError("RAM address 0x%08X outside 0x%08X..0x%08X"
                             % (address, RAM_FIRST, RAM_LAST_READ_START))
        off = address - RAM_FIRST
        r = self.transact(0x27, [0x00, (off >> 8) & 0xFF, off & 0xFF], "ram%04X" % off)
        if len(r.data) != 2:
            raise KwpError("ram %04X: unexpected reply %s" % (off, hexs(r.raw)))
        return r.data

    def read_window(self, table_id, offset, count):
        """72 72 <tbl> <off> <cnt>: count 1..32, zero-padded past table end."""
        r = self.transact(0x72, [0x72, table_id, offset, count], "win%02X@%d+%d" % (table_id, offset, count))
        if len(r.data) < 3 or r.data[0] != 0x72 or r.data[1] != table_id or r.data[2] != offset:
            raise KwpError("window %02X: unexpected reply %s" % (table_id, hexs(r.raw)))
        return r.data[3:]
