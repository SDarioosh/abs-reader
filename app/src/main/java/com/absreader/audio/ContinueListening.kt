package com.absreader.audio

import com.absreader.data.db.ListeningWithBook
import com.absreader.sync.abs.AbsMediaProgress

/** What goes on the home screen's "Continue listening" row. Pure, for tests. */
object ContinueListening {
    const val LIMIT = 20

    /**
     * Audiobooks with a position that aren't finished, the most recently listened first (on this
     * device or another), at most [limit].
     */
    fun order(rows: List<ListeningWithBook>, limit: Int = LIMIT): List<ListeningWithBook> =
        rows.asSequence()
            .filter { !it.isFinished && it.currentTime > 0 && (it.duration <= 0 || it.currentTime < it.duration) }
            .sortedWith(compareByDescending<ListeningWithBook> { maxOf(it.localUpdatedAt, it.remoteUpdatedAt) }.thenBy { it.title.lowercase() })
            .take(limit)
            .toList()

    /**
     * Items of the server's progress list that belong on the row, newest first, at most [limit]:
     * the row needs their titles. The server's one finished flag may be the ebook's, which doesn't
     * finish the audiobook ([ListeningMerge.finished]).
     */
    fun fromServer(all: List<AbsMediaProgress>, limit: Int = LIMIT): List<String> =
        all.asSequence()
            .filter { ListeningMerge.hasListening(it) && !ListeningMerge.finished(it) && it.currentTime > 0 }
            .sortedByDescending { it.lastUpdate }
            .take(limit)
            .map { it.libraryItemId }
            .toList()
}
