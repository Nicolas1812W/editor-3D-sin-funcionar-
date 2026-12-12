package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val CadDarkColorScheme = darkColorScheme(
    primary = CyanBlueprint,
    onPrimary = ObsidianBg,
    primaryContainer = CyanContainer,
    onPrimaryContainer = CyanBlueprint,
    secondary = AmberArchitecture,
    onSecondary = ObsidianBg,
    secondaryContainer = AmberContainer,
    onSecondaryContainer = AmberArchitecture,
    tertiary = AxisBlue,
    onTertiary = TextPrimary,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = CharcoalSurface,
    onSurface = TextPrimary,
    surfaceVariant = GraphiteContainer,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = ObsidianBg,
    surfaceContainerLow = CharcoalSurface,
    surfaceContainer = GraphiteContainer,
    surfaceContainerHigh = SlateElevated,
    outline = HairlineBorder,
    outlineVariant = SubtleBorder,
    error = ErrorCoral,
    onError = ObsidianBg,
    errorContainer = ErrorContainerDark,
    onErrorContainer = ErrorCoral,
)

@Composable
fun Editor3DTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = CadDarkColorScheme,
        typography = Typography,
        content = content
    )
}
