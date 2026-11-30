package com.absreader.ui.theme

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

@Composable
fun AbsReaderTheme(
    appTheme: AppTheme = AppTheme.System,
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val dark = when (appTheme) {
        AppTheme.System -> isSystemInDarkTheme()
        AppTheme.Light -> false
        AppTheme.Dark -> true
    }
    val context = LocalContext.current
    val scheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
