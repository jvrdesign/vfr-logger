package vfr.logger

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import vfrlog.core.Clock
import vfrlog.core.Event
import vfrlog.core.Fmt
import vfrlog.core.GpsFix
import vfrlog.core.Kwp
import vfrlog.core.Logger
import vfrlog.core.PollConfig
import vfrlog.core.RamVars
import vfrlog.core.Recorder
import vfrlog.core.Recordings
import vfrlog.core.Session
import vfrlog.core.SimTransport
import vfrlog.core.Transport
import vfrlog.core.VarFile
import vfrlog.core.VarFileException
import vfrlog.core.VarSet
import vfrlog.core.WakeResult
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread

/**
 * App-wide owner of the K-line session (outlives the activity, e.g. on
 * rotation). Turns session events into one UI state. In A4 this moves into
 * a foreground service; the UI side stays the same.
 */
object LoggerController {
    enum class Source { CABLE, SIM }

    data class UiState(
        val running: Boolean = false,
        val connected: Boolean = false,
        val source: Source = Source.CABLE,
        val status: String = "idle",
        val wake: WakeResult? = null,
        val idHex: String? = null,
        val idMatch: Boolean? = null,
        val tables: Map<Int, ByteArray> = emptyMap(),
        val rates: Map<Int, Double> = emptyMap(),
        val stats: Map<String, Any?> = emptyMap(),
        val errors: List<String> = emptyList(),   // newest first, "HH:MM:SS text"
        val lastError: String? = null,
        val lastErrorAtMs: Long = 0,              // System.currentTimeMillis() of lastError
        val logFile: File? = null,
        val recording: Boolean = false,
        val recName: String? = null,              // base name, e.g. rec_20261213_205800
        val recRows: Int = 0,
        val recStartedMs: Long = 0,
        val battery: String? = null,              // last "battery 64% 31.2C plugged=none" note
        val gps: GpsFix? = null,                  // last phone GPS fix
        val gpsAtMs: Long = 0,                    // System.currentTimeMillis() of gps
        val gpsState: String = "off",             // "waiting for fix", "location is off", "no permission", ...
        val recGps: Boolean = false,              // the current recording has gps.* columns
        val config: PollConfig = PollConfig.DEFAULT,   // what is (or will be) polled
        val ram: Map<String, Long> = emptyMap(),       // RAM key -> last raw value
        val ramRates: Map<String, Double> = emptyMap(),
        val vars: VarSet? = null,                      // custom variables in use (.vfrvars file)
        val varsPending: Boolean = false,              // the file was changed while connected: used after Disconnect
        val varsNotice: String? = null,                // result of the last import/removal, until dismissed
    ) {
        /** One rate for headers and the notification: 0x16 if polled, else the busiest job. */
        fun headlineRate(): Double? = rates[0x16] ?: (rates.values + ramRates.values).maxOrNull()

        /** The last fix if it is fresh enough to show (the GNSS chip delivers about 1 Hz). */
        fun freshGps(nowMs: Long = System.currentTimeMillis()) = gps?.takeIf { nowMs - gpsAtMs < GPS_STALE_MS }
    }

    const val GPS_STALE_MS = 3000L

    private const val PREFS = "logger"
    private const val PREF_POLL = "poll_config"

    private const val MAX_ERRORS = 40
    private val HMS = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val log = Logger("ui")
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var session: Session? = null
    private var generation = 0
    private var afterStop: () -> Unit = {}
    private val rateTimes = HashMap<Any, ArrayDeque<Double>>()     // table id or RAM key -> recent reply times

    // Recorder: written from the session thread (events), started/stopped from the UI thread.
    private val recLock = Any()
    private var recorder: Recorder? = null
    private var recUiMs = 0L

    fun recordingsDir(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, "recordings")

    // ---- custom variables (.vfrvars) ------------------------------------
    private fun varsFile(context: Context) = File(context.filesDir, "custom." + VarFile.EXTENSION)

    /**
     * Use the stored custom variables. Does nothing while a session runs: its
     * jobs and the open recording's columns belong to the old definitions.
     */
    @Synchronized
    fun loadVars(context: Context) {
        if (session != null) return
        val f = varsFile(context)
        val set = try {
            if (f.isFile) VarFile.parse(f.readBytes()) else null
        } catch (e: Exception) {
            uiError("custom variables not used: ${e.message}")
            null
        }
        RamVars.install(set)
        _state.update { it.copy(vars = set, varsPending = false) }
    }

    /** Replace the stored custom variables. A file with any error changes nothing. */
    @Synchronized
    fun importVars(context: Context, data: ByteArray, fileName: String) {
        val set = try {
            VarFile.parse(data)
        } catch (e: VarFileException) {
            varsRefused("$fileName: ${e.message}")
            return
        }
        try {
            val f = varsFile(context)
            val tmp = File(f.path + ".tmp")
            tmp.writeBytes(data)
            if (!tmp.renameTo(f)) throw java.io.IOException("rename failed")
        } catch (e: java.io.IOException) {
            varsRefused("cannot store $fileName: $e")
            return
        }
        varsChanged(context, "\"${set.name}\" from $fileName: ${set.variables.size} variables, replacing any earlier file.")
    }

