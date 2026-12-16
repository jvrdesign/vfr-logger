package vfr.logger.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import vfr.logger.BuildConfig
import vfr.logger.LoggerController
import vfr.logger.LoggerController.Source
import vfrlog.core.Fmt
import vfrlog.core.Tables
import vfrlog.core.pyBool

/** What the phone sees on its USB port. */
data class CableInfo(val product: String, val permitted: Boolean)

private const val RECENT_ERROR_MS = 10_000

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveScreen(
    st: LoggerController.UiState,
    cable: CableInfo?,
    source: Source,
    onSource: (Source) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onShareLog: () -> Unit,
    runLogOn: Boolean,
    onRunLog: (Boolean) -> Unit,
    logUsage: Pair<Int, Long>,
    onClearLogs: () -> Unit,
    onRecord: () -> Unit,
    onStopRecord: () -> Unit,
    onOpenRecordings: () -> Unit,
    onOpenDash: () -> Unit,
    onOpenPoll: () -> Unit,
    batteryRestricted: Boolean,
    onFixBattery: () -> Unit,
    onExit: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmExit by remember { mutableStateOf(false) }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear logs?") },
            text = {
                Text("Deletes ${logUsage.first} run log(s), ${mb(logUsage.second)}" +
                    if (st.running) ", except the one this session is writing." else ".")
            },
            confirmButton = { TextButton(onClick = { confirmClear = false; onClearLogs() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }

    if (confirmExit) {
        AlertDialog(
            onDismissRequest = { confirmExit = false },
            title = { Text("Stop recording and exit?") },
            text = { Text("The recording is kept.") },
            confirmButton = { TextButton(onClick = { confirmExit = false; onExit() }) { Text("Exit") } },
            dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("Cancel") } },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("VFR Logger") },
                actions = {
                    TextButton(onClick = onOpenDash) { Text("Dash") }
                    Box {
                        TextButton(onClick = { menu = true }) { Text("⋮", fontSize = 22.sp) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Recordings") },
                                onClick = { menu = false; onOpenRecordings() },
                            )
                            DropdownMenuItem(
                                text = { Text("Tables & RAM") },
                                onClick = { menu = false; onOpenPoll() },
                            )
                            DropdownMenuItem(
                                text = { Text("Diagnostic log: " + if (runLogOn) "on" else "off") },
                                enabled = !st.running,      // a session keeps the choice it started with
                                onClick = { onRunLog(!runLogOn) },
                            )
                            DropdownMenuItem(
                                text = { Text("Share run log") },
                                enabled = st.logFile != null,
                                onClick = { menu = false; onShareLog() },
                            )
                            DropdownMenuItem(
                                text = { Text("Clear logs (${mb(logUsage.second)})") },
                                enabled = logUsage.first > 0,
                                onClick = { menu = false; confirmClear = true },
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Exit") },
                                onClick = { menu = false; if (st.recording) confirmExit = true else onExit() },
                            )
                            DropdownMenuItem(
                                text = { Text("Version ${BuildConfig.VERSION_NAME}") },
                                enabled = false,            // only to read
                                onClick = {},
                            )
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(horizontal = 12.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (batteryRestricted) BatteryBanner(onFixBattery)
            ConnectionCard(st, cable, source, onSource, onConnect, onDisconnect, onRecord, onStopRecord)
            PollSummary(st, onOpenPoll)
            if (st.config.recordRam.isNotEmpty()) RamValues(st)
            Gauges(st)
            Switches(st)
            Section("All values") { AllValues(st) }
            Section("Diagnostics", badge = st.errors.size) { Diagnostics(st) }
            Spacer(Modifier.height(16.dp))
        }
    }
}

// ---- connection ------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConnectionCard(
    st: LoggerController.UiState,
    cable: CableInfo?,
    source: Source,
    onSource: (Source) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRecord: () -> Unit,
    onStopRecord: () -> Unit,
) {
    val rate = st.headlineRate() ?: 0.0
    val (title, color) = when {
        st.connected -> "Connected" to StatusColors.ok()
        st.running -> "Connecting…" to StatusColors.busy()
        else -> "Disconnected" to MaterialTheme.colorScheme.outline
    }
    val recentError = st.lastError?.takeIf {
        st.running && (!st.connected || System.currentTimeMillis() - st.lastErrorAtMs < RECENT_ERROR_MS)
    }
    val detail = when {
        recentError != null -> recentError
        st.connected && st.idMatch == false -> "ECU identity is not the expected one: values may be wrong"
        st.connected -> "ECU identity OK"
        st.running -> st.status
        source == Source.SIM -> "Simulated ECU, no cable needed"
        cable == null -> "No cable: plug it in through the OTG adapter"
        !cable.permitted -> "Cable found; Android will ask for access"
        else -> "Cable ready (${cable.product})"
    }

    ElevatedCard(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(color, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (st.connected) Text(Fmt.s("%.0f Hz", rate), style = MaterialTheme.typography.titleMedium, color = color)
            }
            if (st.recording) RecordingLine(st)
            Text(
                detail,
                style = MaterialTheme.typography.bodyMedium,
                color = if (recentError != null || (st.connected && st.idMatch == false)) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            // Source selector (or Record while running) and Connect on one compact row.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (st.running) {
                    val rec = Modifier.weight(1f).height(40.dp)
                    if (st.recording) {
                        Button(onClick = onStopRecord, rec, colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                        ) { Text("■  Stop recording") }
                    } else {
                        FilledTonalButton(onClick = onRecord, rec) { Text("●  Record") }
                    }
                } else SingleChoiceSegmentedButtonRow(Modifier.weight(1f).height(40.dp)) {
                    Source.entries.forEachIndexed { i, s ->
                        SegmentedButton(
                            selected = source == s,
                            onClick = { onSource(s) },
                            enabled = !st.running,
                            shape = SegmentedButtonDefaults.itemShape(i, Source.entries.size),
                            icon = {},
                        ) { Text(if (s == Source.CABLE) "Cable" else "Sim", style = MaterialTheme.typography.labelLarge) }
                    }
                }
                val btn = Modifier.height(40.dp).width(124.dp)
                if (st.running) {
                    OutlinedButton(onClick = onDisconnect, btn, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Disconnect") }
                } else {
                    Button(onClick = onConnect, btn, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Connect") }
                }
            }
        }
    }
}

/** Samsung stops "optimized" apps in the background, which would end a screen-off recording. */
@Composable
private fun BatteryBanner(onFix: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(top = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Android may pause logging with the screen off. Allow unrestricted battery use.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f))
            TextButton(onClick = onFix) { Text("Allow") }
        }
    }
}

