package vfr.logger.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Follows the phone: light/dark setting and Material You colours. */
@Composable
fun VfrTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    MaterialTheme(colorScheme = scheme, content = content)
}

/** Fixed status colours (green/amber) that read well in both themes. */
object StatusColors {
    @Composable
    fun ok() = if (isSystemInDarkTheme()) Color(0xFF81C784) else Color(0xFF2E7D32)

    @Composable
    fun busy() = if (isSystemInDarkTheme()) Color(0xFFFFCA28) else Color(0xFFB26A00)
}
