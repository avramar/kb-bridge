package app.kbbridge.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val DarkBridge = darkColorScheme(
    primary = Color(0xFFC9B9FF),
    onPrimary = Color(0xFF2D175B),
    primaryContainer = Color(0xFF3D2B68),
    onPrimaryContainer = Color(0xFFEAE0FF),
    secondary = Color(0xFFBAF2D2),
    secondaryContainer = Color(0xFF352A52),
    onSecondaryContainer = Color(0xFFECE2FF),
    background = Color(0xFF101016),
    surface = Color(0xFF17171F),
    surfaceContainer = Color(0xFF20202B),
    surfaceContainerHigh = Color(0xFF282836),
    onSurface = Color(0xFFF4F0FA),
    onSurfaceVariant = Color(0xFFC6BED2),
    outline = Color(0xFF9890A6),
    outlineVariant = Color(0xFF3D3749),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF68000E),
)

private val LightBridge = lightColorScheme(
    primary = Color(0xFF5735A2),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE8DEFF),
    onPrimaryContainer = Color(0xFF2B145B),
    secondary = Color(0xFF28644A),
    secondaryContainer = Color(0xFFE9DFFF),
    onSecondaryContainer = Color(0xFF38245E),
    background = Color(0xFFF5F3FA),
    surface = Color(0xFFFFFBFF),
    surfaceContainer = Color(0xFFEFEAF7),
    surfaceContainerHigh = Color(0xFFE8E1F2),
    onSurface = Color(0xFF20182C),
    onSurfaceVariant = Color(0xFF534961),
    outline = Color(0xFF796D88),
    outlineVariant = Color(0xFFD8CEE3),
    error = Color(0xFFB4232D),
    onError = Color.White,
)

@Composable
internal fun BridgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkBridge else LightBridge,
        shapes = Shapes(
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(24.dp),
        ),
        content = content,
    )
}
