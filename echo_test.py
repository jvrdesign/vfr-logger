"""Checks the KKL adapter without an ECU. Safe: sends only a ping and a
table-0x16 read frame into an unconnected cable. Run:
    .venv\\Scripts\\python echo_test.py [SERIAL]
"""
import sys
import time

from vfrlog import kwp, local, logsetup, transport
import logging

log = logging.getLogger("echotest")


def main():
    logsetup.setup("echotest", to_file=True)
    devices = transport.list_devices()
    log.info("devices: %s", devices)
    serial = sys.argv[1] if len(sys.argv) > 1 else local.pick_cable([d["serial"] for d in devices], local.cable_serial())
    if serial is None:
        log.error("%d FTDI devices found: give the cable's serial number as argument", len(devices))
        transport.shutdown()
        return
    t = transport.D2xxTransport(serial)
    t.open()
    try:
        log.info("idle pins: 0x%02X (TXD=%d RXD=%d)", t.pins(),
                 t.pins() & transport.PIN_TXD and 1, (t.pins() & transport.PIN_RXD) >> 1)
        for i in range(3):
            w = t.wake()
            log.info("wake %d: RXD low while TXD low=%s, RXD high while TXD high=%s",
                     i, w["rxd_low_during_low"], w["rxd_high_during_high"])
        for name, frame in (("ping", kwp.build_frame(0xFE, [0x72])),
                            ("tbl16", kwp.build_frame(0x72, [0x71, 0x16]))):
            junk = t.purge_rx()
            t0 = time.perf_counter()
            t.write(frame)
            got = t.read(64, 0.300)
            ms = (time.perf_counter() - t0) * 1000.0
            verdict = "ECHO (exact)" if got == frame else ("NOTHING" if not got else "OTHER BYTES")
            log.info("%s TX=%s RX=%s (%d bytes, %.1fms, stale=%s) -> %s", name, kwp.hexs(frame),
                     kwp.hexs(got), len(got), ms, kwp.hexs(junk), verdict)
        c = kwp.KwpClient(t)
        try:
            c.ping()
        except kwp.KwpError as e:
            log.info("KwpClient.ping without ECU failed as expected: %s", e)
        log.info("client stats %s echo_seen=%s", c.stats, c.echo_seen)
    finally:
        t.close()
        transport.shutdown()


if __name__ == "__main__":
    main()