    @Synchronized
    fun removeVars(context: Context) {
        varsFile(context).delete()
        varsChanged(context, "Custom variables removed; only the stock variables are left.")
    }

    private fun varsChanged(context: Context, text: String) {
        val later = session != null
        if (!later) {
            loadVars(context)
            loadConfig(context)      // the saved selection may name variables that exist now
        }
        log.i("custom variables: $text" + if (later) " (after Disconnect)" else "")
        _state.update {
            it.copy(varsPending = later, varsNotice = text + if (later) "\n\nThis takes effect after Disconnect." else "")
        }
    }

    fun varsRefused(reason: String) {
        log.w("custom variables refused: $reason")
        _state.update { it.copy(varsNotice = "Variables not changed.\n\n$reason") }
    }

    fun dismissVarsNotice() = _state.update { it.copy(varsNotice = null) }

    /** The saved table/RAM selection (PollConfig.DEFAULT the first time). */
    fun loadConfig(context: Context): PollConfig {
        val c = PollConfig.decode(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_POLL, null))
        if (!_state.value.running) _state.update { it.copy(config = c) }
        return c
    }

    /**
     * Save and use a new selection: live if connected (gui.py apply_jobs), and a
     * recording continues in a new file set when its columns change.
     */
    fun applyConfig(context: Context, cfg: PollConfig) {
        val c = cfg.normalized()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(PREF_POLL, c.encode()) }
        val (load, fill) = c.lineLoad()
        log.i(Fmt.s("apply: tables=%s ram=%s@%ss keys=%s; line budget timed %.0f%%, %d as-fast-as-possible",
            c.tables.filter { it.enabled }.joinToString(",") { Fmt.s("%02X@%s", it.id, it.intervalS.toString()) },
            if (c.ramEnabled) "on" else "off", c.ramIntervalS.toString(), c.recordRam.joinToString(","), load * 100, fill))
        synchronized(this) { session?.setJobs(c.jobs()) }
        val newPart = synchronized(recLock) {
            val r = recorder
            try {
                r?.setLayout(c.recordTables, c.recordRam)?.also { base ->
                    RunLog.file?.let { r.note("status", Recordings.RUN_LOG_NOTE + it.name, Clock.wall()) }
                    log.i("recording continues in $base.csv (columns changed)")
                }
            } catch (e: Exception) {
                uiError("cannot continue the recording with the new columns: $e")
                null
            }
        }
        val keepTables = c.recordTables.toSet()
        val keepRam = c.recordRam.toSet()
        _state.update {
            it.copy(
                config = c,
                tables = it.tables.filterKeys { k -> k in keepTables },
                rates = it.rates.filterKeys { k -> k in keepTables },
                ram = it.ram.filterKeys { k -> k in keepRam },
                ramRates = it.ramRates.filterKeys { k -> k in keepRam },
                recName = newPart?.let { b -> File(b).name } ?: it.recName,
                recRows = if (newPart != null) 0 else it.recRows,
            )
        }
    }

    @Synchronized
    fun start(context: Context, source: Source) {
        if (session != null) return
        val app = context.applicationContext
        val f = RunLog.start(app, "phone")
        log.i("connect pressed, source=$source")
        generation += 1
        val gen = generation
        rateTimes.clear()
        loadVars(app)
        afterStop = { loadVars(app); loadConfig(app) }     // a file changed while connected
        RamVars.custom?.let { log.i("custom variables: ${it.name}, ${it.variables.size} variables") }
        val cfg = loadConfig(app)
        _state.value = UiState(running = true, source = source, status = "starting", logFile = f, battery = _state.value.battery, config = cfg,
            vars = RamVars.custom, varsNotice = _state.value.varsNotice)
        val factory: () -> Transport = when (source) {
            Source.SIM -> { { SimTransport() } }
            Source.CABLE -> { { UsbFtdiTransport(app) } }
        }
        val s = Session(factory, { e -> onEvent(gen, e) }, cfg.jobs())
        session = s
        s.start()
        // Keeps the session alive with the screen off / app closed; stops itself when running ends.
        LoggerService.start(app)
    }

    /** A status line from the app (screen on/off, ...): run log, recording raw stream, not the UI status. */
    fun noteStatus(text: String) {
        log.i(text)
        record(Event.Status(text))
    }

    /** Periodic battery note for the drain measurement. */
    fun noteBattery(text: String) {
        noteStatus(text)
        _state.update { it.copy(battery = text.removePrefix("battery ")) }
    }

    /** A phone location fix (GpsTracker, main thread). */
    fun onGps(fix: GpsFix, ts: Double) {
        writeRecorder { it.onGps(fix, ts) }
        _state.update { it.copy(gps = fix, gpsAtMs = System.currentTimeMillis(), gpsState = "fix") }
    }

    fun gpsState(text: String) {
        _state.update { it.copy(gpsState = text) }
    }

    /** Start a recording set in recordings/; only while a session runs. Returns false if not started. */
    fun startRecording(context: Context): Boolean {
        if (session == null) return false
        val base = synchronized(recLock) {
            if (recorder != null) return false
            val r = Recorder(recordingsDir(context.applicationContext))
            // GPS columns whenever the app may use location; they stay empty without a fix.
            val b = try {
                val cfg = _state.value.config
                r.start(cfg.recordTables, cfg.recordRam, gps = GpsTracker.permitted(context))
            } catch (e: Exception) {
                uiError("cannot start recording: $e")
                return false
            }
            // Lets Recordings find the run log that belongs to this recording when sharing.
            RunLog.file?.let { r.note("status", Recordings.RUN_LOG_NOTE + it.name, Clock.wall()) }
            recorder = r
            b
        }
        val name = File(base).name
        val gps = GpsTracker.permitted(context)
        val cfg = _state.value.config
        log.i("recording to $base.csv, tables=${cfg.recordTables.joinToString { Fmt.s("%02X", it) }}, ram=${cfg.recordRam.size}, gps=$gps")
        _state.update { it.copy(recording = true, recName = name, recRows = 0, recStartedMs = System.currentTimeMillis(), recGps = gps) }
        return true
    }

    fun stopRecording() {
        synchronized(recLock) {
            val r = recorder ?: return
            log.i("recording stopped: ${r.path} (${r.rows} rows)")
            r.stop()
            recorder = null
        }
        _state.update { it.copy(recording = false) }
    }

    /** Base name of the recording being written, if any (not to be shared or deleted). */
    fun activeRecording(): String? = synchronized(recLock) { recorder?.path?.let { File(it).name } }

    /** Feed the recorder like gui.py handle(). */
    private fun record(e: Event) {
        when (e) {
            is Event.Status -> writeRecorder { it.note("status", e.text, Clock.wall()) }
            is Event.Error -> writeRecorder { it.note("error", e.text, Clock.wall()) }
            is Event.Table -> writeRecorder { it.onTable(e.tableId, e.data, e.ts) }
            is Event.Ram -> writeRecorder { it.onRam(e.key, e.raw, e.ts) }
            else -> {}
        }
    }

    /** One write to the recording, if any; a write failure (e.g. storage full) stops the recording. */
    private fun writeRecorder(write: (Recorder) -> Unit) {
        var failed: Exception? = null
        var rows = -1
        synchronized(recLock) {
            val r = recorder ?: return
            try {
                write(r)
            } catch (x: Exception) {
                failed = x
            }
            val now = System.currentTimeMillis()
            if (now - recUiMs >= 500) {
                recUiMs = now
                rows = r.rows
            }
        }
        failed?.let {
            uiError("recording stopped, write failed: $it")
            stopRecording()
        }
        if (rows >= 0) _state.update { it.copy(recRows = rows) }
    }

    @Synchronized
    fun stop() {
        stopRecording()
        val s = session ?: return
        session = null
        log.i("disconnect pressed")
        s.stopSession()
        thread(name = "session-join") {
            s.join(3000)
            _state.update { it.copy(running = false, connected = false) }
            afterStop()
        }
    }

    /** UI-side problems (e.g. permission denied) go to the same error list and log. */
    fun uiError(text: String) {
        log.e("ERROR $text")
        addError(text)
    }

    private fun addError(text: String) {
        val line = LocalTime.now().format(HMS) + " " + text
        _state.update {
            it.copy(errors = (listOf(line) + it.errors).take(MAX_ERRORS), lastError = text, lastErrorAtMs = System.currentTimeMillis())
        }
    }

    /** Replies per second over the last 2 s. */
    private fun rate(key: Any, ts: Double): Double {
        val q = rateTimes.getOrPut(key) { ArrayDeque() }
        q.addLast(ts)
        while (q.isNotEmpty() && q.first() < ts - 2.0) q.removeFirst()
        return if (q.size > 1) (q.size - 1) / (q.last() - q.first()).coerceAtLeast(1e-3) else 0.0
    }

    private fun onEvent(gen: Int, e: Event) {
        if (gen != generation) return    // late event from a stopped session
        record(e)
        val connected = session?.connected ?: false
        when (e) {
            is Event.Status -> _state.update { it.copy(status = e.text, connected = connected) }
            is Event.Error -> addError(e.text)
            is Event.Wake -> _state.update { it.copy(wake = e.result) }
            is Event.Id -> _state.update { it.copy(idHex = Kwp.hexs(e.data), idMatch = e.matches) }
            is Event.Table -> {
                val rate = rate(e.tableId, e.ts)
                _state.update { it.copy(tables = it.tables + (e.tableId to e.data), rates = it.rates + (e.tableId to rate), connected = connected) }
            }
            is Event.Ram -> {
                val rate = rate(e.key, e.ts)
                _state.update { it.copy(ram = it.ram + (e.key to e.raw), ramRates = it.ramRates + (e.key to rate), connected = connected) }
            }
            is Event.Stats -> _state.update { it.copy(stats = e.stats, connected = connected) }
        }
    }
}
