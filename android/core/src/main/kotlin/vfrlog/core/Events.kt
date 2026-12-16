package vfrlog.core

/** What the session publishes; the Python session's event tuples. */
sealed class Event {
    data class Status(val text: String) : Event()
    data class Error(val text: String) : Event()
    data class Wake(val result: WakeResult) : Event()
    class Id(val data: ByteArray, val matches: Boolean) : Event()
    /** ts = wall-clock seconds (Clock.wall). */
    class Table(val tableId: Int, val data: ByteArray, val ts: Double) : Event()
    data class Ram(val key: String, val raw: Long, val ts: Double) : Event()
    data class Stats(val stats: Map<String, Any?>) : Event()
}