/** "● REC 02:13 · 1 234 rows" while recording; ticks every second. */
@Composable
private fun RecordingLine(st: LoggerController.UiState) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(st.recStartedMs) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val secs = ((now - st.recStartedMs) / 1000).coerceAtLeast(0)
    Text(
        Fmt.s("●  REC %02d:%02d:%02d · %d rows", secs / 3600, secs / 60 % 60, secs % 60, st.recRows),
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error,
    )
}

// ---- gauges ----------------------------------------------------------------

@Composable
private fun Gauges(st: LoggerController.UiState) {
    val live = if (st.connected) 1f else 0.45f
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in Display.TILES.chunked(3)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (t in row) {
                    val data = st.tables[t.tableId]
                    val value = if (data == null) "–" else t.fields.joinToString(" / ") { Display.field(t.tableId, it).text(data) }
                    // Two-value tiles ("x / y") carry the unit in the label and use a smaller number,
                    // so they fit a third of the screen even with a large system font.
                    val multi = t.fields.size > 1
                    val label = if (multi && t.unit.isNotEmpty()) "${t.label} · ${t.unit}" else t.label
                    val big = MaterialTheme.typography.headlineSmall
                    val valueStyle = if (multi) big.copy(fontSize = big.fontSize * 0.72f, lineHeight = big.lineHeight) else big
                    Card(
                        Modifier.weight(1f).alpha(live),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp)) {
                            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text(
                                    value.replace("--", "–"),
                                    style = valueStyle, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, softWrap = false, overflow = TextOverflow.Clip,
                                )
                                if (!multi && t.unit.isNotEmpty() && data != null) {
                                    Text(" " + t.unit, style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 3.dp))
                                }
                            }
                        }
                    }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Switches(st: LoggerController.UiState) {
    val data = st.tables[0xD1]
    // FlowRow: the chips wrap to a second line on narrow screens instead of squeezing a label upright.
    FlowRow(Modifier.fillMaxWidth().alpha(if (st.connected) 1f else 0.45f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((name, label) in Display.SWITCHES) {
            val on = data != null && Display.field(0xD1, name).value(data) == 1.0
            FilterChip(selected = on, onClick = {}, label = { Text(label) })
        }
    }
}

// ---- folded sections -------------------------------------------------------

@Composable
private fun Section(title: String, badge: Int = 0, content: @Composable () -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Row(
            Modifier.fillMaxWidth().clickable { open = !open }.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (badge > 0) {
                Badge(containerColor = MaterialTheme.colorScheme.error) { Text("$badge") }
                Spacer(Modifier.width(12.dp))
            }
            Text(if (open) "▴" else "▾", style = MaterialTheme.typography.titleMedium)
        }
        AnimatedVisibility(open) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { content() }
        }
    }
}

