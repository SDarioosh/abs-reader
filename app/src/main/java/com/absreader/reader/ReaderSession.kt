package com.absreader.reader

import com.absreader.data.BookFormat
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import javax.inject.Inject
import javax.inject.Singleton

/** An opened publication. Lives outside the activity so rotation doesn't reopen the file. */
class ReaderSession(
    val accountId: String,
    val itemId: String,
    val title: String,
    val format: BookFormat,
    val publication: Publication,
    val positions: List<Locator>,
    @Volatile var lastLocator: Locator?,
    /** OPF spine for CFIs (EPUB); the reading order for other formats. */
    val spine: EpubSpine = EpubSpine.fromReadingOrder(publication),
) {
    fun close() = publication.close()

    private val toc: List<org.readium.r2.shared.publication.Link> by lazy {
        fun flatten(links: List<org.readium.r2.shared.publication.Link>): List<org.readium.r2.shared.publication.Link> =
            links.flatMap { listOf(it) + flatten(it.children) }
        flatten(publication.tableOfContents)
    }

    /** Title of the chapter containing [locator], from the locator or the table of contents. */
    fun chapterTitle(locator: Locator): String? =
        locator.title ?: toc.lastOrNull { it.url().removeFragment().isEquivalent(locator.href.removeFragment()) }?.title
}

@Singleton
class ReaderSessions @Inject constructor() {
    @Volatile
    var current: ReaderSession? = null
        private set

    fun get(accountId: String, itemId: String): ReaderSession? =
        current?.takeIf { it.accountId == accountId && it.itemId == itemId }

    fun set(session: ReaderSession) {
        current?.takeIf { it !== session }?.close()
        current = session
    }

    fun close(session: ReaderSession) {
        if (current === session) {
            session.close()
            current = null
        }
    }
}
