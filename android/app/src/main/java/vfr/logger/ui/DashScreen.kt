package vfr.logger.ui

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import vfr.logger.LoggerController
import vfrlog.core.Fmt

/**
 * Dash for a mounted phone (milestone A5): black, high contrast, few big
 * numbers, system bars hidden. Gear, speed, RPM with a bar, four small
 * values, and one big Record/Stop button. No speed lock:
 * the button works at any speed; do not operate it while riding.
 */
private val BG = Color.Black
private val FG = Color.White
private val DIM = Color(0xFF9AA0A6)
private val ACCENT = Color(0xFF4FC3F7)
private val WARN = Color(0xFFFFB300)
private val ALERT = Color(0xFFFF5252)
private val PANEL = Color(0xFF16181C)

private const val RPM_MAX = 11000.0
private const val RPM_SHIFT = 9500.0      // bar turns amber from here (VFR1200F redline ~10 200 rpm)
private const val ECT_HOT = 105.0
private const val BATT_LOW = 11.8

@Composable
fun DashScreen(
    st: LoggerController.UiState,
    onClose: () -> Unit,
    onConnect: () -> Unit,
    onRecord: () -> Unit,
    onStopRecord: () -> Unit,
) {
    ImmersiveMode()
    BoxWithConstraints(Modifier.fillMaxSize().background(BG).safeDrawingPadding().padding(12.dp)) {
        val landscape = maxWidth > maxHeight
        val live = if (st.connected) 1f else 0.4f
        if (landscape) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    TopLine(st, onClose)
                    Row(Modifier.weight(1f).fillMaxWidth().alpha(live), verticalAlignment = Alignment.CenterVertically) {
                        Gear(st, Modifier.weight(1f), 150.fx())
                        Speed(st, Modifier.weight(1.3f), 96.fx())
                    }
                    Rpm(st, Modifier.alpha(live))
                }
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SmallGrid(st, Modifier.weight(1f).alpha(live))
                    ActionButton(st, onConnect, onRecord, onStopRecord, 76.dp)
                }
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TopLine(st, onClose)
                Row(Modifier.fillMaxWidth().weight(1.4f).alpha(live), verticalAlignment = Alignment.CenterVertically) {
                    Gear(st, Modifier.weight(1f), 170.fx())
                    Speed(st, Modifier.weight(1.3f), 88.fx())
                }
                Rpm(st, Modifier.alpha(live))
                SmallGrid(st, Modifier.weight(1f).alpha(live))
                ActionButton(st, onConnect, onRecord, onStopRecord, 88.dp)
            }
        }
    }
}

/** Hides status and navigation bars while the dash is shown; a swipe shows them briefly. */
@Composable
private fun ImmersiveMode() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? Activity)?.window
        val ctl = window?.let { WindowCompat.getInsetsController(it, view) }
        ctl?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctl?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { ctl?.show(WindowInsetsCompat.Type.systemBars()) }
    }
}

private fun value(st: LoggerController.UiState, tid: Int, name: String): Double? =
    st.tables[tid]?.let { Display.field(tid, name).value(it) }

private fun text(st: LoggerController.UiState, tid: Int, name: String): String =
    st.tables[tid]?.let { Display.field(tid, name).text(it).replace("--", "–") } ?: "–"

@Composable
private fun TopLine(st: LoggerController.UiState, onClose: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val (dot, label) = when {
        st.connected -> Color(0xFF66BB6A) to (st.headlineRate()?.let { Fmt.s("ECU · %.0f Hz", it) } ?: "ECU")
        st.running -> WARN to "Connecting…"
        else -> DIM to "Not connected"
    }
    Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).clip(CircleShape).background(dot))
        Text("  $label", color = DIM, fontSize = 16.fx(), maxLines = 1)
        if (st.recording) {
            val secs = ((now - st.recStartedMs) / 1000).coerceAtLeast(0)
            Text(Fmt.s("   ● REC %d:%02d", secs / 60, secs % 60), color = ALERT, fontSize = 16.fx(),
                fontWeight = FontWeight.Bold, maxLines = 1)
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onClose) { Text("✕", color = DIM, fontSize = 22.fx()) }
    }
}

