package com.absreader.trackers.hardcover

import com.absreader.trackers.TrackerBook
import com.absreader.trackers.TrackerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hardcover features beyond progress sync: ratings and reviews, the reading journal, shelves,
 * lists, goals, catalog details and the stats screen. Each call needs its own permission
 * (scope), so a connection that lacks one fails only that feature, with [TrackerException.MissingScope].
 */
@Singleton
class HardcoverService @Inject constructor(private val hardcover: HardcoverTracker) {

    suspend fun isConnected() = hardcover.isConnected()

    // region Your entry: shelf, rating, review, reads

    suspend fun entry(bookId: Int): HardcoverEntry? {
        val data = hardcover.graphql(ENTRY, buildJsonObject { put("u", hardcover.userId()); put("b", bookId) })
        return (data.obj("user_books") as? JsonArray)?.firstOrNull()?.let { HardcoverData.entry(it as? JsonObject) }
    }

    /** Puts the book on a shelf, adding it to the library first if needed. Returns the entry id. */
    suspend fun setStatus(bookId: Int, editionId: Int?, statusId: Int): Int {
        val existing = entry(bookId) ?: return with(hardcover) {
            graphql(
                INSERT_USER_BOOK,
                buildJsonObject {
                    put("o", buildJsonObject {
                        put("book_id", bookId)
                        put("status_id", statusId)
                        editionId?.let { put("edition_id", it) }
                    })
                },
            ).mutationResult("insert_user_book").int("id") ?: throw TrackerException.Failed("Hardcover didn't add the book.")
        }
        with(hardcover) {
            if (existing.statusId != statusId) {
                graphql(UPDATE_USER_BOOK, buildJsonObject {
                    put("id", existing.userBookId)
                    put("o", buildJsonObject { put("status_id", statusId) })
                }).mutationResult("update_user_book")
            }
        }
        return existing.userBookId
    }

    /**
     * Sets the rating and the review as [RatingUpdate] describes them: null leaves a part as it is
     * (so rating alone doesn't need the reviews permission), [RatingUpdate.CLEAR_RATING] and an empty
     * review remove them.
     */
    suspend fun rate(userBookId: Int, rating: Double?, review: String?, spoilers: Boolean, today: LocalDate = LocalDate.now()) {
        with(hardcover) {
            graphql(UPDATE_USER_BOOK, buildJsonObject {
                put("id", userBookId)
                put("o", HardcoverData.ratingInput(rating, review, spoilers, today))
            }).mutationResult("update_user_book")
        }
    }

    // endregion

    // region Catalog details

    private val detailsCache = LinkedHashMap<Int, Pair<Long, HardcoverBookDetails>>()
    private val detailsLock = Mutex()

    /** Cached for an hour: descriptions, genres and series rarely change. */
    suspend fun details(bookId: Int, now: Long = System.currentTimeMillis()): HardcoverBookDetails? {
        detailsLock.withLock { detailsCache[bookId]?.takeIf { now - it.first < DETAILS_TTL_MS }?.let { return it.second } }
        val data = hardcover.graphql(DETAILS, buildJsonObject { put("id", bookId) })
        val details = HardcoverData.details(data.obj("books_by_pk") as? JsonObject) ?: return null
        detailsLock.withLock {
            detailsCache[bookId] = now to details
            while (detailsCache.size > 50) detailsCache.remove(detailsCache.keys.first())
        }
        return details
    }

    // endregion

    // region Lists

    suspend fun listsFor(bookId: Int): HardcoverListsForBook {
        val data = hardcover.graphql(LISTS, buildJsonObject { put("u", hardcover.userId()); put("b", bookId) })
        return HardcoverData.listsFor(data)
    }

    suspend fun addToList(listId: Int, bookId: Int, editionId: Int?): Int? {
        val result = hardcover.graphql(ADD_TO_LIST, buildJsonObject {
            put("o", buildJsonObject {
                put("list_id", listId)
                put("book_id", bookId)
                editionId?.let { put("edition_id", it) }
            })
        }).obj("insert_list_book") as? JsonObject
        return result?.int("id") ?: throw TrackerException.Failed("Hardcover didn't add the book to the list.")
    }

