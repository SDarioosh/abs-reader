package com.absreader.reader

import com.absreader.data.BookFormat
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import javax.inject.Inject
import javax.inject.Singleton

/** An opened publication. Lives outside the activity so rotation doesn't reopen the file. */
open class ReaderSession(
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
    open fun close() = publication.close()

    private val toc: List<org.readium.r2.shared.publication.Link> by lazy {
        fun flatten(links: List<org.readium.r2.shared.publication.Link>): List<org.readium.r2.shared.publication.Link> =
            links.flatMap { listOf(it) + flatten(it.children) }
        flatten(publication.tableOfContents)
    }

    /** Title of the chapter containing [locator], from the locator or the table of contents. */
    fun chapterTitle(locator: Locator): String? =
        locator.title ?: toc.lastOrNull { it.url().removeFragment().isEquivalent(locator.href.removeFragment()) }?.title
}

/**
 * Open publications, shared by everything using them: each reader screen and read-aloud. A
 * publication is closed when its last user releases it, so opening a second book (e.g. from the
 * widget, with a reader already in the back stack) no longer closes the first one under its
 * reader, and a book kept open for read-aloud is closed when speech stops.
 */
@Singleton
class ReaderSessions @Inject constructor() {
    private class Entry(val session: ReaderSession, var users: Int)

    private val open = LinkedHashMap<String, Entry>()

    private fun key(accountId: String, itemId: String) = "$accountId|$itemId"

    @Synchronized
    fun get(accountId: String, itemId: String): ReaderSession? = open[key(accountId, itemId)]?.session

    /** Any open session for [itemId], used to restore a reader after rotation. */
    @Synchronized
    fun findByItem(itemId: String): ReaderSession? = open.values.lastOrNull { it.session.itemId == itemId }?.session

    /**
     * Registers a user of [session] and returns the session to use: if the same book was opened
     * concurrently, the one already registered wins and [session] is closed.
     */
    @Synchronized
    fun acquire(session: ReaderSession): ReaderSession {
        val k = key(session.accountId, session.itemId)
        val existing = open[k]
        if (existing != null) {
            existing.users++
            if (existing.session !== session) session.close()
            return existing.session
        }
        open[k] = Entry(session, 1)
        return session
    }

    @Synchronized
    fun release(session: ReaderSession) {
        val k = key(session.accountId, session.itemId)
        val entry = open[k]?.takeIf { it.session === session } ?: return
        entry.users--
        if (entry.users <= 0) {
            open.remove(k)
            session.close()
        }
    }
}
