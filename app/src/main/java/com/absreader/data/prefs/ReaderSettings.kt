package com.absreader.data.prefs

import kotlinx.serialization.Serializable

@Serializable
enum class ReaderTheme { Light, Sepia, Dark, Black }

@Serializable
enum class ReaderTextAlign { Publisher, Start, Justify }

/**
 * How long a line of text may get. Standard is Readium's typographic default, which leaves wide
 * side margins on foldables and tablets; Full lets text run to the page margins.
 */
@Serializable
enum class ReaderLineWidth { Standard, Wide, Full }

/** Text columns per page in paged mode. Auto shows two on wide or sideways screens. */
@Serializable
enum class ReaderColumns { Auto, One, Two }

@Serializable
data class ReaderSettings(
    val theme: ReaderTheme = ReaderTheme.Light,
    /** Null means the publisher's font. */
    val fontFamily: String? = null,
    /** 1.0 = 100%. */
    val fontSize: Double = 1.0,
    /** Null means the publisher's line height. */
    val lineHeight: Double? = null,
    val pageMargins: Double = 1.0,
    val lineWidth: ReaderLineWidth = ReaderLineWidth.Wide,
    val columns: ReaderColumns = ReaderColumns.Auto,
    val textAlign: ReaderTextAlign = ReaderTextAlign.Publisher,
    val hyphens: Boolean? = null,
    val scroll: Boolean = false,
    /** When false, the reader's typography settings override the book's CSS. */
    val publisherStyles: Boolean = true,
    val keepScreenOn: Boolean = true,
    val volumeKeysTurnPages: Boolean = true,
    val tapEdgesTurnPages: Boolean = true,
    /** Pages curl over like paper when turned. Off turns pages instantly, which suits e-ink screens. */
    val pageTurnAnimation: Boolean = true,
    val immersive: Boolean = true,
    val ttsSpeed: Double = 1.0,
    val ttsPitch: Double = 1.0,
) {
    companion object {
        val fontFamilies = listOf(
            null to "Publisher default",
            "serif" to "Serif",
            "sans-serif" to "Sans serif",
            "monospace" to "Monospace",
        )
    }
}

@Serializable
enum class AppTheme { System, Light, Dark }