    suspend fun removeFromList(listBookId: Int) {
        hardcover.graphql(REMOVE_FROM_LIST, buildJsonObject { put("id", listBookId) })
    }

    // endregion

    // region Reading journal

    /** Posts a journal entry and returns its id. */
    /** [position] is from [HardcoverData.journalPosition]: where in the book the highlight is. */
    suspend fun postJournal(bookId: Int, editionId: Int?, entry: JournalEntry, privacy: JournalPrivacy, position: JsonObject? = null): Long {
        val result = hardcover.graphql(POST_JOURNAL, buildJsonObject {
            put("o", HardcoverData.journalInput(bookId, editionId, entry, privacy, position))
        }).obj("insert_reading_journal") as? JsonObject
        HardcoverData.journalErrors(result)?.let { throw TrackerException.Failed("Hardcover: $it") }
        return result?.int("id")?.toLong() ?: throw TrackerException.Failed("Hardcover didn't save the journal entry.")
    }

    suspend fun updateJournal(journalId: Long, entry: JournalEntry, privacy: JournalPrivacy, position: JsonObject? = null) {
        val result = hardcover.graphql(UPDATE_JOURNAL, buildJsonObject {
            put("id", journalId)
            put("o", buildJsonObject {
                put("event", entry.event)
                put("entry", entry.text)
                put("privacy_setting_id", privacy.id)
                position?.let { put("metadata", buildJsonObject { put("position", it) }) }
            })
        }).obj("update_reading_journal") as? JsonObject
        HardcoverData.journalErrors(result)?.let { throw TrackerException.Failed("Hardcover: $it") }
        // No answer means nothing was updated (the entry is gone, say): don't count the edit as sent.
        result ?: throw TrackerException.Failed("Hardcover didn't update the journal entry.")
    }

    suspend fun deleteJournal(journalId: Long) {
        hardcover.graphql(DELETE_JOURNAL, buildJsonObject { put("id", journalId) })
    }

    // endregion

    // region Shelves and stats

    suspend fun shelf(statusIds: List<Int>): List<HardcoverShelfBook> {
        val data = hardcover.graphql(SHELF, buildJsonObject {
            put("u", hardcover.userId())
            put("s", buildJsonArray { statusIds.forEach { add(JsonPrimitive(it)) } })
        })
        return (data.obj("user_books") as? JsonArray).orEmpty().mapNotNull { HardcoverData.shelfBook(it as? JsonObject) }
    }

    /** The signed-in user's id, when the stats were loaded, and the stats. */
    private var statsCache: Triple<Int, Long, HardcoverStats>? = null

