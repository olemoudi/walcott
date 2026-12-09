package es.makensi.android.walcott.ui.theme

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect

/**
 * Keeps the system bars' icons readable against the theme the app is actually drawing.
 *
 * A bare `enableEdgeToEdge()` picks light or dark icons from the *system* setting, once. The
 * family can choose Light or Dark against the system's choice (ThemeStore), and MainActivity
 * handles uiMode itself rather than being recreated, so neither the family's choice nor the
 * system switching later would ever reach the bars: dark icons on the dark theme, invisible.
 * Re-applied whenever [darkTheme] changes.
 */
@Composable
fun ComponentActivity.SystemBarsFollowTheme(darkTheme: Boolean) {
    LaunchedEffect(darkTheme) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { darkTheme },
            // The library's own default scrims (only drawn on Android 9 and older, where the
            // system adds no contrast of its own under three-button navigation).
            navigationBarStyle = SystemBarStyle.auto(LightNavScrim, DarkNavScrim) { darkTheme },
        )
    }
}

private val LightNavScrim = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
private val DarkNavScrim = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
