package vfrlog.core

import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Worker thread: open adapter, wake ECU, verify identity, run the scheduler.
 * Port of vfrlog/session.py. It only publishes events; the UI never calls
 * the client.
 *
 * openTransport: creates (not opens) the adapter, e.g. the USB FTDI
 * transport or SimTransport. events: called on this thread for every event.
 */
class Session(
    private val openTransport: () -> Transport,
    private val events: (Event) -> Unit,
    jobs: List<Job>,
    private val echoMode: EchoMode = EchoMode.AUTO,
    keepaliveS: Double = 1.0,
) : Thread("kline-session") {

    companion object {
        /** The ECU accepts a new wake only after about 5.5 s of silence. */
        const val REWAKE_WAIT_S = 6.5
        const val FAILS_BEFORE_RECONNECT = 3
    }

    private val log = Logger("session")
    private val stopLatch = CountDownLatch(1)
    val sched = Scheduler(jobs, keepaliveS)
    private var transport: Transport? = null
    var client: KwpClient? = null
        private set
    @Volatile var connected = false
        private set
    private var lastOk = 0.0          // Clock.mono of last successful transaction
    private var consecutiveFails = 0
    var connects = 0
        private set

    init { isDaemon = true }

    fun stopSession() = stopLatch.countDown()

    private val stopping get() = stopLatch.count == 0L

    /** Swap the polled job set while running. */
    fun setJobs(jobs: List<Job>) {
        log.i("job set: " + jobs.joinToString(", ") { Fmt.s("%s@%.3fs", it.name, it.intervalS) })
        sched.setJobs(jobs)
    }

    private fun post(e: Event) = events(e)

    private fun status(text: String) { log.i("STATUS $text"); post(Event.Status(text)) }

    private fun error(text: String) { log.e("ERROR $text"); post(Event.Error(text)) }

    private fun pause(s: Double) { if (s > 0) stopLatch.await((s * 1000).toLong(), TimeUnit.MILLISECONDS) }

    // ---- main loop -------------------------------------------------------
    override fun run() {
        log.i("session start echo=$echoMode")
        try {
            while (!stopping) {
                try {
                    if (transport == null) openAdapter()
                    if (!connected) connect() else pollOnce()
                } catch (e: TransportException) {
                    error("adapter: ${e.message}")
                    dropTransport()
                    pause(2.0)
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    // Unknown failure: log everything, back off, keep going.
                    val sw = StringWriter().also { e.printStackTrace(PrintWriter(it)) }
                    log.e("unexpected: $e\n$sw")
                    post(Event.Error("unexpected: $e"))
                    connected = false
                    dropTransport()
                    pause(2.0)
                }
            }
        } finally {
            dropTransport()
            status("stopped")
            log.i("session end; stats=${client?.stats}")
        }
    }

    private fun openAdapter() {
        val t = openTransport()
        status("opening adapter ${t.name}")
        t.open()
        transport = t
        client = KwpClient(t, echoMode)
    }

    private fun dropTransport() {
        connected = false
        try {
            transport?.close()
        } catch (e: Exception) {
            log.w("close failed: $e")
        }
        transport = null
    }

    // ---- connect ---------------------------------------------------------
    private fun tryPing(attempts: Int): Boolean {
        repeat(attempts) {
            try {
                client!!.ping()
                lastOk = Clock.mono()
                return true
            } catch (_: KwpException) {
            }
            if (stopping) return false
        }
        return false
    }

    private fun connect() {
        val c = client!!
        // If the ECU link is still alive (e.g. app restarted within ~5 s), a
        // ping works without a wake; a wake pulse would only corrupt a byte.
        status("checking for live ECU link (ping without wake)")
        if (tryPing(1)) {
            log.i("ECU answered without wake")
        } else {
            val since = Clock.mono() - lastOk
            if (lastOk != 0.0 && since < REWAKE_WAIT_S) {
                val wait = REWAKE_WAIT_S - since
                status(Fmt.s("waiting %.1fs for ECU K-line timeout before re-wake", wait))
                pause(wait)
                if (stopping) return
            }
            status("waking ECU (70 ms low / 130 ms high)")
            val w = transport!!.wake()
            post(Event.Wake(w))
            when {
                // With no 12 V the Si9241A holds RXD low permanently.
                !w.rxdHighDuringHigh -> error("RXD low while K-line should idle high: adapter K-line side has no 12 V, " +
                    "or K-line shorted to ground")
                !w.rxdLowDuringLow -> error("RXD stayed high while TXD drove low: K-line pulled up but not following TX " +
                    "(wiring/transceiver fault)")
                else -> log.i("RXD followed TXD during wake: transceiver powered, line OK")
            }
            if (!tryPing(3)) {
                error(Fmt.s("no ECU reply after wake; retry in %.0fs (ignition on? cable on K-line?)", REWAKE_WAIT_S))
                pause(REWAKE_WAIT_S)
                return
            }
        }
        connects += 1
        status("ECU answered ping (connect #$connects, echo=${pyBool(c.echoSeen)})")
        checkIdentity()
        connected = true
        consecutiveFails = 0
        sched.reset()
    }

    private fun checkIdentity() {
        val data = try {
            client!!.readTable(0x00)
        } catch (e: KwpException) {
            error("identity read failed: ${e.message}")
            return
        }
        lastOk = Clock.mono()
        val prefix = Tables.EXPECTED_ID_PREFIX
        val match = data.size >= prefix.size && data.copyOf(prefix.size).contentEquals(prefix)
        log.i("ECU ID table 0x00 = ${Kwp.hexs(data)} (expected prefix ${Kwp.hexs(prefix)} -> " +
            (if (match) "MATCH" else "MISMATCH") + ")")
        if (!match) {
            error("ECU ID ${Kwp.hexs(data)} differs from the expected ${Kwp.hexs(prefix)}: " +
                "table layouts may not apply")
        }
        post(Event.Id(data, match))
    }

    // ---- polling ---------------------------------------------------------
    private fun pollOnce() {
        val now = Clock.mono()
        val job = sched.pick(now)
        if (job == null) {
            if (now - lastOk >= sched.keepaliveS) {
                runAction("ping", { c -> c.ping(); null }, null)
            } else {
                pause(minOf(sched.secondsUntilNext(now), 0.05))
            }
            return
        }
        runAction(job.name, job.action!!, job)
    }

    private fun runAction(name: String, action: (KwpClient) -> Event?, job: Job?) {
        val c = client!!
        var ok = false
        try {
            val event = action(c)
            ok = true
            lastOk = Clock.mono()
            consecutiveFails = 0
            if (event != null) post(event)
        } catch (e: KwpException) {
            consecutiveFails += 1
            post(Event.Error("$name: ${e.message}"))
            // Give the line a moment to go idle so we resync on the next frame.
            pause(0.05)
            if (consecutiveFails >= FAILS_BEFORE_RECONNECT) {
                error("$consecutiveFails consecutive failures: reconnecting")
                connected = false
            }
        }
        if (job != null) sched.finished(job, Clock.mono(), ok)
        val stats = LinkedHashMap<String, Any?>(c.stats)
        stats["echo"] = c.echoSeen
        stats["connects"] = connects
        post(Event.Stats(stats))
    }
}
