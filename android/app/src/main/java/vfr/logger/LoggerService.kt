package vfr.logger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import vfrlog.core.Fmt
import vfrlog.core.Logger

/**
 * Keeps the K-line session alive with the screen off or the app closed
 * (milestone A4). The session itself stays in LoggerController; this service
 * only holds the process in the foreground with a notification and a partial
 * wake lock, and stops itself once the session has stopped.
 *
 * Foreground type: connectedDevice for the cable (allowed once the app holds
 * USB permission for it), specialUse for the simulator (no USB device).
 * Plus location (A5) when the app may use it, so GPS keeps working with the
 * screen off; the GpsTracker runs here.
 * Every 60 s it notes battery level/temperature (run log + recording) for the
 * drain measurement, and logs screen on/off.
 */
class LoggerService : Service() {
    companion object {
        const val ACTION_DISCONNECT = "vfr.logger.DISCONNECT"
        private const val CHANNEL = "logging"
        private const val NOTIFICATION_ID = 1
        private const val BATTERY_EVERY_MS = 60_000L
        private const val WAKE_LOCK_MAX_MS = 12 * 3600 * 1000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, LoggerService::class.java))
        }
    }

    private val log = Logger("service")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wakeLock: PowerManager.WakeLock? = null
    private var foreground = false
    private var gps: GpsTracker? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            LoggerController.noteStatus(if (i.action == Intent.ACTION_SCREEN_OFF) "screen off" else "screen on")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            log.i("disconnect from notification")
            LoggerController.stop()
            return START_NOT_STICKY
        }
        if (!foreground) {
            val location = goForeground()
            acquireWakeLock()
            if (location) gps = GpsTracker(this).also { it.start() }
            else LoggerController.gpsState(if (GpsTracker.permitted(this)) "not available in the background" else "no permission")
            val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) }
            ContextCompat.registerReceiver(this, screenReceiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
            scope.launch { follow() }
            scope.launch { batteryLoop() }
        }
        // Not restarted by the system after a kill: a new session needs the user (wake, permission).
        return START_NOT_STICKY
    }

    /** Returns true if the service runs with the location type (GPS allowed with the screen off). */
    private fun goForeground(): Boolean {
        val st = LoggerController.state.value
        val cableOk = st.source == LoggerController.Source.CABLE &&
            UsbFtdiTransport.findCable(getSystemService(UsbManager::class.java))?.device
                ?.let { getSystemService(UsbManager::class.java).hasPermission(it) } == true
        val base = if (cableOk) listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        val loc = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        // With location permission try each base type with location first, then without.
        val types = base.flatMap { if (GpsTracker.permitted(this)) listOf(it or loc, it) else listOf(it) }
        ensureChannel()
        for (type in types) {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(st), type)
                foreground = true
                log.i("foreground service started, type=" + typeName(type))
                return type and loc != 0
            } catch (e: Exception) {
                log.w("startForeground type=${typeName(type)} refused: $e")
            }
        }
        LoggerController.uiError("could not keep logging in the background (foreground service refused); keep the app open")
        return false
    }

    private fun typeName(type: Int) = listOfNotNull(
        "connectedDevice".takeIf { type and ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE != 0 },
        "specialUse".takeIf { type and ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE != 0 },
        "location".takeIf { type and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0 },
    ).joinToString("|")

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vfr.logger:session").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_MAX_MS)   // safety cap; released on Disconnect long before this
        }
        log.i("partial wake lock held; ignoring battery optimizations=${pm.isIgnoringBatteryOptimizations(packageName)}")
    }

    /** Refresh the notification once a second (Android throttles faster updates); stop when the session has. */
    private suspend fun follow() {
        val nm = getSystemService(NotificationManager::class.java)
        var last = ""
        while (true) {
            val st = LoggerController.state.value
            if (!st.running) {
                log.i("session stopped: stopping foreground service")
                stopSelf()
                return
            }
            val n = notification(st)
            val key = "${n.extras.getCharSequence(Notification.EXTRA_TITLE)}|${n.extras.getCharSequence(Notification.EXTRA_TEXT)}"
            if (key != last) {
                last = key
                nm.notify(NOTIFICATION_ID, n)
            }
            delay(1000)
        }
    }

    private suspend fun batteryLoop() {
        while (true) {
            noteBattery()
            gps?.summary()
            delay(BATTERY_EVERY_MS)
        }
    }

    private fun noteBattery() {
        val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
        val plugged = when (b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
            0 -> "none"; BatteryManager.BATTERY_PLUGGED_AC -> "ac"; BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"; else -> "other"
        }
        val pct = if (scale > 0) level * 100.0 / scale else -1.0
        LoggerController.noteBattery(Fmt.s("battery %.0f%% %.1fC plugged=%s", pct, temp, plugged))
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Logging", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while VFR Logger is connected to the ECU"
                setShowBadge(false)
            })
        }
    }

    private fun notification(st: LoggerController.UiState): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val disconnect = PendingIntent.getService(this, 1, Intent(this, LoggerService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE)
        val title = when {
            st.recording -> "Recording · " + (if (st.connected) "connected" else "connecting…")
            st.connected -> "Connected"
            else -> "Connecting…"
        }
        val text = when {
            st.recording -> "${st.recRows} rows" + (st.headlineRate()?.let { Fmt.s(" · %.0f Hz", it) } ?: "")
            st.connected -> st.headlineRate()?.let { Fmt.s("%.0f Hz", it) } ?: ""
            else -> st.lastError ?: st.status
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Disconnect", disconnect)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        gps?.stop()
        gps = null
        LoggerController.gpsState("off")
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        log.i("foreground service destroyed, wake lock released")
        super.onDestroy()
    }
}
