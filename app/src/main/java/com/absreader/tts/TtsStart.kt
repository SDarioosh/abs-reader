package com.absreader.tts

import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.content.Content
import org.readium.r2.shared.publication.services.content.content

/**
 * Finds where read-aloud should start, as a locator Readium's TTS will honor.
 *
 * Readium's content iterator only starts inside a chapter at an element addressed by a CSS
 * selector of its own making: it ignores the `:root > :nth-child(…)` selector that
 * `firstVisibleElementLocator()` returns, and it ignores `progression`. Given either, speech
 * would start at the top of the chapter. So walk the chapter's elements and return the one that
 * matches the visible text or, failing that, the reading progression.
 */
@OptIn(ExperimentalReadiumApi::class)
object TtsStart {
    private const val MAX_ELEMENTS = 20_000
    private const val PREFIX = 48

    suspend fun resolve(publication: Publication, from: Locator?): Locator? {
        from ?: return null
        val chapterStart = Locator(href = from.href, mediaType = from.mediaType)
        val iterator = publication.content(chapterStart)?.iterator() ?: return from
        val href = from.href.removeFragment()
        val target = from.text.highlight?.let(::normalize)?.takeIf { it.isNotEmpty() }
        val progression = from.locations.progression

        // Without visible text, the first element at or past the reading progression.
        var byProgression: Locator? = null
        for (i in 0 until MAX_ELEMENTS) {
            val element = runCatching { iterator.nextOrNull() }.getOrNull() ?: break
            val locator = element.locator
            if (!locator.href.removeFragment().isEquivalent(href)) break
            if (target != null) {
                val text = normalize(locator.text.highlight ?: (element as? Content.TextualElement)?.text.orEmpty())
                if (text.isNotEmpty() && matches(text, target)) return locator
            }
            val p = locator.locations.progression
            if (byProgression == null && progression != null && p != null && p >= progression - 1e-6) {
                byProgression = locator
                if (target == null) break
            }
        }
        return byProgression ?: from
    }

    /** Readium splits text by elements, the page by visible block; compare their beginnings. */
    internal fun matches(element: String, visible: String): Boolean {
        val n = minOf(PREFIX, element.length, visible.length)
        if (n < 8 && element != visible) return false
        return element.regionMatches(0, visible, 0, n)
    }

    internal fun normalize(text: String): String = text.replace(Regex("\\s+"), " ").trim()
}