/** What is polled, one line; tap to change. */
@Composable
private fun PollSummary(st: LoggerController.UiState, onOpen: () -> Unit) {
    val c = st.config
    val tables = c.recordTables.joinToString(" ") { Fmt.s("%02X", it) }.ifEmpty { "none" }
    val ram = if (c.ramEnabled && c.recordRam.isNotEmpty()) "${c.recordRam.size} RAM" else "no RAM"
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onOpen),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Polling", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Text("tables $tables · $ram", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Change ›", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** Selected RAM variables with their current value and read rate. */
@Composable
private fun RamValues(st: LoggerController.UiState) {
    Card(
        Modifier.fillMaxWidth().alpha(if (st.connected) 1f else 0.45f),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Text("RAM", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            for (k in st.config.recordRam) {
                val v = st.variables.byKey[k] ?: continue
                val raw = st.ram[k]
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(v.name, style = MaterialTheme.typography.bodyMedium)
                        Text(v.group + (st.ramRates[k]?.let { Fmt.s(" · %.1f Hz", it) } ?: ""),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(if (raw == null) "–" else v.text(raw), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
                    Text(v.unit, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(44.dp).padding(start = 6.dp))
                }
            }
        }
    }
}

@Composable
private fun AllValues(st: LoggerController.UiState) {
    val polled = st.config.recordTables.toSet()
    for (tid in Display.TABLE_ORDER) {
        val t = Tables.ALL.getValue(tid)
        val data = st.tables[tid]
        Row(Modifier.padding(top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.Bottom) {
            Text(Display.TABLE_TITLES[tid] ?: t.name, style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
            Text(if (tid in polled) Fmt.s("0x%02X · %.1f Hz", tid, st.rates[tid] ?: 0.0) else Fmt.s("0x%02X · not polled", tid),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (tid !in polled) continue
        for (f in t.fields) {
            ValueRow(Display.label(f.name), if (data == null) "–" else f.text(data).replace("--", "–"), Display.unit(f.unit))
        }
    }
}

@Composable
private fun ValueRow(label: String, value: String, unit: String = "") {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, textAlign = TextAlign.End)
        Text(unit, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(44.dp).padding(start = 6.dp))
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
}

@Composable
private fun Diagnostics(st: LoggerController.UiState) {
    Text(st.status, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
    st.wake?.let { w ->
        ValueRow("Wake low / high", Fmt.s("%.1f / %.1f", w.lowMs, w.highMs), "ms")
        ValueRow("RXD followed TXD", if (w.rxdFollowedTxd) "yes" else "NO")
        ValueRow("Pins low / high", Fmt.s("0x%02X / 0x%02X", w.pinsDuringLow, w.pinsDuringHigh))
    }
    st.idHex?.let { ValueRow("ECU ID", if (st.idMatch == true) "match" else "MISMATCH") }
    st.idHex?.let { Text(it, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(vertical = 4.dp)) }
    val s = st.stats
    if (s.isNotEmpty()) {
        ValueRow("Requests / OK", "${s["tx"]} / ${s["ok"]}")
        ValueRow("Timeouts", "${s["timeout"]}")
        ValueRow("Checksum / bad reply", "${s["bad_checksum"]} / ${s["bad_reply"]}")
        ValueRow("Echo mismatch / junk bytes", "${s["echo_mismatch"]} / ${s["junk_bytes"]}")
        ValueRow("Echo / connects", "${pyBool(s["echo"] as Boolean?)} / ${s["connects"]}")
    }
    st.battery?.let { ValueRow("Phone battery", it) }
    val fix = st.freshGps()
    ValueRow("GPS", when {
        fix != null -> Fmt.s("%.5f, %.5f ±%s m", fix.lat, fix.lon, fix.accM?.let { Fmt.s("%.0f", it) } ?: "?")
        else -> st.gpsState
    })
    if (st.recording) ValueRow("GPS columns", if (st.recGps) "yes" else "no (no location permission)")
    st.logFile?.let { ValueRow("Run log", it.name) }
    if (st.errors.isNotEmpty()) {
        Text("Errors, newest first", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
        for (e in st.errors) {
            Text(e, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp, modifier = Modifier.padding(vertical = 2.dp))
        }
    }
}

