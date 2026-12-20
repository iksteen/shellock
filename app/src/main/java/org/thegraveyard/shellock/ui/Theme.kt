package org.thegraveyard.shellock.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import org.thegraveyard.shellock.R

private val Mint = Color(0xFF5EF2B5)
private val Night = Color(0xFF0A0F1C)
private val Navy = Color(0xFF111A2E)
private val Paper = Color(0xFFE6EDF7)
/** For warnings, such as a connection without encryption. */
private val Amber = Color(0xFFFFB86B)

private val Dark = darkColorScheme(
    primary = Mint,
    onPrimary = Night,
    primaryContainer = Color(0xFF13362B),
    onPrimaryContainer = Color(0xFF9BF7D3),
    secondary = Color(0xFFC9D3E2),
    onSecondary = Night,
    secondaryContainer = Color(0xFF22304B),
    onSecondaryContainer = Color(0xFFE6EDF7),
    tertiary = Amber,
    onTertiary = Color(0xFF3A2200),
    tertiaryContainer = Color(0xFF573A12),
    onTertiaryContainer = Color(0xFFFFDDB5),
    background = Night,
    onBackground = Paper,
    surface = Night,
    onSurface = Paper,
    surfaceVariant = Color(0xFF1C2740),
    onSurfaceVariant = Color(0xFFA9B5C8),
    surfaceContainerLowest = Color(0xFF060A14),
    surfaceContainerLow = Color(0xFF0D1424),
    surfaceContainer = Navy,
    surfaceContainerHigh = Color(0xFF18233B),
    surfaceContainerHighest = Color(0xFF202D48),
    outline = Color(0xFF8B98AD),
    outlineVariant = Color(0xFF26324A),
)

/** Mint is too pale on a light background, so its dark green sibling takes its place. */
private val Light = lightColorScheme(
    primary = Color(0xFF0B7A55),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFBDF3DC),
    onPrimaryContainer = Color(0xFF06382A),
    secondary = Color(0xFF4A5568),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD3E6E4),
    onSecondaryContainer = Color(0xFF12302A),
    tertiary = Color(0xFF8A4F00),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDDB5),
    onTertiaryContainer = Color(0xFF3A2200),
    background = Color(0xFFF8FAFC),
    onBackground = Night,
    surface = Color(0xFFF8FAFC),
    onSurface = Night,
    surfaceVariant = Color(0xFFDCE3ED),
    onSurfaceVariant = Color(0xFF4A5568),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF3F6FA),
    surfaceContainer = Color(0xFFEEF2F7),
    surfaceContainerHigh = Color(0xFFEAEFF5),
    surfaceContainerHighest = Color(0xFFE7ECF3),
    outline = Color(0xFF6B778A),
    outlineVariant = Color(0xFFC3CDDB),
)

private val Titles = FontFamily(Font(R.font.title, FontWeight.ExtraBold))

private val Type = Typography().run {
    fun TextStyle.asTitle() = copy(fontFamily = Titles, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.02).em)
    copy(headlineSmall = headlineSmall.asTitle(), titleLarge = titleLarge.asTitle())
}

@Composable
fun ShellockTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(if (dark) Dark else Light, typography = Type, content = content)
}
