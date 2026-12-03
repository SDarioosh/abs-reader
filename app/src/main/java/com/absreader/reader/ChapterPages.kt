package com.absreader.reader

import org.readium.r2.navigator.VisualNavigator
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.shared.ExperimentalReadiumApi

/**
 * The screen page shown within the current chapter, counted from the paginated WebView itself.
 *
 * Readium's positions are fixed slices of about 1,000 characters, not screens: they don't change
 * with text size, columns or rotation, and the last screen of a chapter often holds two of them.
 */
data class ChapterPages(val page: Int, val count: Int) {
    val left: Int get() = (count - 1 - page).coerceAtLeast(0)

    companion object {
        /** In a paginated Readium page, the document scrolls sideways one viewport per screen. */
        const val SCRIPT = "(function(){var e=document.scrollingElement;var w=window.innerWidth;" +
            "if(!e||!w)return null;var n=Math.max(1,Math.round(e.scrollWidth/w));" +
            "var p=Math.min(n-1,Math.max(0,Math.round(Math.abs(e.scrollLeft)/w)));return [p,n];})()"

        /** Parses the script's result, as WebView returns it (JSON, e.g. `[3,10]` or `null`). */
        fun parse(result: String?): ChapterPages? {
            val m = Regex("""^\s*\[\s*(\d+)\s*,\s*(\d+)\s*]\s*$""").find(result ?: return null) ?: return null
            val page = m.groupValues[1].toInt()
            val count = m.groupValues[2].toInt()
            return if (count >= 1 && page < count) ChapterPages(page, count) else null
        }

        @OptIn(ExperimentalReadiumApi::class)
        suspend fun of(navigator: VisualNavigator?): ChapterPages? {
            val epub = navigator as? EpubNavigatorFragment ?: return null
            return parse(runCatching { epub.evaluateJavascript(SCRIPT) }.getOrNull())
        }
    }
}

/** The footer's "pages left" line. */
fun chapterPagesLeftLabel(left: Int?): String = when (left) {
    null -> ""
    0 -> "Last page in chapter"
    1 -> "1 page left in chapter"
    else -> "$left pages left in chapter"
}
