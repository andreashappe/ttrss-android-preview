package app.ttriage.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Accent colours used by the swipe overlays; deliberately independent of the theme. */
object TriageColors {
    val Star = Color(0xFFF2B01E)
    val Read = Color(0xFF8A94A6)
    val Open = Color(0xFF3F8CFF)
}

private val LightScheme = lightColorScheme(
    primary = Color(0xFF1F3A5F),
    secondary = Color(0xFF5C7DAA),
    tertiary = Color(0xFFF2B01E),
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFF9DB6D8),
    secondary = Color(0xFFB9C9E0),
    tertiary = Color(0xFFF2B01E),
)

@Composable
fun TriageTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val ctx = LocalContext.current
        if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    } else {
        if (dark) DarkScheme else LightScheme
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