@Composable
private fun Gear(st: LoggerController.UiState, modifier: Modifier, size: TextUnit) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("GEAR", color = DIM, fontSize = 14.fx(), letterSpacing = 2.fx())
        Text(text(st, 0xD1, "gear"), color = FG, fontSize = size, lineHeight = size, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun Speed(st: LoggerController.UiState, modifier: Modifier, size: TextUnit) {
    val gps = st.freshGps()
    Column(modifier, horizontalAlignment = Alignment.End) {
        Text("KM/H", color = DIM, fontSize = 14.fx(), letterSpacing = 2.fx())
        Text(text(st, 0x16, "speed"), color = FG, fontSize = size, lineHeight = size, fontWeight = FontWeight.SemiBold,
            maxLines = 1, softWrap = false, overflow = TextOverflow.Clip)
        val g = gps?.speedKmh?.let { Fmt.s("GPS %.0f", it) } ?: if (st.gpsState == "fix") "GPS –" else "GPS ${st.gpsState}"
        Text(g, color = if (gps != null) ACCENT else DIM, fontSize = 16.fx(), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Rpm(st: LoggerController.UiState, modifier: Modifier) {
    val rpm = value(st, 0x16, "rpm")
    val frac = ((rpm ?: 0.0) / RPM_MAX).coerceIn(0.0, 1.0).toFloat()
    val shift = (RPM_SHIFT / RPM_MAX).toFloat()
    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(text(st, 0x16, "rpm"), color = FG, fontSize = 44.fx(), lineHeight = 44.fx(), fontWeight = FontWeight.SemiBold)
            Text("  RPM", color = DIM, fontSize = 14.fx(), letterSpacing = 2.fx(), modifier = Modifier.padding(bottom = 6.dp))
        }
        Box(Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(4.dp)).background(PANEL)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(if (frac >= shift) WARN else ACCENT))
            // shift mark
            Row(Modifier.fillMaxSize()) {
                Spacer(Modifier.weight(shift))
                Box(Modifier.fillMaxHeight().size(width = 2.dp, height = 22.dp).background(ALERT))
                Spacer(Modifier.weight(1f - shift))
            }
        }
    }
}

@Composable
private fun SmallGrid(st: LoggerController.UiState, modifier: Modifier) {
    val ect = value(st, 0x16, "ect")
    val batt = value(st, 0x16, "batt")
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Small("Coolant", text(st, 0x16, "ect"), "°C", if (ect != null && ect >= ECT_HOT) ALERT else FG, Modifier.weight(1f))
            Small("Intake air", text(st, 0x16, "iat"), "°C", FG, Modifier.weight(1f))
        }
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Small("Battery", text(st, 0x16, "batt"), "V", if (batt != null && batt < BATT_LOW) ALERT else FG, Modifier.weight(1f))
            Small("Throttle", text(st, 0x16, "tps_pct"), "%", FG, Modifier.weight(1f))
        }
    }
}

@Composable
private fun Small(label: String, value: String, unit: String, color: Color, modifier: Modifier) {
    Column(
        modifier.fillMaxHeight().clip(RoundedCornerShape(10.dp)).background(PANEL).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(label.uppercase(), color = DIM, fontSize = 13.fx(), letterSpacing = 1.fx(), maxLines = 1)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, color = color, fontSize = 38.fx(), lineHeight = 38.fx(), fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            Text(" $unit", color = DIM, fontSize = 16.fx(), modifier = Modifier.padding(bottom = 4.dp))
        }
    }
}

@Composable
private fun ActionButton(st: LoggerController.UiState, onConnect: () -> Unit, onRecord: () -> Unit, onStopRecord: () -> Unit, height: Dp) {
    val m = Modifier.fillMaxWidth().height(height)
    val shape = RoundedCornerShape(14.dp)
    when {
        !st.running -> Button(onClick = onConnect, m, shape = shape,
            colors = ButtonDefaults.buttonColors(containerColor = ACCENT, contentColor = Color.Black)) {
            Text("Connect", fontSize = 26.fx(), fontWeight = FontWeight.Bold)
        }
        st.recording -> Button(onClick = onStopRecord, m.border(3.dp, ALERT, shape), shape = shape,
            colors = ButtonDefaults.buttonColors(containerColor = PANEL, contentColor = ALERT)) {
            Text("■  Stop recording", fontSize = 26.fx(), fontWeight = FontWeight.Bold)
        }
        else -> Button(onClick = onRecord, m, shape = shape,
            colors = ButtonDefaults.buttonColors(containerColor = ALERT, contentColor = Color.White)) {
            Text("●  Record", fontSize = 26.fx(), fontWeight = FontWeight.Bold)
        }
    }
}

/** Text size in dp: the dash layout keeps its proportions whatever the system font scale. */
@Composable
private fun Int.fx(): TextUnit = with(LocalDensity.current) { this@fx.dp.toSp() }
