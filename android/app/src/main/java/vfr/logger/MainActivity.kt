package vfr.logger

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.annotation.SuppressLint
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import vfr.logger.ui.CableInfo
import vfr.logger.ui.DashScreen
import vfr.logger.ui.LiveScreen
import vfr.logger.ui.PollScreen
import vfr.logger.ui.RecordingItem
import vfr.logger.ui.RecordingsScreen
import vfr.logger.ui.VfrTheme
import vfrlog.core.Recordings
import vfrlog.core.ShareFiles
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread

/**
 * Main screen host: USB permission and cable detection, Connect/Disconnect,
 * log sharing and clearing. The UI itself is ui/LiveScreen.kt.
 */
class MainActivity : ComponentActivity() {
    companion object {
        private const val ACTION_USB_PERMISSION = "vfr.logger.USB_PERMISSION"
    }

    private val usb by lazy { getSystemService(UsbManager::class.java) }
    private val cable = mutableStateOf<CableInfo?>(null)       // the cable the phone sees, if any
    private val source = mutableStateOf(LoggerController.Source.CABLE)
    private var connectAfterPermission = false
    private val logUsage = mutableStateOf(0 to 0L)              // (files, bytes) in logs/
    private val runLogOn = mutableStateOf(false)
    private val showRecordings = mutableStateOf(false)
    private val showDash = mutableStateOf(false)
    private val showPoll = mutableStateOf(false)
    private val batteryRestricted = mutableStateOf(false)
    private var askedPermissions = false
    /** Notifications (service state + Disconnect) and location (GPS columns), asked on the first Connect. */
    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        connectNow()    // the service must start after the answer, or it cannot get the location type
        // Logged after connectNow so it lands in the new run log.
        vfrlog.core.Logger("ui").i("permissions: " + result.entries.joinToString { "${it.key.substringAfterLast('.')}=${it.value}" })
    }
    /** Any type: the phone does not know .vfrvars; the content is checked. */
    private val pickVars = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) thread(name = "var-import") { VarImport.fromUri(this, uri) }
    }
    private val recordings = mutableStateOf(listOf<RecordingItem>())

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && connectAfterPermission) LoggerController.start(this@MainActivity, LoggerController.Source.CABLE)
                    if (!granted) LoggerController.uiError("USB permission for the cable was denied")
                    connectAfterPermission = false
                }
            }
            refreshCable()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        RunLog.install()
        runLogOn.value = RunLog.enabled(this)
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        refreshCable()
        LoggerController.loadVars(this)     // first: the saved selection names its variables
        LoggerController.loadConfig(this)
        setContent {
            VfrTheme {
                val st by LoggerController.state.collectAsStateWithLifecycle()
                if (st.running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                st.varsNotice?.let { text ->
                    AlertDialog(
                        onDismissRequest = { LoggerController.dismissVarsNotice() },
                        title = { Text("Custom variables") },
                        text = { Text(text) },
                        confirmButton = { TextButton(onClick = { LoggerController.dismissVarsNotice() }) { Text("OK") } },
                    )
                }
                if (showRecordings.value) {
                    BackHandler { showRecordings.value = false }
                    RecordingsScreen(
                        items = recordings.value,
                        onBack = { showRecordings.value = false },
                        onShare = ::shareRecording,
                        onDelete = { deleteRecordings(listOf(it.base)) },
                        onDeleteAll = { deleteRecordings(recordings.value.filter { !it.active }.map { it.base }) },
                    )
                    return@VfrTheme
                }
                if (showPoll.value) {
                    PollScreen(
                        current = st.config,
                        running = st.running,
                        recording = st.recording,
                        rates = st.rates,
                        ramRates = st.ramRates,
                        onApply = { LoggerController.applyConfig(this, it) },
                        onBack = { showPoll.value = false },
                        variables = st.variables,
                        varsPending = st.varsPending,
                        onImportVars = { pickVars.launch(arrayOf("*/*")) },
                        onRemoveVars = { LoggerController.removeVars(this) },
                    )
                    return@VfrTheme
                }
                if (showDash.value) {
                    BackHandler { showDash.value = false }
                    DashScreen(
                        st = st,
                        onClose = { showDash.value = false },
                        onConnect = ::connect,
                        onRecord = { LoggerController.startRecording(this) },
                        onStopRecord = { LoggerController.stopRecording() },
                    )
                    return@VfrTheme
                }
                LiveScreen(
                        st = st,
                        cable = cable.value,
                        source = source.value,
                        onSource = { source.value = it },
                        onConnect = ::connect,
                        onDisconnect = { LoggerController.stop() },
                        onShareLog = { st.logFile?.let { shareFiles(listOf(it), it.nameWithoutExtension) } },
                        runLogOn = runLogOn.value,
                        onRunLog = { RunLog.setEnabled(this, it); runLogOn.value = it },
                        logUsage = logUsage.value,
                        onClearLogs = ::clearLogs,
                        onRecord = { LoggerController.startRecording(this) },
                        onStopRecord = { LoggerController.stopRecording(); refreshRecordings() },
                        onOpenRecordings = { refreshRecordings(); showRecordings.value = true },
                        onOpenDash = { showDash.value = true },
                        onOpenPoll = { showPoll.value = true },
                        batteryRestricted = batteryRestricted.value,
                        onFixBattery = ::fixBattery,
                        onExit = ::exit,
                    )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        refreshCable()     // launched again by plugging in the cable
    }

    override fun onResume() {
        super.onResume()
        refreshCable()
        refreshUsage()
        batteryRestricted.value = !getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    }

    /**
     * Ask for unrestricted battery use (Samsung stops restricted background apps); fall back to the
     * app's settings page. Lint's BatteryLife check is a Play Store policy; this app is sideloaded only.
     */
    @SuppressLint("BatteryLife")
    private fun fixBattery() {
        val pkg = "package:$packageName".toUri()
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
        }
    }

    private fun refreshUsage() {
        logUsage.value = ShareFiles.usage(RunLog.dir(this))
    }

    /** Delete all run logs except the one a running session is writing, plus old share zips. */
    private fun clearLogs() {
        val keep = if (LoggerController.state.value.running) setOfNotNull(RunLog.file) else emptySet()
        val n = ShareFiles.clear(RunLog.dir(this), keep)
        ShareFiles.clear(shareDir())
        vfrlog.core.Logger("ui").i("clear logs: deleted $n file(s), kept ${keep.map { it.name }}")
        refreshUsage()
    }

    private fun shareDir() = java.io.File(cacheDir, "share")

    // ---- recordings ------------------------------------------------------
    private val recName = Regex("^rec_(\\d{8}_\\d{6})(_\\d+)?$")
    private val recStamp = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
    private val recTitle = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm:ss")

    private fun refreshRecordings() {
        val active = LoggerController.activeRecording()
        recordings.value = Recordings.list(LoggerController.recordingsDir(this)).map { set ->
            val m = recName.matchEntire(set.base)
            val title = m?.let {
                runCatching { LocalDateTime.parse(it.groupValues[1], recStamp).format(recTitle) + it.groupValues[2] }.getOrNull()
            } ?: set.base
            RecordingItem(set.base, title, Recordings.durationS(set), set.bytes, set.files.size, set.base == active)
        }
    }

    /** csv + units + raw, plus the run log it was recorded with, zipped into <base>.zip. */
    private fun shareRecording(item: RecordingItem) {
        val set = Recordings.list(LoggerController.recordingsDir(this)).firstOrNull { it.base == item.base } ?: return
        val files = set.files.toMutableList()
        Recordings.runLogName(set)?.let { File(RunLog.dir(this), it) }?.takeIf { it.isFile }?.let { files.add(it) }
        vfrlog.core.Logger("ui").i("share recording ${item.base}: ${files.joinToString { it.name }}")
        shareFiles(files, item.base)
    }

    private fun deleteRecordings(bases: List<String>) {
        val active = LoggerController.activeRecording()
        var n = 0
        for (set in Recordings.list(LoggerController.recordingsDir(this))) {
            if (set.base in bases && set.base != active) set.files.forEach { if (it.delete()) n++ }
        }
        vfrlog.core.Logger("ui").i("deleted $n recording file(s) of ${bases.size} recording(s)")
        refreshRecordings()
    }

    override fun onDestroy() {
        unregisterReceiver(usbReceiver)
        // Leaving the app keeps logging (LoggerService); Exit in the menu, or Disconnect in the app or the notification, stops it.
        super.onDestroy()
    }

    /** Menu: end the recording and the session, then close. LoggerService stops itself once the session has ended. */
    private fun exit() {
        vfrlog.core.Logger("ui").i("exit pressed")
        LoggerController.stop()
        finishAndRemoveTask()
    }

    private fun refreshCable() {
        val d = UsbFtdiTransport.findCable(usb)?.device
        cable.value = d?.let { CableInfo(it.productName ?: "FTDI", usb.hasPermission(it)) }
    }

    private fun connect() {
        refreshUsage()
        val missing = listOf(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty() && !askedPermissions) {
            askedPermissions = true     // once per app start; Connect works without them
            askPermissions.launch(missing.toTypedArray())
            return
        }
        connectNow()
    }

    private fun connectNow() {
        if (source.value == LoggerController.Source.SIM) {
            LoggerController.start(this, LoggerController.Source.SIM)
            return
        }
        val d = UsbFtdiTransport.findCable(usb)?.device
        if (d != null && !usb.hasPermission(d)) {
            connectAfterPermission = true
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName),
                PendingIntent.FLAG_MUTABLE)
            usb.requestPermission(d, pi)
            return
        }
        // No cable yet is fine: the session reports it and retries every 2 s.
        LoggerController.start(this, LoggerController.Source.CABLE)
    }

    /** One file is shared as is; several are zipped into one file first (e.g. a recording set for replay). */
    private fun shareFiles(files: List<File>, name: String) {
        ShareFiles.clear(shareDir())                                   // drop zips from earlier shares
        val f = ShareFiles.forSharing(files, shareDir(), name)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = if (f.extension == "zip") "application/zip" else "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, f.name)
            clipData = ClipData.newRawUri(f.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Share ${f.name}"))
    }
}
