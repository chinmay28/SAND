package com.sandvault.app.phone

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** The web interface's tokens (web/src/theme.js), so the phone app looks like the vault people know. */
object Sand {
    val bg = Color(0xFF0A0E17)
    val surface = Color(0xFF111827)
    val surfaceHover = Color(0xFF161F2F)
    val surfaceRaised = Color(0xFF1A2332)
    val border = Color(0xFF1E2D3D)
    val borderBright = Color(0xFF2B3F55)
    val text = Color(0xFFE2E8F0)
    val textDim = Color(0xFF94A3B8)
    val textMuted = Color(0xFF64748B)
    val accent = Color(0xFFD97706)
    val accentBright = Color(0xFFF59E0B)
    val accentDim = Color(0xFF92400E)
    val error = Color(0xFFEF4444)
    val warn = Color(0xFFEAB308)
    val success = Color(0xFF22C55E)
    val info = Color(0xFF38BDF8)

    /** ACCOUNT_COLORS: the middle shade of each hue, handed out by account ID as the web does. */
    private val accountColors = listOf(
        0xFF38BDF8, 0xFF22D3EE, 0xFF34D399, 0xFF4ADE80, 0xFFA3E635, 0xFFFBBF24,
        0xFFFB923C, 0xFFFB7185, 0xFFF472B6, 0xFFE879F9, 0xFFA78BFA, 0xFF818CF8,
    ).map { Color(it) }

    fun accountColor(id: String, chosen: String): Color {
        if (chosen.length == 7 && chosen.startsWith("#")) runCatching { return Color(0xFF000000 or chosen.substring(1).toLong(16)) }
        var hash = 0L
        for (c in id) hash = (hash * 31 + c.code) and 0xffffffffL
        return accountColors[(hash % accountColors.size).toInt()]
    }
}

private val scheme = darkColorScheme(
    primary = Sand.accent,
    onPrimary = Sand.bg,
    primaryContainer = Sand.accentDim,
    onPrimaryContainer = Sand.text,
    secondary = Sand.accentBright,
    onSecondary = Sand.bg,
    background = Sand.bg,
    onBackground = Sand.text,
    surface = Sand.surface,
    onSurface = Sand.text,
    surfaceVariant = Sand.surfaceRaised,
    onSurfaceVariant = Sand.textDim,
    surfaceContainer = Sand.surface,
    surfaceContainerHigh = Sand.surfaceRaised,
    surfaceContainerHighest = Sand.surfaceHover,
    outline = Sand.borderBright,
    outlineVariant = Sand.border,
    error = Sand.error,
    onError = Sand.bg,
)

/** Monospace for headings and names, as the web uses it; the system sans for prose. */
private val type = Typography().let { t ->
    val mono = FontFamily.Monospace
    t.copy(
        headlineSmall = t.headlineSmall.copy(fontFamily = mono, fontWeight = FontWeight.Bold),
        titleLarge = t.titleLarge.copy(fontFamily = mono, fontWeight = FontWeight.Bold, fontSize = 20.sp),
        titleMedium = t.titleMedium.copy(fontFamily = mono, fontWeight = FontWeight.SemiBold),
        titleSmall = t.titleSmall.copy(fontFamily = mono),
        labelLarge = t.labelLarge.copy(fontFamily = mono),
        labelMedium = t.labelMedium.copy(fontFamily = mono),
        labelSmall = t.labelSmall.copy(fontFamily = mono),
    )
}

val Mono = TextStyle(fontFamily = FontFamily.Monospace)

@Composable
fun SandTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = type, content = content)
}
