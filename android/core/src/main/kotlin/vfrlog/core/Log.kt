package vfrlog.core

/**
 * Minimal logging so :core needs no Android classes. The app installs a sink
 * that writes the per-run log file (like Python's logsetup / viewer_*.log);
 * tests leave the default (stdout for WARN and up).
 */
enum class Level { DEBUG, INFO, WARN, ERROR }

fun interface LogSink {
    fun write(level: Level, tag: String, msg: String)
}

object Log {
    @Volatile
    var sink: LogSink = LogSink { level, tag, msg -> if (level >= Level.WARN) println("$level $tag: $msg") }

    @Volatile
    var minLevel: Level = Level.DEBUG

    fun write(level: Level, tag: String, msg: String) {
        if (level >= minLevel) sink.write(level, tag, msg)
    }
}

class Logger(private val tag: String) {
    fun enabled(level: Level) = level >= Log.minLevel
    fun d(msg: () -> String) { if (enabled(Level.DEBUG)) Log.write(Level.DEBUG, tag, msg()) }
    fun i(msg: String) = Log.write(Level.INFO, tag, msg)
    fun w(msg: String) = Log.write(Level.WARN, tag, msg)
    fun e(msg: String) = Log.write(Level.ERROR, tag, msg)
}
