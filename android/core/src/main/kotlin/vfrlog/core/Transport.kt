package vfrlog.core

/**
 * What the KWP client and the session need from an adapter. Same method set
 * as Python's D2xxTransport / SimTransport. Implemented by the app's USB FTDI
 * transport and by SimTransport.
 */
interface Transport {
    /** For messages: serial number or "SIM". */
    val name: String

    /** Throws TransportException. */
    fun open()
    fun close()
    fun isOpen(): Boolean

    /** Honda K-line wake: TXD low for lowS, then high for highS, then UART mode. */
    fun wake(lowS: Double = 0.070, highS: Double = 0.130): WakeResult

    fun write(data: ByteArray)

    /** Read up to n bytes, returning early once n arrive. May return fewer. */
    fun read(n: Int, timeoutS: Double): ByteArray

    /** Drop pending input; returns what was dropped (for logging). */
    fun purgeRx(): ByteArray

    fun pins(): Int
}

class TransportException(msg: String, cause: Throwable? = null) : Exception(msg, cause)

const val PIN_TXD = 0x01   // FT232R D0
const val PIN_RXD = 0x02   // FT232R D1

/** Measured wake timings (ms) and pin levels; see Python transport.wake(). */
data class WakeResult(
    val lowMs: Double,
    val highMs: Double,
    val setupMs: Double,
    val pinsDuringLow: Int,
    val pinsDuringHigh: Int,
) {
    val rxdLowDuringLow get() = (pinsDuringLow and PIN_RXD) == 0
    val rxdHighDuringHigh get() = (pinsDuringHigh and PIN_RXD) != 0
    val rxdFollowedTxd get() = rxdLowDuringLow && rxdHighDuringHigh
}
