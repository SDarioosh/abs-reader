package com.absreader.ui.theme

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp

/**
 * E-ink mode: no animation, black-and-white colors and highlights drawn as shades and underlines.
 * E-ink screens redraw slowly and leave ghosts behind every frame of an animation, and colors turn
 * into similar grays on them.
 */
object EInk {
    /** Makers whose Android devices all have e-ink screens. */
    private val makers = listOf(
        "onyx", "boox", "mobiscribe", "bigme", "meebook", "boyue", "likebook", "dasung", "hanvon", "supernote", "ratta",
    )

    /** Whether this device looks like an e-ink reader, to turn e-ink mode on by default. */
    val isEInkDevice: Boolean by lazy {
        runCatching { looksLikeEInk(Build.MANUFACTURER, Build.BRAND, Build.MODEL) }.getOrDefault(false)
    }

    fun looksLikeEInk(manufacturer: String?, brand: String?, model: String?): Boolean {
        val names = listOfNotNull(manufacturer, brand, model).map { it.lowercase() }
        return names.any { name -> makers.any { name.contains(it) } }
    }
}

/** True while the app is in e-ink mode. Provided by [AbsReaderTheme]. */
val LocalEInk = staticCompositionLocalOf { false }

/** A border for cards in e-ink mode, where surfaces are plain white and a card would otherwise vanish. */
@Composable
fun einkCardBorder(): BorderStroke? =
    if (LocalEInk.current) BorderStroke(1.dp, MaterialTheme.colorScheme.outline) else null