    /**
     * The stats screen. Each part is a separate request, so one the connection can't make (say,
     * goals) doesn't hide the rest. Cached for a few minutes unless [refresh].
     */
    suspend fun stats(refresh: Boolean = false, today: LocalDate = LocalDate.now(), now: Long = System.currentTimeMillis()): HardcoverStats {
        val userId = hardcover.userId()
        // Another account signed in meanwhile has its own stats.
        statsCache?.takeIf { !refresh && it.first == userId && now - it.second < STATS_TTL_MS }?.let { return it.third }
        val problems = mutableListOf<String>()
        suspend fun <T> part(what: String, block: suspend () -> T): T? = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerException.Network) {
            throw e
        } catch (e: TrackerException.NotConnected) {
            throw e
        } catch (e: Exception) {
            problems += "$what: ${e.message ?: "couldn't load"}"
            null
        }
        val yearStart = today.withDayOfYear(1)
        val goals = part("Goals") {
            val data = hardcover.graphql(GOALS, buildJsonObject { put("u", userId); put("today", today.toString()) })
            (data.obj("goals") as? JsonArray).orEmpty().mapNotNull { HardcoverData.goal(it as? JsonObject) }
        }.orEmpty()
        val finished = part("Books read") {
            val data = hardcover.graphql(YEAR_READS, buildJsonObject {
                put("u", userId); put("from", yearStart.toString()); put("to", yearStart.plusYears(1).toString())
            })
            (data.obj("user_book_reads") as? JsonArray).orEmpty().mapNotNull { HardcoverData.finishedRead(it as? JsonObject) }
        }.orEmpty()
        // Shelf counts are a nice-to-have: an aggregate Hardcover won't run just hides them.
        val counts = runCatching { HardcoverData.counts(hardcover.graphql(COUNTS, buildJsonObject { put("u", userId) })) }
            .onFailure { if (it is CancellationException) throw it }.getOrNull()
        val reading = part("Currently reading") { shelf(listOf(HardcoverStatus.CURRENTLY_READING)) }.orEmpty()
        val username = runCatching { hardcover.accountName()?.removePrefix("@") }.getOrNull()
        val stats = HardcoverStats(username, today.year, goals, finished, counts, reading, problems)
        // A part that failed is asked for again next time rather than kept for minutes.
        statsCache = if (problems.isEmpty()) Triple(userId, now, stats) else null
        return stats
    }

    /** Forgets cached stats after something here changed them (a finish, a rating). */
    fun invalidateStats() {
        statsCache = null
    }

    // endregion

    private fun JsonObject.obj(key: String): JsonElement? = this[key]?.takeUnless { it is JsonNull }

    companion object {
        const val DETAILS_TTL_MS = 3_600_000L
        const val STATS_TTL_MS = 5 * 60_000L

        // Kept at most three levels deep: Hardcover limits query depth.
        internal val ENTRY = """
            query Entry(${'$'}u: Int!, ${'$'}b: Int!) {
              user_books(where: {user_id: {_eq: ${'$'}u}, book_id: {_eq: ${'$'}b}}, limit: 1) {
                id status_id rating review_markdown review_raw review_has_spoilers
                user_book_reads(order_by: {id: desc}, limit: 20) { id started_at finished_at progress_pages }
              }
            }
        """.trimIndent()

        internal val INSERT_USER_BOOK =
            """mutation AddBook(${'$'}o: UserBookCreateInput!) { insert_user_book(object: ${'$'}o) { id error } }"""

        internal val UPDATE_USER_BOOK =
            """mutation UpdateBook(${'$'}id: Int!, ${'$'}o: UserBookUpdateInput!) { update_user_book(id: ${'$'}id, object: ${'$'}o) { id error } }"""

        internal val DETAILS = """
            query Details(${'$'}id: Int!) {
              books_by_pk(id: ${'$'}id) {
                id title description rating ratings_count release_year pages cached_tags
                book_series { position series { id name books_count } }
              }
            }
        """.trimIndent()

        internal val LISTS = """
            query Lists(${'$'}u: Int!, ${'$'}b: Int!) {
              lists(where: {user_id: {_eq: ${'$'}u}}, order_by: {name: asc}, limit: 200) { id name books_count }
              list_books(where: {book_id: {_eq: ${'$'}b}, list: {user_id: {_eq: ${'$'}u}}}) { id list_id }
            }
        """.trimIndent()

        internal val ADD_TO_LIST =
            """mutation AddToList(${'$'}o: ListBookInput!) { insert_list_book(object: ${'$'}o) { id } }"""

        internal val REMOVE_FROM_LIST =
            """mutation RemoveFromList(${'$'}id: Int!) { delete_list_book(id: ${'$'}id) { id } }"""

        internal val POST_JOURNAL =
            """mutation PostJournal(${'$'}o: ReadingJournalCreateType!) { insert_reading_journal(object: ${'$'}o) { id errors } }"""

        internal val UPDATE_JOURNAL =
            """mutation EditJournal(${'$'}id: Int!, ${'$'}o: ReadingJournalUpdateType!) { update_reading_journal(id: ${'$'}id, object: ${'$'}o) { id errors } }"""

        internal val DELETE_JOURNAL =
            """mutation DeleteJournal(${'$'}id: Int!) { delete_reading_journal(id: ${'$'}id) { id } }"""

        internal val SHELF = """
            query Shelf(${'$'}u: Int!, ${'$'}s: [Int!]!) {
              user_books(where: {user_id: {_eq: ${'$'}u}, status_id: {_in: ${'$'}s}}, order_by: {date_added: desc}, limit: 300) {
                id status_id date_added
                book { id title pages release_year cached_contributors cached_image }
              }
            }
        """.trimIndent()

        internal val GOALS = """
            query Goals(${'$'}u: Int!, ${'$'}today: date!) {
              goals(where: {user_id: {_eq: ${'$'}u}, archived: {_eq: false}, start_date: {_lte: ${'$'}today}, end_date: {_gte: ${'$'}today}}, order_by: {end_date: asc}) {
                id goal metric progress start_date end_date description
              }
            }
        """.trimIndent()

        internal val YEAR_READS = """
            query YearReads(${'$'}u: Int!, ${'$'}from: date!, ${'$'}to: date!) {
              user_book_reads(where: {user_book: {user_id: {_eq: ${'$'}u}}, finished_at: {_gte: ${'$'}from, _lt: ${'$'}to}}, order_by: {finished_at: desc}, limit: 500) {
                finished_at progress_pages
                edition { pages }
                user_book { rating book { id title pages cached_contributors cached_image } }
              }
            }
        """.trimIndent()

        internal val COUNTS = """
            query Counts(${'$'}u: Int!) {
              want: user_books_aggregate(where: {user_id: {_eq: ${'$'}u}, status_id: {_eq: 1}}) { aggregate { count } }
              reading: user_books_aggregate(where: {user_id: {_eq: ${'$'}u}, status_id: {_eq: 2}}) { aggregate { count } }
              read: user_books_aggregate(where: {user_id: {_eq: ${'$'}u}, status_id: {_eq: 3}}) { aggregate { count } }
              rated: user_books_aggregate(where: {user_id: {_eq: ${'$'}u}, rating: {_is_null: false}}) { aggregate { count avg { rating } } }
            }
        """.trimIndent()
    }
}

