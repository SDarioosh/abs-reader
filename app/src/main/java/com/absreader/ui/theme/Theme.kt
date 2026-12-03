package com.absreader.ui.theme

import android.os.Build
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.platform.LocalContext
import com.absreader.data.prefs.AppTheme

private val Light = lightColorScheme(
    primary = Color(0xFF3F5F90),
    secondary = Color(0xFF8A5A2B),
    tertiary = Color(0xFF5B6A3A),
)
private val Dark = darkColorScheme(
    primary = Color(0xFFA8C8FF),
    secondary = Color(0xFFFFB77C),
    tertiary = Color(0xFFC2D29A),
)

/**
 * Black on white for e-ink screens. Tinted surfaces and light grays wash out there, so surfaces are
 * plain white, lines are black, and the one gray (for tonal buttons and selected items) is dark enough to see.
 */
private val EInkLight = lightColorScheme(
    primary = Color.Black, onPrimary = Color.White,
    primaryContainer = Color(0xFFD0D0D0), onPrimaryContainer = Color.Black,
    inversePrimary = Color.White,
    secondary = Color.Black, onSecondary = Color.White,
    secondaryContainer = Color(0xFFD0D0D0), onSecondaryContainer = Color.Black,
    tertiary = Color.Black, onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD0D0D0), onTertiaryContainer = Color.Black,
    background = Color.White, onBackground = Color.Black,
    surface = Color.White, onSurface = Color.Black,
    surfaceVariant = Color.White, onSurfaceVariant = Color.Black,
    surfaceTint = Color.White,
    inverseSurface = Color.Black, inverseOnSurface = Color.White,
    error = Color.Black, onError = Color.White,
    errorContainer = Color.White, onErrorContainer = Color.Black,
    outline = Color.Black, outlineVariant = Color(0xFF808080),
    scrim = Color.Black,
    surfaceBright = Color.White, surfaceDim = Color.White,
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White, surfaceContainerHighest = Color.White,
)

/** White on black, for e-ink readers used in dark mode. */
private val EInkDark = darkColorScheme(
    primary = Color.White, onPrimary = Color.Black,
    primaryContainer = Color(0xFF404040), onPrimaryContainer = Color.White,
    inversePrimary = Color.Black,
    secondary = Color.White, onSecondary = Color.Black,
    secondaryContainer = Color(0xFF404040), onSecondaryContainer = Color.White,
    tertiary = Color.White, onTertiary = Color.Black,
    tertiaryContainer = Color(0xFF404040), onTertiaryContainer = Color.White,
    background = Color.Black, onBackground = Color.White,
    surface = Color.Black, onSurface = Color.White,
    surfaceVariant = Color.Black, onSurfaceVariant = Color.White,
    surfaceTint = Color.Black,
    inverseSurface = Color.White, inverseOnSurface = Color.Black,
    error = Color.White, onError = Color.Black,
    errorContainer = Color.Black, onErrorContainer = Color.White,
    outline = Color.White, outlineVariant = Color(0xFF808080),
    scrim = Color.Black,
    surfaceBright = Color.Black, surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black, surfaceContainerLow = Color.Black, surfaceContainer = Color.Black,
    surfaceContainerHigh = Color.Black, surfaceContainerHighest = Color.Black,
)

/** Draws nothing on press: a ripple is an animation, and each of its frames is a slow e-ink refresh. */
private object NoIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = object : Modifier.Node() {}
    override fun equals(other: Any?): Boolean = other === this
    override fun hashCode(): Int = javaClass.hashCode()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AbsReaderTheme(
    appTheme: AppTheme = AppTheme.System,
    dynamicColor: Boolean = true,
    eink: Boolean = false,
    content: @Composable () -> Unit,
) {
    val dark = when (appTheme) {
        AppTheme.System -> isSystemInDarkTheme()
        AppTheme.Light -> false
        AppTheme.Dark -> true
    }
    val context = LocalContext.current
    val scheme = when {
        eink -> if (dark) EInkDark else EInkLight
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme) {
        if (eink) {
            CompositionLocalProvider(
                LocalEInk provides true,
                LocalIndication provides NoIndication,
                LocalRippleConfiguration provides null,
                content = content,
            )
        } else {
            content()
        }
    }
}
