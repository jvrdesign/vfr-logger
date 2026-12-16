package vfr.logger

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import vfrlog.core.Level
import vfrlog.core.Log
import vfrlog.core.LogSink
import vfrlog.core.Logger
import java.io.BufferedWriter
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Diagnostic log: one verbose file per Connect, in Android/data/vfr.logger/files/logs/.
 * Switched in the menu; off by default except in development builds (RUN_LOG_DEFAULT).
 * Same line format as Python's logsetup.py, so log2csv.py reads phone logs:
 *   HH:MM:SS.mmm LEVEL   thread        logger    message
 * Every line is flushed at once: a crash or a yanked cable loses nothing.
 */
object RunLog {
    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
    private var writer: BufferedWriter? = null
    @Volatile var file: File? = null
        private set
    private var installed = false
    private const val PREFS = "logger"
    private const val PREF_RUN_LOG = "run_log"

    fun enabled(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_RUN_LOG, BuildConfig.RUN_LOG_DEFAULT)

    /** Used from the next Connect. */
    fun setEnabled(context: Context, on: Boolean) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(PREF_RUN_LOG, on) }

    fun dir(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, "logs")

    @Synchronized
    fun install() {
        if (installed) return
        installed = true
        Log.sink = LogSink { level, tag, msg -> write(level, tag, msg) }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            val sw = StringWriter().also { e.printStackTrace(PrintWriter(it)) }
            write(Level.ERROR, "crash", "uncaught exception in ${t.name}\n$sw")
            previous?.uncaughtException(t, e)
        }
    }

    /** Close the previous file and start a new one; returns it, or null when the log is off. */
    @Synchronized
    fun start(context: Context, prefix: String): File? {
        install()
        writer?.close()
        writer = null
        file = null
        if (!enabled(context)) return null
        val d = dir(context).also { it.mkdirs() }
        val f = File(d, "${prefix}_${LocalDateTime.now().format(STAMP)}.log")
        writer = f.bufferedWriter(Charsets.UTF_8)
        file = f
        val env = Logger("env")
        env.i("log file ${f.absolutePath}")
        val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
        env.i("app ${context.packageName} ${pkg.versionName} on Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) " +
            "${Build.MANUFACTURER} ${Build.MODEL}")
        return f
    }

    private fun levelName(l: Level) = when (l) {
        Level.DEBUG -> "DEBUG"; Level.INFO -> "INFO"; Level.WARN -> "WARNING"; Level.ERROR -> "ERROR"
    }

    private fun write(level: Level, tag: String, msg: String) {
        val line = String.format(java.util.Locale.ROOT, "%s %-7s %-13s %-9s %s",
            LocalTime.now().format(TIME), levelName(level), Thread.currentThread().name, tag, msg)
        synchronized(this) {
            writer?.let {
                try {
                    it.write(line)
                    it.write("\n")
                    it.flush()
                } catch (_: Exception) {
                }
            }
        }
        if (level >= Level.INFO) {
            val prio = when (level) {
                Level.INFO -> android.util.Log.INFO; Level.WARN -> android.util.Log.WARN; else -> android.util.Log.ERROR
            }
            android.util.Log.println(prio, "vfr.$tag", msg)
        }
    }
}
