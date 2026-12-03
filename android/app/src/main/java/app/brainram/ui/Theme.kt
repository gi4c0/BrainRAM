package app.brainram.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/** Design tokens from the BrainRAM design system (tokens.json). Dark only. */
object Br {
    val bg = Color(0xFF0A0B0D)
    val surface1 = Color(0xFF131417)
    val surface2 = Color(0xFF1B1D21)
    val surface3 = Color(0xFF25282D)
    val line = Color(0xFF2A2D33)
    val lineStrong = Color(0xFF3A3E46)
    val ink = Color(0xFFEEF0F3)
    val inkMuted = Color(0xFFA1A7B0)
    val inkFaint = Color(0xFF80868F)
    val accent = Color(0xFFC8F560)
    val accentInk = Color(0xFF0A0B0D)
    val accentSoft = Color(0x1FC8F560)
    val prioHigh = Color(0xFFFF8F6B)
    val prioMedium = Color(0xFFF2C14E)
    val prioLow = Color(0xFF7CC4FF)
    val danger = Color(0xFFFF6B6B)

    /** Group colours, assigned in creation order. */
    val groupColors = listOf(
        Color(0xFF7CC4FF), Color(0xFFFF8F6B), Color(0xFF5FD4A8),
        Color(0xFFF2C14E), Color(0xFFF49AC1), accent,
    )

    // Geist isn't bundled yet: the platform sans and mono stand in.
    private val sans = FontFamily.SansSerif
    private val mono = FontFamily.Monospace

    val display = TextStyle(fontFamily = sans, fontSize = 28.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.02).em, color = ink)
    val title = TextStyle(fontFamily = sans, fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.01).em, color = ink)
    val headline = TextStyle(fontFamily = sans, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium, color = ink)
    val body = TextStyle(fontFamily = sans, fontSize = 15.sp, lineHeight = 22.sp, color = ink)
    val bodySm = TextStyle(fontFamily = sans, fontSize = 13.sp, lineHeight = 18.sp, color = inkMuted)
    val label = TextStyle(fontFamily = sans, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.01.em, color = ink)
    val meta = TextStyle(fontFamily = mono, fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, color = inkMuted)
}

fun groupColor(index: Int): Color = Br.groupColors[Math.floorMod(index, Br.groupColors.size)]

@Composable
fun BrainRamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Br.accent, onPrimary = Br.accentInk,
            background = Br.bg, onBackground = Br.ink,
            surface = Br.surface2, onSurface = Br.ink,
            surfaceVariant = Br.surface3, onSurfaceVariant = Br.inkMuted,
            surfaceContainer = Br.surface2, surfaceContainerHigh = Br.surface2,
            surfaceContainerHighest = Br.surface3,
            outline = Br.lineStrong, outlineVariant = Br.line,
            error = Br.danger,
        ),
        content = content,
    )
}
