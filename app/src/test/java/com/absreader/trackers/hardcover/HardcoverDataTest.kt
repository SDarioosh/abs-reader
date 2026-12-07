package com.absreader.trackers.hardcover

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** Response parsing and request building for the Hardcover features beyond progress sync. */
class HardcoverDataTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test fun `parses your entry with rating review and reads`() {
        val e = HardcoverData.entry(
            obj(
                """{"id":5,"status_id":3,"rating":"4.5","review_markdown":"Loved it","review_raw":"old","review_has_spoilers":true,
                   "user_book_reads":[{"id":9,"started_at":"2026-02-01","finished_at":null,"progress_pages":120},
                                      {"id":8,"started_at":"2025-01-03","finished_at":"2025-01-20","progress_pages":300},
                                      {"id":7,"started_at":null,"finished_at":"2024-06-01"}]}""",
            ),
        )!!
        assertEquals(5, e.userBookId)
        assertEquals(3, e.statusId)
        assertEquals(4.5, e.rating!!, 0.0)
        assertEquals("Loved it", e.review)
        assertTrue(e.reviewHasSpoilers)
        assertEquals(2, e.timesRead)
        assertEquals(LocalDate.of(2025, 1, 20), e.lastFinished)
        assertEquals(LocalDate.of(2026, 2, 1), e.reads.first { it.finishedAt == null }.startedAt)
    }

    @Test fun `an unrated entry has no rating and falls back to the raw review`() {
        val e = HardcoverData.entry(obj("""{"id":5,"status_id":1,"rating":null,"review_raw":"Short","user_book_reads":[]}"""))!!
        assertNull(e.rating)
        assertEquals("Short", e.review)
        assertFalse(e.reviewHasSpoilers)
        assertEquals(0, e.timesRead)
    }

    @Test fun `rating input rounds to half stars and only sends a review when there is one`() {
        val today = LocalDate.of(2026, 12, 7)
        val onlyRating = HardcoverData.ratingInput(4.3, null, spoilers = true, today = today)
        assertEquals(JsonPrimitive(4.5), onlyRating["rating"])
        assertFalse("review_markdown" in onlyRating)
        assertFalse("review_has_spoilers" in onlyRating)

        val withReview = HardcoverData.ratingInput(5.0, "  Great  ", spoilers = true, today = today)
        assertEquals(JsonPrimitive("Great"), withReview["review_markdown"])
        assertEquals(JsonPrimitive(true), withReview["review_has_spoilers"])
        assertEquals(JsonPrimitive("2026-12-07"), withReview["reviewed_at"])

        // Null leaves a part as it is; 0 and an empty review remove them.
        val kept = HardcoverData.ratingInput(null, null, spoilers = false, today = today)
        assertFalse("rating" in kept)
        assertFalse("review_markdown" in kept)

        val cleared = HardcoverData.ratingInput(RatingUpdate.CLEAR_RATING, "   ", spoilers = true, today = today)
        assertEquals(JsonNull, cleared["rating"])
        assertEquals(JsonNull, cleared["review_markdown"])
        assertEquals(JsonPrimitive(false), cleared["review_has_spoilers"])
        assertEquals(JsonNull, cleared["reviewed_at"])

        assertEquals(0.5, HardcoverData.roundRating(0.1), 0.0)
        assertEquals(5.0, HardcoverData.roundRating(7.0), 0.0)
        assertEquals(3.0, HardcoverData.roundRating(2.9), 0.0)
    }

    @Test fun `a rating update holds only what the dialog changed`() {
        // Nothing touched: nothing to send.
        assertNull(RatingUpdate.of(4.0, "Good", false, 4.0, "Good", false))
        assertNull(RatingUpdate.of(null, null, false, null, "  ", true))
        // Stars untouched (perhaps the current rating never loaded), review written: rating kept.
        assertEquals(RatingUpdate(null, "Loved it", false), RatingUpdate.of(null, null, false, null, " Loved it ", false))
        // Stars cleared: the rating is removed; review untouched: kept.
        assertEquals(RatingUpdate(RatingUpdate.CLEAR_RATING, null, false), RatingUpdate.of(4.0, "Good", false, null, "Good", false))
        // Review emptied: removed.
        assertEquals(RatingUpdate(null, "", false), RatingUpdate.of(4.0, "Good", false, 4.0, "", false))
        // Only the spoiler box changed: the review is sent again with it.
        assertEquals(RatingUpdate(null, "Good", true), RatingUpdate.of(4.0, "Good", false, 4.0, "Good", true))
        assertEquals(RatingUpdate(3.5, null, false), RatingUpdate.of(4.0, null, false, 3.5, null, false))
    }

    @Test fun `parses catalog details with genres moods and series`() {
        val d = HardcoverData.details(
            obj(
                """{"id":1,"title":"Dune","description":" Spice. ","rating":4.2183,"ratings_count":5120,"release_year":1965,"pages":604,
                   "cached_tags":{"Genre":[{"tag":"Science Fiction","count":90},{"tag":"Classics"},{"tag":"Science Fiction"}],
                                  "Mood":[{"tag":"adventurous"}],"Content Warning":[{"tag":"Violence"}]},
                   "book_series":[{"position":1,"series":{"id":3,"name":"Dune","books_count":6}},{"position":null,"series":null}]}""",
            ),
        )!!
        assertEquals("Spice.", d.description)
        assertEquals(listOf("Science Fiction", "Classics"), d.genres)
        assertEquals(listOf("adventurous"), d.moods)
        assertEquals(1, d.series.size)
        assertEquals(1.0, d.series.single().position!!, 0.0)
        assertEquals(6, d.series.single().booksCount)
        assertEquals(5120, d.ratingsCount)
    }

    @Test fun `lists for a book map list ids to their entries`() {
        val l = HardcoverData.listsFor(
            obj("""{"lists":[{"id":1,"name":"Favorites","books_count":12},{"id":2,"name":"2026","books_count":3}],
                   "list_books":[{"id":77,"list_id":2}]}"""),
        )
        assertEquals(listOf("Favorites", "2026"), l.lists.map { it.name })
        assertEquals(mapOf(2 to 77), l.listBookIds)
    }

    @Test fun `highlights become quotes and notes`() {
        assertEquals(JournalEntry("quote", "It is by will alone"), JournalEntry.of("  It is by will alone ", null))
        assertEquals(JournalEntry("note", "“Fear is the mind-killer.”\n\nGood line"), JournalEntry.of("Fear is the mind-killer.", "Good line"))
        assertEquals(JournalEntry("note", "Only a thought"), JournalEntry.of(null, "Only a thought"))
        assertNull(JournalEntry.of(" ", ""))
    }

    @Test fun `journal input carries book privacy and an empty tag list`() {
        val input = HardcoverData.journalInput(10, 20, JournalEntry("quote", "Q"), JournalPrivacy.Private)
        assertEquals(JsonPrimitive(10), input["book_id"])
        assertEquals(JsonPrimitive(20), input["edition_id"])
        assertEquals(JsonPrimitive("quote"), input["event"])
        assertEquals(JsonPrimitive("Q"), input["entry"])
        assertEquals(JsonPrimitive(3), input["privacy_setting_id"])
        assertEquals(JsonArray(emptyList()), input["tags"])
        assertFalse("edition_id" in HardcoverData.journalInput(10, null, JournalEntry("note", "N"), JournalPrivacy.Public))
    }

    @Test fun `journal errors are joined and empty ones ignored`() {
        assertEquals("a; b", HardcoverData.journalErrors(obj("""{"id":null,"errors":["a","","b"]}""")))
        assertNull(HardcoverData.journalErrors(obj("""{"id":4,"errors":[]}""")))
        assertNull(HardcoverData.journalErrors(obj("""{"id":4,"errors":null}""")))
    }

    @Test fun `shelf books read cached contributors and image`() {
        val b = HardcoverData.shelfBook(
            obj(
                """{"id":3,"status_id":1,"date_added":"2026-03-04",
                   "book":{"id":42,"title":"Piranesi","pages":272,"release_year":2020,
                           "cached_contributors":[{"author":{"name":"Susanna Clarke"},"contribution":null}],
                           "cached_image":{"url":"https://assets.hardcover.app/p.jpg","width":400}}}""",
            ),
        )!!
        assertEquals("42", b.book.remoteId)
        assertEquals("Susanna Clarke", b.book.author)
        assertEquals("https://assets.hardcover.app/p.jpg", b.book.coverUrl)
        assertEquals(LocalDate.of(2026, 3, 4), b.dateAdded)
        assertNull(HardcoverData.imageUrl(obj("""{"url":"not-a-url"}""")))
    }

    @Test fun `finished reads take pages from the edition then the book`() {
        val fromEdition = HardcoverData.finishedRead(
            obj("""{"finished_at":"2026-05-02","progress_pages":10,"edition":{"pages":350},
                    "user_book":{"rating":4,"book":{"id":1,"title":"A","pages":300}}}"""),
        )!!
        assertEquals(350, fromEdition.pages)
        assertEquals(4.0, fromEdition.rating!!, 0.0)
        val fromBook = HardcoverData.finishedRead(
            obj("""{"finished_at":"2026-05-02","edition":null,"user_book":{"rating":null,"book":{"id":1,"title":"A","pages":300}}}"""),
        )!!
        assertEquals(300, fromBook.pages)
        assertNull(fromBook.rating)
        assertNull(HardcoverData.finishedRead(obj("""{"finished_at":null,"user_book":{"book":{"id":1,"title":"A"}}}""")))
    }

    @Test fun `counts need every shelf and average rating is optional`() {
        val c = HardcoverData.counts(
            obj("""{"want":{"aggregate":{"count":40}},"reading":{"aggregate":{"count":2}},"read":{"aggregate":{"count":118}},
                   "rated":{"aggregate":{"count":90,"avg":{"rating":3.87}}}}"""),
        )!!
        assertEquals(40, c.wantToRead)
        assertEquals(118, c.read)
        assertEquals(3.87, c.averageRating!!, 1e-9)
        assertNull(HardcoverData.counts(obj("""{"want":{"aggregate":{"count":40}}}""")))
    }

    @Test fun `stats sum pages and count books per month`() {
        fun read(month: Int, pages: Int?) = HardcoverFinishedRead(
            com.absreader.trackers.TrackerBook("1", "A"), LocalDate.of(2026, month, 10), pages, null,
        )
        val stats = HardcoverStats(
            "me", 2026, emptyList(), listOf(read(1, 300), read(1, null), read(3, 120)), null, emptyList(),
        )
        assertEquals(3, stats.booksThisYear)
        assertEquals(420, stats.pagesThisYear)
        assertEquals(listOf(2, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0), stats.perMonth)
    }

    @Test fun `goals report progress as a fraction and a unit`() {
        val g = HardcoverData.goal(
            obj("""{"id":1,"goal":30,"metric":"book","progress":"12","start_date":"2026-01-01","end_date":"2026-12-31","description":"2026 Reading Goal"}"""),
        )!!
        assertEquals(0.4f, g.fraction, 1e-6f)
        assertEquals("books", g.unit)
        assertEquals("pages", g.copy(metric = "pages").unit)
        assertEquals(1f, g.copy(progress = 45.0).fraction, 0f)
    }

    @Test fun `missing scope answers say which permission`() {
        assertEquals("read:goals", HardcoverParsing.missingScope(obj("""{"error":"insufficient_scope","error_description":"Missing scopes: read:goals","scope":"read:goals"}""")))
        assertEquals("write:library write:reviews", HardcoverParsing.missingScope(obj("""{"error":"insufficient_scope","error_description":"Missing scopes: write:library write:reviews"}""")))
        assertNull(HardcoverParsing.missingScope(obj("""{"error":"forbidden"}""")))
        assertNull(HardcoverParsing.missingScope(null))
    }

    @Test fun `a finished read keeps its start date and falls back to today`() {
        val kept = HardcoverParsing.finishedReadInput("2026-12-07", LocalDate.of(2026, 11, 2), editionId = 5, pages = 300)
        assertEquals(JsonPrimitive("2026-12-07"), kept["finished_at"])
        assertEquals(JsonPrimitive("2026-11-02"), kept["started_at"])
        assertEquals(JsonPrimitive(300), kept["progress_pages"])
        assertEquals(JsonPrimitive(5), kept["edition_id"])
        val fresh = HardcoverParsing.finishedReadInput("2026-12-07", null, editionId = null, pages = 0)
        assertEquals(JsonPrimitive("2026-12-07"), fresh["started_at"])
        assertFalse("progress_pages" in fresh)
        assertFalse("edition_id" in fresh)
    }

    @Test fun `journal positions use pages like Hardcover's own quotes`() {
        val p = HardcoverData.journalPosition(0.2637, 416)!!
        assertEquals(JsonPrimitive("pages"), p["type"])
        assertEquals(JsonPrimitive(110), p["value"])
        assertEquals(26.37, (p["percent"] as JsonPrimitive).content.toDouble(), 1e-9)
        assertEquals(JsonPrimitive(416), p["possible"])
        // The first and last pages, and nothing without a page count.
        assertEquals(JsonPrimitive(1), HardcoverData.journalPosition(0.0, 300)!!["value"])
        assertEquals(JsonPrimitive(300), HardcoverData.journalPosition(1.4, 300)!!["value"])
        assertNull(HardcoverData.journalPosition(0.5, null))
        assertNull(HardcoverData.journalPosition(0.5, 0))

        val input = HardcoverData.journalInput(10, null, JournalEntry("quote", "Q"), JournalPrivacy.Private, p)
        assertEquals(p, (input["metadata"] as JsonObject)["position"])
        assertFalse("metadata" in HardcoverData.journalInput(10, null, JournalEntry("quote", "Q"), JournalPrivacy.Private))
    }
}
