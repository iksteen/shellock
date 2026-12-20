package org.thegraveyard.shellock.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

private val Moss = Color(0xFF8FD6A8)
private val Sand = Color(0xFFE9C46A)

private val Dark = darkColorScheme(
    primary = Moss,
    onPrimary = Color(0xFF06351F),
    primaryContainer = Color(0xFF1F4D37),
    onPrimaryContainer = Color(0xFFC4F2D3),
    secondary = Sand,
    onSecondary = Color(0xFF3D2E00),
    secondaryContainer = Color(0xFF263A32),
    onSecondaryContainer = Color(0xFFD3E8DC),
    tertiary = Sand,
    onTertiary = Color(0xFF3D2E00),
    tertiaryContainer = Color(0xFF574419),
    onTertiaryContainer = Color(0xFFFFE6AD),
    background = Color(0xFF0E1412),
    onBackground = Color(0xFFDEE5E0),
    surface = Color(0xFF0E1412),
    onSurface = Color(0xFFDEE5E0),
    surfaceVariant = Color(0xFF26302C),
    onSurfaceVariant = Color(0xFFB4C1BA),
    surfaceContainerLowest = Color(0xFF090E0C),
    surfaceContainerLow = Color(0xFF151C19),
    surfaceContainer = Color(0xFF19211E),
    surfaceContainerHigh = Color(0xFF212A26),
    surfaceContainerHighest = Color(0xFF2B3530),
    outline = Color(0xFF7F8D86),
    outlineVariant = Color(0xFF36423D),
)

private val Light = lightColorScheme(
    primary = Color(0xFF1E6A45),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFBFEBCF),
    onPrimaryContainer = Color(0xFF053320),
    secondary = Color(0xFF7A5A00),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE9E1),
    onSecondaryContainer = Color(0xFF1B2B24),
    tertiary = Color(0xFF7A5A00),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFE6AD),
    onTertiaryContainer = Color(0xFF3D2E00),
    background = Color(0xFFF7FAF7),
    onBackground = Color(0xFF171D1A),
    surface = Color(0xFFF7FAF7),
    onSurface = Color(0xFF171D1A),
    surfaceVariant = Color(0xFFDCE5DF),
    onSurfaceVariant = Color(0xFF414C46),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF1F5F1),
    surfaceContainer = Color(0xFFEBF0EC),
    surfaceContainerHigh = Color(0xFFE5EBE6),
    surfaceContainerHighest = Color(0xFFDFE6E1),
    outline = Color(0xFF6F7C75),
    outlineVariant = Color(0xFFC1CCC5),
)

private val Type = Typography().run {
    copy(
        headlineSmall = headlineSmall.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium),
        titleLarge = titleLarge.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium),
    )
}

@Composable
fun ShellockTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(if (dark) Dark else Light, typography = Type, content = content)
}
