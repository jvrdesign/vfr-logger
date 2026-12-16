package vfrlog.core

import java.io.BufferedWriter
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** What a [LoggingRun] shows; replaced whole on every change. */
data class RunState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val status: String = "idle",
    val wake: WakeResult? = null,
    val idHex: String? = null,
    val idMatch: Boolean? = null,
    val tables: Map<Int, ByteArray> = emptyMap(),
    val rates: Map<Int, Double> = emptyMap(),          // replies per second
    val ram: Map<String, Long> = emptyMap(),           // RAM key -> last raw value
    val ramRates: Map<String, Double> = emptyMap(),
    val stats: Map<String, Any?> = emptyMap(),
    val errors: List<String> = emptyList(),            // newest first, "HH:MM:SS text", of this session
    val lastError: String? = null,
    val lastErrorAt: Double = 0.0,                     // Clock.wall of lastError
    val recording: Boolean = false,
    val recName: String? = null,                       // base name, e.g. rec_20261213_205800
    val recRows: Int = 0,
    val recStarted: Double = 0.0,                      // Clock.wall of Record
    val recGps: Boolean = false,                       // the recording has gps.* columns
    val config: PollConfig = PollConfig.DEFAULT,       // what is (or will be) polled; only variables that exist
    val variables: Variables = Variables.STOCK,        // in use
    val variablesPending: Boolean = false,             // others wait for the session and recording to end
)

/**
 * One logging run: the session, the recording and the live values together.
 * Port of vfrlog/logrun.py, which lists the rules that live here.
 *
 * onState is called for every change, in order and under this object's lock:
 * it must not block. create opens a recording file; tests pass one that fails.
 * Thread-safe; [stop] waits for the session thread.
 */
