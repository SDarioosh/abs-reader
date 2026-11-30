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
) {
    fun close() = publication.close()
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