/** What a highlight or note becomes in the reading journal. */
data class JournalEntry(val event: String, val text: String) {
    companion object {
        const val QUOTE = "quote"
        const val NOTE = "note"

        /** A plain highlight is a quote; one with a note is a note that quotes the passage. Null if empty. */
        fun of(highlight: String?, note: String?): JournalEntry? {
            val quote = highlight?.trim()?.takeIf { it.isNotEmpty() }
            val thought = note?.trim()?.takeIf { it.isNotEmpty() }
            return when {
                thought != null && quote != null -> JournalEntry(NOTE, "“$quote”\n\n$thought")
                thought != null -> JournalEntry(NOTE, thought)
                quote != null -> JournalEntry(QUOTE, quote)
                else -> null
            }
        }
    }
}

/** Response parsing and request building, pure so they can be unit tested. */
internal object HardcoverData {
    private fun JsonObject.o(key: String): JsonElement? = this[key]?.takeUnless { it is JsonNull }
    private fun JsonObject.s(key: String): String? = (o(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.i(key: String): Int? = (o(key) as? JsonPrimitive)?.let { p ->
        p.contentOrNull?.toDoubleOrNull()?.toInt()
    }
    private fun JsonObject.d(key: String): Double? = (o(key) as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
    private fun JsonObject.b(key: String): Boolean = (o(key) as? JsonPrimitive)?.contentOrNull == "true"
    private fun JsonObject.arr(key: String): List<JsonObject> = (o(key) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    fun entry(o: JsonObject?): HardcoverEntry? {
        o ?: return null
        return HardcoverEntry(
            userBookId = o.i("id") ?: return null,
            statusId = o.i("status_id") ?: 0,
            rating = o.d("rating")?.takeIf { it > 0 },
            review = (o.s("review_markdown") ?: o.s("review_raw"))?.takeIf { it.isNotBlank() },
            reviewHasSpoilers = o.b("review_has_spoilers"),
            reads = o.arr("user_book_reads").mapNotNull { HardcoverParsing.read(it) },
        )
    }

    /** `rating` is cleared with null; the review is only sent when there is one. */
    fun ratingInput(rating: Double?, review: String?, spoilers: Boolean, today: LocalDate): JsonObject = buildJsonObject {
        when {
            rating == null -> Unit
            rating <= RatingUpdate.CLEAR_RATING -> put("rating", JsonNull)
            else -> put("rating", roundRating(rating))
        }
        val text = review?.trim() ?: return@buildJsonObject
        if (text.isEmpty()) {
            put("review_markdown", JsonNull)
            put("review_has_spoilers", false)
            put("reviewed_at", JsonNull)
        } else {
            put("review_markdown", text)
            put("review_has_spoilers", spoilers)
            put("reviewed_at", today.toString())
        }
    }

    /** Hardcover takes half stars from 0.5 to 5. */
    fun roundRating(rating: Double): Double = (Math.round(rating * 2) / 2.0).coerceIn(0.5, 5.0)

    fun details(o: JsonObject?): HardcoverBookDetails? {
        o ?: return null
        val tags = o.o("cached_tags") as? JsonObject
        return HardcoverBookDetails(
            bookId = o.i("id") ?: return null,
            title = o.s("title"),
            description = o.s("description")?.trim()?.takeIf { it.isNotEmpty() },
            rating = o.d("rating")?.takeIf { it > 0 },
            ratingsCount = o.i("ratings_count") ?: 0,
            releaseYear = o.i("release_year"),
            pages = o.i("pages"),
            genres = tagNames(tags, "Genre"),
            moods = tagNames(tags, "Mood"),
            series = o.arr("book_series").mapNotNull { bs ->
                val series = bs.o("series") as? JsonObject ?: return@mapNotNull null
                HardcoverSeries(
                    id = series.i("id") ?: return@mapNotNull null,
                    name = series.s("name") ?: return@mapNotNull null,
                    position = bs.d("position"),
                    booksCount = series.i("books_count"),
                )
            }.distinctBy { it.id },
        )
    }

    /** `cached_tags` is `{ "Genre": [{ "tag": "Fantasy", ... }], "Mood": [...] }`, most used first. */
    fun tagNames(tags: JsonObject?, category: String, max: Int = 6): List<String> =
        (tags?.o(category) as? JsonArray).orEmpty().mapNotNull { t ->
            (t as? JsonObject)?.s("tag") ?: (t as? JsonPrimitive)?.contentOrNull
        }.filter { it.isNotBlank() }.distinct().take(max)

    fun listsFor(data: JsonObject): HardcoverListsForBook = HardcoverListsForBook(
        lists = data.arr("lists").mapNotNull { l ->
            HardcoverList(l.i("id") ?: return@mapNotNull null, l.s("name") ?: return@mapNotNull null, l.i("books_count") ?: 0)
        },
        listBookIds = data.arr("list_books").mapNotNull { lb ->
            val list = lb.i("list_id") ?: return@mapNotNull null
            val id = lb.i("id") ?: return@mapNotNull null
            list to id
        }.toMap(),
    )

    fun journalInput(bookId: Int, editionId: Int?, entry: JournalEntry, privacy: JournalPrivacy, position: JsonObject? = null): JsonObject =
        buildJsonObject {
            put("book_id", bookId)
            editionId?.let { put("edition_id", it) }
            put("event", entry.event)
            put("entry", entry.text)
            put("privacy_setting_id", privacy.id)
            put("tags", JsonArray(emptyList()))
            position?.let { put("metadata", buildJsonObject { put("position", it) }) }
        }

    /**
     * Where a highlight sits, as Hardcover's own quotes record it: the page, the percentage (0 to
     * 100) and the edition's page count. Null when the page count isn't known.
     */
    fun journalPosition(progression: Double, pages: Int?): JsonObject? {
        if (pages == null || pages <= 0 || progression.isNaN()) return null
        val fraction = progression.coerceIn(0.0, 1.0)
        return buildJsonObject {
            put("type", "pages")
            // The page the position falls on; the tolerance keeps exact page ends on their own page.
            put("value", kotlin.math.ceil(fraction * pages - 1e-6).toInt().coerceIn(1, pages))
            put("percent", fraction * 100)
            put("possible", pages)
        }
    }

    fun journalErrors(result: JsonObject?): String? =
        (result?.o("errors") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.filter { it.isNotBlank() }
            ?.takeIf { it.isNotEmpty() }?.joinToString("; ")

    /** A book as Hardcover's cached columns describe it. */
    fun book(o: JsonObject?): TrackerBook? {
        o ?: return null
        return TrackerBook(
            remoteId = o.i("id")?.toString() ?: return null,
            title = o.s("title") ?: return null,
            author = authors(o.o("cached_contributors")),
            coverUrl = imageUrl(o.o("cached_image")),
            pages = o.i("pages"),
            year = o.i("release_year"),
        )
    }

    fun authors(contributors: JsonElement?, max: Int = 2): String? =
        (contributors as? JsonArray)?.mapNotNull { c ->
            val o = c as? JsonObject ?: return@mapNotNull null
            (o.o("author") as? JsonObject)?.s("name") ?: o.s("name")
        }?.distinct()?.take(max)?.joinToString(", ")?.ifBlank { null }

    fun imageUrl(image: JsonElement?): String? = when (image) {
        is JsonObject -> image.s("url")
        is JsonPrimitive -> image.contentOrNull
        else -> null
    }?.takeIf { it.startsWith("http") }

    fun shelfBook(o: JsonObject?): HardcoverShelfBook? {
        o ?: return null
        return HardcoverShelfBook(
            userBookId = o.i("id") ?: return null,
            statusId = o.i("status_id") ?: return null,
            book = book(o.o("book") as? JsonObject) ?: return null,
            dateAdded = o.s("date_added")?.let(HardcoverParsing::parseDate),
        )
    }

    fun goal(o: JsonObject?): HardcoverGoal? {
        o ?: return null
        return HardcoverGoal(
            id = o.i("id") ?: return null,
            goal = o.i("goal") ?: return null,
            metric = o.s("metric") ?: "book",
            progress = o.d("progress") ?: 0.0,
            startDate = o.s("start_date")?.let(HardcoverParsing::parseDate),
            endDate = o.s("end_date")?.let(HardcoverParsing::parseDate),
            description = o.s("description")?.takeIf { it.isNotBlank() },
        )
    }

    fun finishedRead(o: JsonObject?): HardcoverFinishedRead? {
        o ?: return null
        val finished = o.s("finished_at")?.let(HardcoverParsing::parseDate) ?: return null
        val userBook = o.o("user_book") as? JsonObject
        val book = book(userBook?.o("book") as? JsonObject) ?: return null
        val pages = (o.o("edition") as? JsonObject)?.i("pages") ?: book.pages ?: o.i("progress_pages")
        return HardcoverFinishedRead(book, finished, pages?.takeIf { it > 0 }, userBook?.d("rating")?.takeIf { it > 0 })
    }

    fun counts(data: JsonObject): HardcoverCounts? {
        fun agg(alias: String): JsonObject? = (data.o(alias) as? JsonObject)?.o("aggregate") as? JsonObject
        val rated = agg("rated")
        return HardcoverCounts(
            wantToRead = agg("want")?.i("count") ?: return null,
            reading = agg("reading")?.i("count") ?: return null,
            read = agg("read")?.i("count") ?: return null,
            rated = rated?.i("count") ?: 0,
            averageRating = (rated?.o("avg") as? JsonObject)?.d("rating")?.takeIf { it > 0 },
        )
    }
}