class LoggingRun(
    variables: Variables = Variables.STOCK,
    config: PollConfig = PollConfig.DEFAULT,
    private val clock: Clock = Clock,
    private val create: (File) -> BufferedWriter = Recorder.CREATE,
    private val onState: (RunState) -> Unit = {},
) {
    companion object {
        private const val MAX_ERRORS = 40
        private const val RATE_WINDOW_S = 2.0
        private val HMS = DateTimeFormatter.ofPattern("HH:mm:ss")
    }

    private val log = Logger("run")
    private val lock = Any()
    private var wanted = config                        // as given: may name variables of another file
    private var pending: Variables? = null
    private var session: Session? = null
    private var recorder: Recorder? = null
    private var recNote: String? = null
    private val times = HashMap<Any, ArrayDeque<Double>>()     // table id or RAM key -> recent reply times

    @Volatile
    var state = RunState(config = config.normalized(variables), variables = variables)
        private set

    private fun update(change: (RunState) -> RunState) {
        state = change(state)
        onState(state)
    }

    // ---- session -----------------------------------------------------------
    /** Connect with the selection in use. False if a session is still there. */
    fun start(echoMode: EchoMode = EchoMode.AUTO, openTransport: () -> Transport): Boolean = synchronized(lock) {
        if (session != null) return false
        times.clear()
        update {
            RunState(running = true, status = "starting", recording = it.recording, recName = it.recName, recRows = it.recRows,
                recStarted = it.recStarted, recGps = it.recGps, config = it.config, variables = it.variables,
                variablesPending = it.variablesPending)
        }
        lateinit var s: Session
        s = Session(openTransport, { e -> onEvent(s, e) }, state.config.jobs(state.variables), echoMode, clock = clock)
        session = s
        s.start()
        true
    }

    /**
     * Disconnect and wait until the adapter is closed, so that a quick re-connect
     * does not find it open. Returns false if that took too long.
     */
    fun stop(timeoutS: Double = 5.0): Boolean {
        val s = synchronized(lock) { session } ?: return true
        s.stopSession()
        s.join((timeoutS * 1000).toLong())
        synchronized(lock) {
            if (session !== s) return true             // another stop() was first
            session = null
            val ended = !s.isAlive
            if (!ended) error(Fmt.s("the connection did not end within %.0f s; the cable may still be in use", timeoutS))
            update { it.copy(running = false, connected = false) }
            usePending()
            return ended
        }
    }

    // ---- what is polled ------------------------------------------------------
    /** Use a new selection: at once for a session and a recording, else from the next start. */
    fun apply(config: PollConfig): Unit = synchronized(lock) {
        wanted = config
        val vars = state.variables
        val c = config.normalized(vars)
        val (load, fill) = c.lineLoad(vars)
        log.i(Fmt.s("apply: tables=%s ram=%s@%ss keys=%s; line budget timed %.0f%%, %d as-fast-as-possible",
            c.tables.filter { it.enabled }.joinToString(",") { Fmt.s("%02X@%s", it.id, it.intervalS.toString()) },
            if (c.ramEnabled) "on" else "off", c.ramIntervalS.toString(), c.recordRam.joinToString(","), load * 100, fill))
        session?.setJobs(c.jobs(vars))
        update {
            it.copy(
                config = c,
                tables = it.tables.filterKeys { k -> k in c.recordTables },
                rates = it.rates.filterKeys { k -> k in c.recordTables },
                ram = it.ram.filterKeys { k -> k in c.recordRam },
                ramRates = it.ramRates.filterKeys { k -> k in c.recordRam },
            )
        }
        val r = recorder ?: return
        try {
            r.setLayout(layout(r.layout!!.gps))?.let { path ->
                log.i("recording continues in $path.csv (columns changed)")
                recordingStarted(path)
            }
        } catch (e: Exception) {
            recordingFailed("cannot continue the recording with the new columns: $e")
        }
    }

    /**
     * Use other RAM variables. While a session or recording runs they wait until
     * both have ended. Returns true if they are in use now.
     */
    fun setVariables(variables: Variables): Boolean = synchronized(lock) {
        pending = variables
        usePending().also { used -> if (!used) update { it.copy(variablesPending = true) } }
    }

    private fun usePending(): Boolean {
        val v = pending ?: return true
        if (session != null || recorder != null) return false
        pending = null
        update { it.copy(variables = v, variablesPending = false, config = wanted.normalized(v)) }
        return true
    }

    // ---- recording -----------------------------------------------------------
    /**
     * Returns false if it could not start (see errors) or one is running already.
     * gps: add the GPS columns. note: status text written into every file set.
     */
    fun startRecording(directory: File, gps: Boolean = false, note: String? = null): Boolean = synchronized(lock) {
        if (recorder != null) return false
        recNote = note
        val r = Recorder(directory, clock = clock, create = create)
        recorder = r
        try {
            val path = r.start(layout(gps))
            log.i("recording to $path.csv, columns=${r.layout!!.columns.size}, gps=$gps")
            recordingStarted(path)
            update { it.copy(recStarted = clock.wall(), recGps = gps) }
            true
        } catch (e: Exception) {
            recordingFailed("cannot record: $e")
            false
        }
    }

    fun stopRecording(): Unit = synchronized(lock) {
        val r = recorder ?: return
        log.i("recording stopped: ${r.path} (${r.rows} rows)")
        r.stop()
        recorder = null
        update { it.copy(recording = false) }
        usePending()
    }

    /** A status line from outside the session: log and recording, not the state. */
    fun note(text: String) = synchronized(lock) {
        log.i(text)
        record { it.note("status", text, clock.wall()) }
    }

    fun onGps(fix: GpsFix, ts: Double) = synchronized(lock) { record { it.onGps(fix, ts) } }

    private fun layout(gps: Boolean) = state.config.let { RecordingLayout(it.recordTables, it.recordRam, state.variables, gps) }

    private fun recordingStarted(path: String) {
        recNote?.let { recorder!!.note("status", it, clock.wall()) }
        update { it.copy(recording = true, recName = File(path).name, recRows = 0) }
    }

    private fun recordingFailed(text: String) {
        error(text)
        stopRecording()
    }

    /** One write to the recording, if any. */
    private fun record(write: (Recorder) -> Unit) {
        val r = recorder ?: return
        try {
            write(r)
            if (r.rows != state.recRows) update { it.copy(recRows = r.rows) }
        } catch (e: Exception) {
            recordingFailed("recording stopped, write failed: $e")
        }
    }

    // ---- events ----------------------------------------------------------------
    /** A problem the user must see, from here or from the program around it. */
    fun error(text: String) {
        log.e("ERROR $text")
        addError(text)
    }

    private fun addError(text: String) = synchronized(lock) {
        val line = LocalTime.now().format(HMS) + " " + text
        update { it.copy(errors = (listOf(line) + it.errors).take(MAX_ERRORS), lastError = text, lastErrorAt = clock.wall()) }
    }

    /** Replies per second over the last 2 s. */
    private fun rate(key: Any, ts: Double): Double {
        val q = times.getOrPut(key) { ArrayDeque() }
        q.addLast(ts)
        while (q.first() < ts - RATE_WINDOW_S) q.removeFirst()
        return if (q.size > 1) (q.size - 1) / (q.last() - q.first()).coerceAtLeast(1e-3) else 0.0
    }

    private fun onEvent(from: Session, e: Event): Unit = synchronized(lock) {
        if (from !== session) return
        val connected = from.connected
        when (e) {
            is Event.Status -> {
                record { it.note("status", e.text, clock.wall()) }
                update { it.copy(status = e.text, connected = connected) }
            }
            is Event.Error -> {
                record { it.note("error", e.text, clock.wall()) }
                addError(e.text)
            }
            is Event.Wake -> update { it.copy(wake = e.result) }
            is Event.Id -> update { it.copy(idHex = Kwp.hexs(e.data), idMatch = e.matches) }
            is Event.Stats -> update { it.copy(stats = e.stats, connected = connected) }
            is Event.Table -> {
                record { it.onTable(e.tableId, e.data, e.ts) }
                if (e.tableId in state.config.recordTables) {     // not a late reply to a job just removed
                    val rate = rate(e.tableId, e.ts)
                    update { it.copy(tables = it.tables + (e.tableId to e.data), rates = it.rates + (e.tableId to rate), connected = connected) }
                }
            }
            is Event.Ram -> {
                record { it.onRam(e.key, e.raw, e.ts) }
                if (e.key in state.config.recordRam) {
                    val rate = rate(e.key, e.ts)
                    update { it.copy(ram = it.ram + (e.key to e.raw), ramRates = it.ramRates + (e.key to rate), connected = connected) }
                }
            }
        }
    }
}
