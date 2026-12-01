package com.absreader.reader

import com.absreader.data.BookFormat
import com.absreader.data.db.ProgressEntity
import com.absreader.sync.abs.EbookLocationCodec
import org.json.JSONObject
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import kotlin.math.abs

/** Translates stored progress into a Readium locator, and Readium locators into ABS locations. */
object LocatorResolver {

    fun initialLocator(
        publication: Publication,
        format: BookFormat,
        positions: List<Locator>,
        progress: ProgressEntity?,
        /** The OPF spine; CFI indexes count its non-linear items. Defaults to the reading order. */
        spine: EpubSpine = EpubSpine.fromReadingOrder(publication),
    ): Locator? {
        if (progress == null) return null
        progress.locatorJson?.let { json ->
            runCatching { Locator.fromJSON(JSONObject(json)) }.getOrNull()?.let { return it }
        }
        if (progress.isFinished && progress.progress >= 1.0) return positions.lastOrNull()
        if (positions.isEmpty()) return null
        return when (format) {
            BookFormat.Epub -> {
                val href = chapterHref(publication, spine, progress.ebookLocation)
                val inChapter = href?.let { h -> positions.filter { it.href.isEquivalent(h) } }.orEmpty()
                when {
                    inChapter.isEmpty() -> nearest(positions, progress.progress)
                    progress.progress <= 0.0 -> inChapter.first()
                    else -> nearest(inChapter, progress.progress)
                }
            }
            BookFormat.Pdf, BookFormat.Cbz -> {
                EbookLocationCodec.pdfPage(progress.ebookLocation)?.let { positions.getOrNull(it - 1) }
                    ?: nearest(positions, progress.progress)
            }
        }
    }

    /**
     * The reading-order resource a CFI points at. The id assertion wins over the index when it names
     * a spine item. A CFI into a non-linear item (cover, notes) opens the next item that Readium shows.
     * Null when the CFI is missing, malformed or past the end of the spine.
     */
    private fun chapterHref(publication: Publication, spine: EpubSpine, cfi: String?): org.readium.r2.shared.util.Url? {
        val index = EbookLocationCodec.spineIdref(cfi)?.let { id -> spine.idrefs.indexOf(id).takeIf { it >= 0 } }
            ?: EbookLocationCodec.spineIndex(cfi)
            ?: return null
        if (index !in 0 until spine.size) return null
        return (index until spine.size).asSequence()
            .mapNotNull { i -> publication.readingOrder.firstOrNull { it.url().isEquivalent(spine.hrefs[i]) }?.url() }
            .firstOrNull()
    }

    /** The epub.js CFI for [locator], numbered by the OPF spine. Null if its resource isn't in the spine. */
    fun cfiFor(publication: Publication, spine: EpubSpine, locator: Locator, elementPath: String?): String? {
        val index = spine.indexOf(locator.href).takeIf { it >= 0 } ?: return null
        return EbookLocationCodec.buildCfi(index, elementPath, spine.idrefs.getOrNull(index))
    }

    /**
     * True when [b] is the place [a] already describes (same resource and page). Used to ignore the
     * navigator reporting where a book opened: that isn't the reader moving, and saving it would
     * stamp an old position as a fresh local edit. A null [a] (book never opened) matches the start.
     */
    fun samePlace(a: Locator?, b: Locator): Boolean {
        if (a == null) {
            val total = b.locations.totalProgression
            return (total != null && total <= 0.0) || b.locations.position == 1
        }
        if (!a.href.removeFragment().isEquivalent(b.href.removeFragment())) return false
        val pa = a.locations.position
        val pb = b.locations.position
        if (pa != null && pb != null) return pa == pb
        val ta = a.locations.totalProgression ?: a.locations.progression ?: return false
        val tb = b.locations.totalProgression ?: b.locations.progression ?: return false
        return abs(ta - tb) < 0.0005
    }

    private fun nearest(positions: List<Locator>, progression: Double): Locator =
        positions.minBy { abs((it.locations.totalProgression ?: 0.0) - progression) }

    fun spineIndex(publication: Publication, locator: Locator): Int =
        publication.readingOrder.indexOfFirst { it.url().isEquivalent(locator.href) }

    /** ABS location for a non-EPUB locator: the 1-based page. */
    fun pageLocation(locator: Locator): String? {
        val page = locator.locations.position
            ?: locator.locations.fragments.firstNotNullOfOrNull { f -> f.removePrefix("page=").toIntOrNull() }
        return page?.let(EbookLocationCodec::pdfLocation)
    }
}
