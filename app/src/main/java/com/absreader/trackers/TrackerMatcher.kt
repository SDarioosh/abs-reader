package com.absreader.trackers

import com.absreader.data.db.ListeningEntity
import com.absreader.data.db.ProgressEntity
import java.text.Normalizer

/** Decides whether a tracker's book is the same as ours, strictly enough to link without asking. */
object TrackerMatcher {
    fun normalizeTitle(title: String): String {
        val main = title.substringBefore(':').substringBefore(" - ").substringBefore(" (")
        return fold(main).split(' ').filter { it.isNotEmpty() }
            .dropWhile { it in ARTICLES }.joinToString(" ")
    }

    private fun lastNames(authors: String?): Set<String> =
        authors.orEmpty().split(',', '&', ';').map { it.replace(" and ", ",") }.flatMap { it.split(',') }
            .mapNotNull { fold(it).split(' ').lastOrNull { part -> part.length > 1 } }
            .toSet()

    private fun fold(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .lowercase().replace('&', ' ').replace(Regex("[^a-z0-9 ]+"), " ").replace(Regex("\\s+"), " ").trim()

    fun isSameBook(title: String, author: String?, candidate: TrackerBook): Boolean {
        if (normalizeTitle(title) != normalizeTitle(candidate.title)) return false
        val ours = lastNames(author)
        val theirs = lastNames(candidate.author)
        // Without authors on both sides a title match alone is too weak for common titles.
        if (ours.isEmpty() || theirs.isEmpty()) return false
        return ours.intersect(theirs).isNotEmpty()
    }

    fun best(title: String, author: String?, candidates: List<TrackerBook>): TrackerBook? =
        candidates.firstOrNull { isSameBook(title, author, it) }

    /** Push only on a status change or at least a 1% move, so page turns don't spam the tracker. */
    fun needsPush(status: ReadingStatus, progress: Double, lastStatus: String?, lastProgress: Double?): Boolean {
        if (lastStatus != status.name) return true
        if (status != ReadingStatus.Reading) return false
        return lastProgress == null || kotlin.math.abs(progress - lastProgress) >= 0.01
    }

    fun statusFor(progress: Double, finished: Boolean): ReadingStatus? = when {
        finished -> ReadingStatus.Read
        progress > 0.0 -> ReadingStatus.Reading
        else -> null
    }

    /**
     * Whether a book was listened to more recently than it was read; false when it was only read.
     * A side that never got anywhere (no position) doesn't count.
     */
    fun listenedLast(reading: ProgressEntity?, listening: ListeningEntity?): Boolean {
        val listened = listening?.takeIf { statusFor(it.progress, it.isFinished) != null } ?: return false
        val read = reading?.takeIf { statusFor(it.progress, it.isFinished) != null } ?: return true
        // A position that came from the server has only the server's time.
        val readAt = read.localUpdatedAt.takeIf { it > 0 } ?: read.remoteUpdatedAt
        return listened.localUpdatedAt >= readAt
    }

    private val ARTICLES = setOf("the", "a", "an")
}
