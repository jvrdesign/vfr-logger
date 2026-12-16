package vfr.logger

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import vfrlog.core.GpsFix
import vfrlog.core.Logger
import vfrlog.core.LoggingRun
import vfrlog.core.PollConfig
import vfrlog.core.Recordings
import vfrlog.core.RunState
import vfrlog.core.SimTransport
import vfrlog.core.Transport
import vfrlog.core.VarFile
import vfrlog.core.VarFileException
import vfrlog.core.VarSet
import vfrlog.core.Variables
import java.io.File
import kotlin.concurrent.thread

/**
 * App-wide owner of the logging run (outlives the activity, e.g. on rotation).
 * Connecting, recording and the live values are LoggingRun in :core; this adds
 * what only Android has: settings, stored files, the run log, the service,
 * battery and GPS.
 */
object LoggerController {
    enum class Source { CABLE, SIM }

    data class UiState(
        val run: RunState = RunState(),
        val source: Source = Source.CABLE,
        val logFile: File? = null,
        val battery: String? = null,              // last "battery 64% 31.2C plugged=none" note
        val gps: GpsFix? = null,                  // last phone GPS fix
        val gpsAtMs: Long = 0,                    // System.currentTimeMillis() of gps
        val gpsState: String = "off",             // "waiting for fix", "location is off", "no permission", ...
        val varsNotice: String? = null,           // result of the last import/removal, until dismissed
    ) {
        val running get() = run.running
        val connected get() = run.connected
        val status get() = run.status
        val wake get() = run.wake
        val idHex get() = run.idHex
        val idMatch get() = run.idMatch
        val tables get() = run.tables
        val rates get() = run.rates
        val ram get() = run.ram
        val ramRates get() = run.ramRates
        val stats get() = run.stats
        val errors get() = run.errors
        val lastError get() = run.lastError
        val lastErrorAtMs get() = (run.lastErrorAt * 1000).toLong()
        val recording get() = run.recording
        val recRows get() = run.recRows
        val recStartedMs get() = (run.recStarted * 1000).toLong()
        val recGps get() = run.recGps
        val config get() = run.config
        val variables get() = run.variables

        /** Custom variables in use (.vfrvars file). */
        val vars: VarSet? get() = run.variables.custom

        /** The file was changed while connected: used after Disconnect. */
        val varsPending get() = run.variablesPending

        /** One rate for headers and the notification: 0x16 if polled, else the busiest job. */
        fun headlineRate(): Double? = rates[0x16] ?: (rates.values + ramRates.values).maxOrNull()

        /** The last fix if it is fresh enough to show (the GNSS chip delivers about 1 Hz). */
        fun freshGps(nowMs: Long = System.currentTimeMillis()) = gps?.takeIf { nowMs - gpsAtMs < GPS_STALE_MS }
    }

    const val GPS_STALE_MS = 3000L

    private const val PREFS = "logger"
    private const val PREF_POLL = "poll_config"

    private val log = Logger("ui")
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val run = LoggingRun { st -> _state.update { it.copy(run = st) } }

    fun recordingsDir(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, "recordings")

    // ---- custom variables (.vfrvars) ------------------------------------
    private fun varsFile(context: Context) = File(context.filesDir, "custom." + VarFile.EXTENSION)

    /** Use the stored custom variables, at app start. While connected the run keeps its own. */
    @Synchronized
    fun loadVars(context: Context) {
        if (run.state.running) return
        val f = varsFile(context)
        val set = try {
            if (f.isFile) VarFile.parse(f.readBytes()) else null
        } catch (e: Exception) {
            uiError("custom variables not used: ${e.message}")
            null
        }
        run.setVariables(Variables(set))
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
        varsChanged(set, "\"${set.name}\" from $fileName: ${set.variables.size} variables, replacing any earlier file.")
    }

    @Synchronized
    fun removeVars(context: Context) {
        varsFile(context).delete()
        varsChanged(null, "Custom variables removed; only the stock variables are left.")
    }

    private fun varsChanged(set: VarSet?, text: String) {
        val later = !run.setVariables(Variables(set))
        log.i("custom variables: $text" + if (later) " (after Disconnect)" else "")
        _state.update { it.copy(varsNotice = text + if (later) "\n\nThis takes effect after Disconnect." else "") }
    }

    fun varsRefused(reason: String) {
        log.w("custom variables refused: $reason")
        _state.update { it.copy(varsNotice = "Variables not changed.\n\n$reason") }
    }

    fun dismissVarsNotice() = _state.update { it.copy(varsNotice = null) }

    /** Use the saved table/RAM selection (PollConfig.DEFAULT the first time), at app start. */
    fun loadConfig(context: Context) {
        if (run.state.running) return
        run.apply(PollConfig.decode(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_POLL, null)))
    }

    /** Save and use a new selection. */
    fun applyConfig(context: Context, cfg: PollConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(PREF_POLL, cfg.encode()) }
        run.apply(cfg)
    }

    @Synchronized
    fun start(context: Context, source: Source) {
        if (run.state.running) return
        val app = context.applicationContext
        val f = RunLog.start(app, "phone")
        log.i("connect pressed, source=$source")
        val vars = run.state.variables
        vars.custom?.let { log.i("custom variables: ${it.name}, ${it.variables.size} variables") }
        _state.update { UiState(run = it.run, source = source, logFile = f, battery = it.battery, varsNotice = it.varsNotice) }
        val adapter: () -> Transport = when (source) {
            Source.SIM -> { { SimTransport(ram = vars.sim) } }
            Source.CABLE -> { { UsbFtdiTransport(app) } }
        }
        if (!run.start(openTransport = adapter)) return
        // Keeps the session alive with the screen off / app closed; stops itself when running ends.
        LoggerService.start(app)
    }

    /** A status line from the app (screen on/off, ...): run log, recording raw stream, not the UI status. */
    fun noteStatus(text: String) = run.note(text)

    /** Periodic battery note for the drain measurement. */
    fun noteBattery(text: String) {
        noteStatus(text)
        _state.update { it.copy(battery = text.removePrefix("battery ")) }
    }

    /** A phone location fix (GpsTracker, main thread). */
    fun onGps(fix: GpsFix, ts: Double) {
        run.onGps(fix, ts)
        _state.update { it.copy(gps = fix, gpsAtMs = System.currentTimeMillis(), gpsState = "fix") }
    }

    fun gpsState(text: String) {
        _state.update { it.copy(gpsState = text) }
    }

    /** Start a recording set in recordings/; only while a session runs. Returns false if not started. */
    fun startRecording(context: Context): Boolean {
        if (!run.state.running) return false
        // GPS columns whenever the app may use location; they stay empty without a fix.
        // The note lets Recordings find the run log that belongs to this recording when sharing.
        return run.startRecording(recordingsDir(context.applicationContext), gps = GpsTracker.permitted(context),
            note = RunLog.file?.let { Recordings.RUN_LOG_NOTE + it.name })
    }

    fun stopRecording() = run.stopRecording()

    /** Base name of the recording being written, if any (not to be shared or deleted). */
    fun activeRecording(): String? = run.state.let { if (it.recording) it.recName else null }

    /** Disconnect; on the phone this ends the recording too. */
    fun stop() {
        run.stopRecording()
        if (!run.state.running) return
        log.i("disconnect pressed")
        thread(name = "session-join") {
            run.stop(3.0)
            run.stopRecording()     // Record pressed while the session was still ending
        }
    }

    /** UI-side problems (e.g. permission denied) go to the same error list and log. */
    fun uiError(text: String) = run.error(text)
}
