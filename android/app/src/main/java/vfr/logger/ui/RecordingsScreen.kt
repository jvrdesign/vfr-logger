package vfr.logger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import vfrlog.core.Fmt

/** One recording set as the list shows it. */
data class RecordingItem(
    val base: String,
    val title: String,          // "13 Dec 2026, 20:58:00"
    val durationS: Double?,
    val bytes: Long,
    val files: Int,
    val active: Boolean,        // still being written
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordingsScreen(
    items: List<RecordingItem>,
    onBack: () -> Unit,
    onShare: (RecordingItem) -> Unit,
    onDelete: (RecordingItem) -> Unit,
    onDeleteAll: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<RecordingItem?>(null) }
    var confirmAll by remember { mutableStateOf(false) }
    val deletable = items.filter { !it.active }

    confirm?.let { item ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Delete recording?") },
            text = { Text("${item.title}\n${summary(item)}") },
            confirmButton = { TextButton(onClick = { confirm = null; onDelete(item) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
    if (confirmAll) {
        AlertDialog(
            onDismissRequest = { confirmAll = false },
            title = { Text("Delete all recordings?") },
            text = {
                Text("Deletes ${deletable.size} recording(s), ${mb(deletable.sumOf { it.bytes })}" +
                    if (items.any { it.active }) ", except the one being recorded." else ".")
            },
            confirmButton = { TextButton(onClick = { confirmAll = false; onDeleteAll() }) { Text("Delete all") } },
            dismissButton = { TextButton(onClick = { confirmAll = false }) { Text("Cancel") } },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Recordings") },
                navigationIcon = { TextButton(onClick = onBack) { Text("←", fontSize = 22.sp) } },
                actions = {
                    Box {
                        TextButton(onClick = { menu = true }) { Text("⋮", fontSize = 22.sp) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Delete all (${mb(deletable.sumOf { it.bytes })})") },
                                enabled = deletable.isNotEmpty(),
                                onClick = { menu = false; confirmAll = true },
                            )
                        }
                    }
                },
            )
        },
    ) { pad ->
        if (items.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(pad).padding(32.dp), contentAlignment = Alignment.Center) {
                Text("No recordings yet.\nConnect, then press Record.", textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Scaffold
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(pad).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(items, key = { it.base }) { item ->
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                    Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
                        Text(item.title, style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (item.active) "Recording… · ${mb(item.bytes)}" else summary(item),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (item.active) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { confirm = item }, enabled = !item.active) { Text("Delete") }
                            TextButton(onClick = { onShare(item) }, enabled = !item.active) { Text("Share") }
                        }
                    }
                }
            }
        }
    }
}

private fun summary(item: RecordingItem): String {
    val d = item.durationS?.let { duration(it) } ?: "no data"
    return "$d · ${mb(item.bytes)}"
}

fun duration(s: Double): String {
    val t = s.toLong()
    return if (t >= 3600) Fmt.s("%d h %02d min", t / 3600, t / 60 % 60)
    else if (t >= 60) Fmt.s("%d min %02d s", t / 60, t % 60)
    else Fmt.s("%d s", t)
}

fun mb(bytes: Long) = Fmt.s("%.1f MB", bytes / 1e6)
