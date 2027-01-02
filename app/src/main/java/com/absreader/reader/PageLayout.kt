package com.absreader.reader

import android.content.res.Configuration
import com.absreader.data.prefs.ReaderColumns
import com.absreader.data.prefs.ReaderLineWidth
import com.absreader.data.prefs.ReaderSettings
import org.readium.r2.navigator.epub.css.ColCount
import org.readium.r2.navigator.epub.css.Length
import org.readium.r2.navigator.epub.css.RsProperties
import org.readium.r2.shared.ExperimentalReadiumApi

/**
 * How text is laid out across the screen: how long a line may get and how many columns a page
 * shows.
 *
 * Readium takes these as Readium CSS "reading system" properties when the EPUB navigator is
 * created, not as preferences that can change later. So a change of layout means building a new
 * navigator; [ReaderActivity] does that and keeps the reading position.
 *
 * Everything here sizes in rem, which follows the reader's font size, so a page keeps the same
 * shape when the text gets bigger or smaller. Readium CSS fits that to the window, so the same
 * settings suit a phone, an unfolded foldable and a tablet, in either orientation.
 */
data class PageLayout(val lineWidth: ReaderLineWidth, val columns: ReaderColumns) {

    @OptIn(ExperimentalReadiumApi::class)
    fun toRsProperties(): RsProperties = RsProperties(
        maxLineLength = when (lineWidth) {
            ReaderLineWidth.Standard -> null // Readium CSS's own 40rem
            ReaderLineWidth.Wide -> Length.Rem(WIDE_LINE_REM)
            ReaderLineWidth.Full -> Length.Rem(UNLIMITED_REM)
        },
        // The column width is a floor and the count a ceiling. Auto keeps Readium CSS's choice:
        // two columns when the window is at least 60em wide or a phone is held sideways.
        // A full-width floor allows only one column; a small floor lets two fit on any screen.
        colCount = when (columns) {
            ReaderColumns.Auto -> null
            ReaderColumns.One -> ColCount.ONE
            ReaderColumns.Two -> ColCount.TWO
        },
        colWidth = when (columns) {
            ReaderColumns.Auto -> null
            ReaderColumns.One -> Length.Vw(100.0)
            ReaderColumns.Two -> Length.Rem(TWO_COLUMN_FLOOR_REM)
        },
    )

    private companion object {
        /** 880 px at the default font size: fills the inner screen of a foldable or a tablet in portrait. */
        const val WIDE_LINE_REM = 55.0

        /**
         * Wider than any screen, so lines run to the page margins. Kept under 1000: Readium writes
         * lengths with a grouping separator, and "1,000rem" is not valid CSS.
         */
        const val UNLIMITED_REM = 999.0

        const val TWO_COLUMN_FLOOR_REM = 10.0
    }
}

/** Two columns need room: on a phone held upright the lines get too short and headings break mid-word. */
fun fitsTwoColumns(widthDp: Int, heightDp: Int): Boolean = widthDp >= 600 || widthDp > heightDp

/** The layout for a window of this size: one column where the chosen two don't fit. */
fun ReaderSettings.pageLayout(widthDp: Int, heightDp: Int): PageLayout = PageLayout(
    lineWidth,
    if (columns == ReaderColumns.Two && !fitsTwoColumns(widthDp, heightDp)) ReaderColumns.One else columns,
)

fun ReaderSettings.pageLayout(configuration: Configuration): PageLayout =
    pageLayout(configuration.screenWidthDp, configuration.screenHeightDp)
