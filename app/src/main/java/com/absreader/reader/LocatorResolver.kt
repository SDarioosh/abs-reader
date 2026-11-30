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
    ): Locator? {
        if (progress == null) return null
        progress.locatorJson?.let { json ->
            runCatching { Locator.fromJSON(JSONObject(json)) }.getOrNull()?.let { return it }
        }
        if (progress.isFinished && progress.progress >= 1.0) return positions.lastOrNull()
        if (positions.isEmpty()) return null
        return when (format) {
            BookFormat.Epub -> {
                val spine = EbookLocationCodec.spineIndex(progress.ebookLocation)
                val href = spine?.let { publication.readingOrder.getOrNull(it)?.url() }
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
