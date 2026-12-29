package com.absreader.audio

import com.absreader.data.db.ListeningWithBook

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
}
