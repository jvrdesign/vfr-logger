package vfr.logger

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import vfrlog.core.Clock
import vfrlog.core.Fmt
import vfrlog.core.GpsFix
import vfrlog.core.Logger

/**
 * Phone GPS for the recording's gps.* columns (milestone A5). Runs inside
 * LoggerService while a session runs; plain LocationManager (no Play
 * services dependency). Every fix goes to LoggerController.onGps.
 *
 * Diagnoses itself in the run log: permission / location switch at start,
 * the first fix, provider on/off, and a summary line every minute.
 */
class GpsTracker(private val context: Context) {
    companion object {
        /** Ask for a fix this often; the phone's GNSS chip decides the real rate (often 1 Hz). */
        const val INTERVAL_MS = 200L

        fun permitted(context: Context) =
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

        fun fix(l: Location) = GpsFix(
            lat = l.latitude,
            lon = l.longitude,
            speedKmh = if (l.hasSpeed()) l.speed * 3.6 else null,
            altM = if (l.hasAltitude()) l.altitude else null,
            heading = if (l.hasBearing()) l.bearing.toDouble() else null,
            accM = if (l.hasAccuracy()) l.accuracy.toDouble() else null,
        )
    }

    private val log = Logger("gps")
    private val lm = context.getSystemService(LocationManager::class.java)
    private var running = false
    private var fixes = 0
    private var fixesAtSummary = 0
    private var last: Location? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            fixes += 1
            if (fixes == 1) {
                log.i(Fmt.s("first fix: acc=%.1fm speed=%s sats=%s", l.accuracy.toDouble(),
                    if (l.hasSpeed()) Fmt.s("%.1fkm/h", l.speed * 3.6) else "-",
                    l.extras?.getInt("satellites", -1)?.takeIf { it >= 0 }?.toString() ?: "?"))
            }
            last = l
            LoggerController.onGps(fix(l), Clock.wall())
        }

        override fun onProviderEnabled(provider: String) {
            log.i("location turned on")
            LoggerController.gpsState("waiting for fix")
        }

        override fun onProviderDisabled(provider: String) {
            log.w("location turned off: no GPS columns until it is on again")
            LoggerController.gpsState("location is off")
        }
    }

    /** Starts updates if allowed; returns false (and says why) if not. */
    @SuppressLint("MissingPermission")   // checked by permitted()
    fun start(): Boolean {
        if (running) return true
        if (!permitted(context)) {
            log.w("no location permission: recordings get no GPS columns")
            LoggerController.gpsState("no permission")
            return false
        }
        val on = lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
        val req = LocationRequest.Builder(INTERVAL_MS).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY).build()
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, req, context.mainExecutor, listener)
        } catch (e: Exception) {
            log.e("ERROR location updates refused: $e")
            LoggerController.gpsState("refused: ${e.javaClass.simpleName}")
            return false
        }
        running = true
        log.i("gps updates requested every ${INTERVAL_MS}ms, location switch=${if (on) "on" else "OFF"}")
        LoggerController.gpsState(if (on) "waiting for fix" else "location is off")
        return true
    }

    /** One line a minute for the run log: fixes in the last minute and the last accuracy. */
    fun summary() {
        if (!running) return
        val n = fixes - fixesAtSummary
        fixesAtSummary = fixes
        val l = last
        val age = l?.let { (System.currentTimeMillis() - it.time) / 1000.0 }
        log.i(if (l == null) "gps: no fix yet" else Fmt.s("gps: %d fixes in the last minute, last acc=%.1fm age=%.1fs", n, l.accuracy.toDouble(), age))
    }

    fun stop() {
        if (!running) return
        lm.removeUpdates(listener)
        running = false
        log.i("gps stopped after $fixes fixes")
    }
}
