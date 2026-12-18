package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val WatchTogetherDarkColorScheme = darkColorScheme(
    primary = AmberPrimary,
    onPrimary = AmberOnPrimary,
    primaryContainer = AmberPrimaryContainer,
    onPrimaryContainer = AmberOnPrimaryContainer,
    secondary = CopperSecondary,
    onSecondary = CopperOnSecondary,
    secondaryContainer = CopperContainer,
    onSecondaryContainer = CopperOnContainer,
    tertiary = SignalEmerald,
    onTertiary = SignalEmeraldOn,
    tertiaryContainer = SignalEmeraldContainer,
    onTertiaryContainer = IvoryInk,
    error = CrimsonAlert,
    onError = CrimsonOnAlert,
    errorContainer = CrimsonContainer,
    onErrorContainer = IvoryInk,
    background = CinemaObsidian,
    onBackground = IvoryInk,
    surface = CinemaSurface,
    onSurface = IvoryInk,
    surfaceVariant = CinemaSurfaceContainer,
    onSurfaceVariant = PewterMuted,
    surfaceContainerLowest = CinemaObsidian,
    surfaceContainerLow = CinemaSurface,
    surfaceContainer = CinemaSurfaceContainer,
    surfaceContainerHigh = CinemaSurfaceHigh,
    surfaceContainerHighest = CinemaSurfaceBright,
    outline = OutlineSubtle,
    outlineVariant = CinemaSurfaceHigh
)

private val WatchTogetherShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun WatchTogetherTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = WatchTogetherDarkColorScheme,
        typography = WatchTogetherTypography,
        shapes = WatchTogetherShapes,
        content = content
    )
}

@Composable
fun MyApplicationTheme(
    darkTheme: Boolean = true,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    WatchTogetherTheme(content = content)
}
