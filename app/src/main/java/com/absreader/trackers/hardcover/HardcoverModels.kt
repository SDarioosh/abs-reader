package com.absreader.trackers.hardcover

import com.absreader.trackers.TrackerBook
import java.time.LocalDate

/** One read of a book (Hardcover keeps one per read-through, so rereads are separate). */
data class HardcoverRead(
    val id: Int,
    val startedAt: LocalDate?,
    val finishedAt: LocalDate?,
    val progressPages: Int?,
)

/** The signed-in user's entry for a book: shelf, rating, review and reads. */
data class HardcoverEntry(
    val userBookId: Int,
    val statusId: Int,
    /** 0.5 to 5 in half stars; null when not rated. */
    val rating: Double?,
    val review: String?,
    val reviewHasSpoilers: Boolean,
    /** Newest first. */
    val reads: List<HardcoverRead>,
) {
    val timesRead: Int get() = reads.count { it.finishedAt != null }
    val lastFinished: LocalDate? get() = reads.mapNotNull { it.finishedAt }.maxOrNull()
}

/**
 * What a rating dialog changed, to queue for Hardcover. Each part is null when it's left as it is,
 * so a review written with the stars untouched doesn't clear a rating the dialog never showed.
 */
data class RatingUpdate(
    /** Half stars; [CLEAR_RATING] removes the rating; null keeps it. */
    val rating: Double?,
    /** The review; empty removes it; null keeps it. */
    val review: String?,
    val spoilers: Boolean,
) {
    companion object {
        /** Hardcover's ratings start at half a star, so 0 can stand for "no rating". */
        const val CLEAR_RATING = 0.0

        /**
         * Compares what the user picked with what the dialog first showed. Returns null when nothing
         * changed.
         */
        fun of(
            shownRating: Double?, shownReview: String?, shownSpoilers: Boolean,
            rating: Double?, review: String?, spoilers: Boolean,
        ): RatingUpdate? {
            val newRating = when {
                rating == shownRating -> null
                rating == null -> CLEAR_RATING
                else -> rating
            }
            val text = review?.trim().orEmpty()
            val before = shownReview?.trim().orEmpty()
            val newReview = when {
                text == before && (text.isEmpty() || spoilers == shownSpoilers) -> null
                else -> text
            }
            if (newRating == null && newReview == null) return null
            return RatingUpdate(newRating, newReview, spoilers)
        }
    }
}

data class HardcoverSeries(val id: Int, val name: String, val position: Double?, val booksCount: Int?)

/** Catalog details shown on the book page. */
data class HardcoverBookDetails(
    val bookId: Int,
    val title: String?,
    val description: String?,
    /** Community average, 0 to 5. */
    val rating: Double?,
    val ratingsCount: Int,
    val releaseYear: Int?,
    val pages: Int?,
    val genres: List<String>,
    val moods: List<String>,
    val series: List<HardcoverSeries>,
)

data class HardcoverList(val id: Int, val name: String, val booksCount: Int)

/** The user's lists, and which of them hold the book ([listBookIds] maps list id to entry id). */
data class HardcoverListsForBook(val lists: List<HardcoverList>, val listBookIds: Map<Int, Int>)

data class HardcoverGoal(
    val id: Int,
    val goal: Int,
    /** "book" or "page" as Hardcover stores it. */
    val metric: String,
    val progress: Double,
    val startDate: LocalDate?,
    val endDate: LocalDate?,
    val description: String?,
) {
    val fraction: Float get() = if (goal <= 0) 0f else (progress / goal).toFloat().coerceIn(0f, 1f)
    val unit: String get() = if (metric.startsWith("page")) "pages" else "books"
}

/** A book on one of the user's Hardcover shelves. */
data class HardcoverShelfBook(
    val userBookId: Int,
    val statusId: Int,
    val book: TrackerBook,
    val dateAdded: LocalDate?,
)

/** A read finished in the stats period. */
data class HardcoverFinishedRead(
    val book: TrackerBook,
    val finishedAt: LocalDate,
    val pages: Int?,
    val rating: Double?,
)

data class HardcoverCounts(
    val wantToRead: Int,
    val reading: Int,
    val read: Int,
    val rated: Int,
    val averageRating: Double?,
)

/** Everything the Stats screen shows, all from Hardcover so it matches on every device. */
data class HardcoverStats(
    val username: String?,
    val year: Int,
    val goals: List<HardcoverGoal>,
    /** Reads finished this year, newest first. */
    val finishedThisYear: List<HardcoverFinishedRead>,
    /** Null if Hardcover wouldn't count the shelves. */
    val counts: HardcoverCounts?,
    val currentlyReading: List<HardcoverShelfBook>,
    /** Parts that couldn't load (e.g. a permission the connection lacks), to show under the stats. */
    val problems: List<String> = emptyList(),
) {
    val booksThisYear: Int get() = finishedThisYear.size
    val pagesThisYear: Int get() = finishedThisYear.sumOf { it.pages ?: 0 }

    /** Books finished in each month of [year], January first. */
    val perMonth: List<Int> get() = (1..12).map { m -> finishedThisYear.count { it.finishedAt.monthValue == m } }
}

/** Where a journal entry is visible on Hardcover (its privacy setting ids). */
enum class JournalPrivacy(val id: Int, val label: String) {
    Public(1, "Everyone"),
    Followers(2, "People who follow you"),
    Private(3, "Only you"),
}

/** Whether new highlights are posted to the Hardcover reading journal. */
enum class JournalMode(val label: String) { Off("Off"), Ask("Ask each time"), Always("Always") }
