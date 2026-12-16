package vfr.logger.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import vfrlog.core.Fmt
import vfrlog.core.PollConfig
import vfrlog.core.RamVar
import vfrlog.core.Tables
import vfrlog.core.Variables

/** Interval choices (s); 0 = as fast as possible. */
private val INTERVALS = listOf(0.0, 0.05, 0.1, 0.25, 0.5, 1.0, 2.0)

fun intervalText(s: Double) = if (s <= 0.0) "as fast as possible" else Fmt.s("every %s s", trim(s))

private fun trim(v: Double) = java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()

/**
 * Which tables and RAM variables are polled (gui.py's job row). Edits stay a
 * draft until Apply; Apply works live while connected, and a recording then
 * continues in a new file set if its columns change.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PollScreen(
    current: PollConfig,
    running: Boolean,
    recording: Boolean,
    rates: Map<Int, Double>,
    ramRates: Map<String, Double>,
    onApply: (PollConfig) -> Unit,
    onBack: () -> Unit,
    variables: Variables,
    varsPending: Boolean,
    onImportVars: () -> Unit,
    onRemoveVars: () -> Unit,
) {
    val vars = variables.custom
    var draft by remember(current, variables) { mutableStateOf(current) }       // always normalized
    val dirty = draft != current
    var askDiscard by remember { mutableStateOf(false) }
    var askRemove by remember { mutableStateOf(false) }
    val open = remember { mutableStateMapOf<String, Boolean>() }
    val groups = remember(variables) { variables.all.groupBy { it.group } }
    val leave = { if (dirty) askDiscard = true else onBack() }

    if (askDiscard) {
        AlertDialog(
            onDismissRequest = { askDiscard = false },
            title = { Text("Discard changes?") },
            text = { Text("The table and RAM selection was changed but not applied.") },
            confirmButton = { TextButton(onClick = { askDiscard = false; onBack() }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { askDiscard = false }) { Text("Keep editing") } },
        )
    }
    if (askRemove) {
        AlertDialog(
            onDismissRequest = { askRemove = false },
            title = { Text("Remove custom variables?") },
            text = { Text("The app's copy of the file is deleted. Recordings are kept.") },
            confirmButton = { TextButton(onClick = { askRemove = false; onRemoveVars() }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { askRemove = false }) { Text("Cancel") } },
        )
    }
    androidx.activity.compose.BackHandler(onBack = leave)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Tables & RAM") },
                navigationIcon = { TextButton(onClick = leave) { Text("←", style = MaterialTheme.typography.titleLarge) } },
                actions = {
                    TextButton(onClick = { onApply(draft) }, enabled = dirty) {
                        Text("Apply", fontWeight = FontWeight.SemiBold)
                    }
                },
            )
        },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item { Budget(draft, variables, dirty, running, recording) }
            item {
                FlowRow(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = { draft = PollConfig.DEFAULT.copy(ramKeys = draft.ramKeys) }, label = { Text("Defaults") })
                    for (p in vars?.presets ?: emptyList()) {
                        AssistChip(onClick = { draft = draft.withPreset(p).normalized(variables) }, label = { Text(p.name) })
                    }
                }
            }

            item { Header("Tables") }
            items(draft.tables, key = { "t" + it.id }) { t ->
                val name = Display.TABLE_TITLES[t.id] ?: Tables.ALL.getValue(t.id).name
                SettingRow(
                    title = Fmt.s("%s · 0x%02X", name, t.id),
                    checked = t.enabled,
                    onChecked = { on -> draft = draft.copy(tables = draft.tables.map { if (it.id == t.id) it.copy(enabled = on) else it }) },
                    interval = t.intervalS,
                    onInterval = { iv -> draft = draft.copy(tables = draft.tables.map { if (it.id == t.id) it.copy(intervalS = iv) else it }) },
                    rate = if (running && t.enabled) rates[t.id] else null,
                )
            }

            item { Header("RAM variables") }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        (if (vars == null) "Stock variables only" else "Custom: ${vars.name} · ${vars.variables.size}") +
                            if (varsPending) "\nChanged; used after Disconnect" else "",
                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
                    )
                    if (vars != null || varsPending) TextButton(onClick = { askRemove = true }) { Text("Remove") }
                    TextButton(onClick = onImportVars) { Text(if (vars == null) "Import…" else "Replace…") }
                }
            }
            item {
                SettingRow(
                    title = "Read RAM · ${draft.ramKeys.size} selected",
                    checked = draft.ramEnabled,
                    onChecked = { on -> draft = draft.copy(ramEnabled = on) },
                    interval = draft.ramIntervalS,
                    onInterval = { iv -> draft = draft.copy(ramIntervalS = iv) },
                    rate = null,
                    subtitle = "each selected variable " + intervalText(draft.ramIntervalS),
                )
            }
            for ((group, vars) in groups) {
                val sel = vars.count { it.key in draft.ramKeys }
                val expanded = open[group] ?: (sel > 0)
                item(key = "g:$group") {
                    Row(
                        Modifier.fillMaxWidth().clickable { open[group] = !expanded }.padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TriStateCheckbox(
                            state = when (sel) { 0 -> ToggleableState.Off; vars.size -> ToggleableState.On; else -> ToggleableState.Indeterminate },
                            onClick = {
                                val keys = vars.map { it.key }.toSet()
                                draft = draft.copy(ramKeys = if (sel == vars.size) draft.ramKeys - keys else draft.ramKeys + keys).normalized(variables)
                            },
                            enabled = draft.ramEnabled,
                        )
                        Text(group, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        Text("$sel / ${vars.size}  " + if (expanded) "▾" else "▸",
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (expanded) {
                    items(vars, key = { "v:" + it.key }) { v ->
                        RamRow(v, v.key in draft.ramKeys, draft.ramEnabled,
                            if (running) ramRates[v.key] else null) { on ->
                            draft = draft.copy(ramKeys = if (on) draft.ramKeys + v.key else draft.ramKeys - v.key).normalized(variables)
                        }
                    }
                }
            }
            item { Spacer(Modifier.padding(bottom = 24.dp)) }
        }
    }
}

@Composable
private fun Budget(c: PollConfig, variables: Variables, dirty: Boolean, running: Boolean, recording: Boolean) {
    val (load, fill) = c.lineLoad(variables)
    val over = load > 1.0
    Card(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("K-line budget", style = MaterialTheme.typography.titleSmall)
            Text(
                Fmt.s("Timed jobs need %.0f%% of the line", load * 100) +
                    if (fill > 0) "; ${if (fill > 1) "$fill jobs share" else "1 job shares"} the rest as fast as possible." else ".",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (over) Text("Over 100 %: the intervals will stretch.", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium)
            if (c.jobs(variables).isEmpty()) Text("Nothing selected: the session only keeps the ECU awake.",
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Text(
                when {
                    !dirty -> if (running) "In use now. Measured rates are shown per job." else "Used at the next Connect."
                    recording -> "Apply changes the columns: the recording continues in a new file set."
                    running -> "Apply takes effect immediately."
                    else -> "Apply saves it for the next Connect."
                },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Header(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 14.dp, bottom = 2.dp))
}

@Composable
private fun SettingRow(
    title: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
    interval: Double,
    onInterval: (Double) -> Unit,
    rate: Double?,
    subtitle: String? = null,
) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Box {
                Text(
                    (subtitle ?: intervalText(interval)) + "  ▾" + (rate?.let { Fmt.s("  ·  %.1f Hz now", it) } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clickable(enabled = checked) { menu = true }.padding(vertical = 4.dp),
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    for (iv in INTERVALS) {
                        DropdownMenuItem(text = { Text(intervalText(iv)) }, onClick = { menu = false; onInterval(iv) })
                    }
                }
            }
        }
        Switch(checked = checked, onCheckedChange = onChecked)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
}

@Composable
private fun RamRow(v: RamVar, checked: Boolean, enabled: Boolean, rate: Double?, onChecked: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled) { onChecked(!checked) }.padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onChecked, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(v.name, style = MaterialTheme.typography.bodyMedium, fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal)
                if (v.unit.isNotEmpty()) Text("  " + v.unit, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                rate?.let { Text(Fmt.s("%.1f Hz", it), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary) }
            }
            Text(
                Fmt.s("%08X %s", v.address, v.kind) + if (v.note.isNotEmpty()) " · " + v.note else "",
                style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
    }
}
