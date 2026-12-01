package com.absreader.trackers

import com.absreader.trackers.goodreads.GoodreadsParsing
import com.absreader.trackers.hardcover.HardcoverAuth
import com.absreader.trackers.hardcover.HardcoverParsing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackerMatcherTest {
    private fun book(title: String, author: String?) = TrackerBook("1", title, author)

    @Test fun `normalizes titles`() {
        assertEquals("hobbit", TrackerMatcher.normalizeTitle("The Hobbit: or There and Back Again"))
        assertEquals("dune messiah", TrackerMatcher.normalizeTitle("Dune Messiah (Dune Chronicles #2)"))
        assertEquals("les miserables", TrackerMatcher.normalizeTitle("Les Misérables"))
    }

    @Test fun `same title and author last name matches`() {
        assertTrue(TrackerMatcher.isSameBook("The Hobbit", "J.R.R. Tolkien", book("Hobbit", "J. R. R. Tolkien")))
        assertTrue(TrackerMatcher.isSameBook("Good Omens", "Terry Pratchett & Neil Gaiman", book("Good Omens", "Neil Gaiman, Terry Pratchett")))
    }

    @Test fun `different author or missing author does not match`() {
        assertFalse(TrackerMatcher.isSameBook("Emma", "Jane Austen", book("Emma", "Someone Else")))
        assertFalse(TrackerMatcher.isSameBook("Emma", null, book("Emma", "Jane Austen")))
        assertFalse(TrackerMatcher.isSameBook("Dune", "Frank Herbert", book("Dune Messiah", "Frank Herbert")))
    }

    @Test fun `best picks the first confident match`() {
        val candidates = listOf(book("Dune Messiah", "Frank Herbert"), book("Dune", "Frank Herbert").copy(remoteId = "2"))
        assertEquals("2", TrackerMatcher.best("Dune", "Frank Herbert", candidates)?.remoteId)
        assertNull(TrackerMatcher.best("Dune", "Brian Herbert", candidates.take(1)))
    }

    @Test fun `pushes on status change or a 1 percent move`() {
        assertTrue(TrackerMatcher.needsPush(ReadingStatus.Reading, 0.10, null, null))
        assertFalse(TrackerMatcher.needsPush(ReadingStatus.Reading, 0.105, "Reading", 0.10))
        assertTrue(TrackerMatcher.needsPush(ReadingStatus.Reading, 0.111, "Reading", 0.10))
        assertTrue(TrackerMatcher.needsPush(ReadingStatus.Read, 1.0, "Reading", 0.99))
        assertFalse(TrackerMatcher.needsPush(ReadingStatus.Read, 1.0, "Read", 0.5))
    }

    @Test fun `status follows progress`() {
        assertNull(TrackerMatcher.statusFor(0.0, false))
        assertEquals(ReadingStatus.Reading, TrackerMatcher.statusFor(0.2, false))
        assertEquals(ReadingStatus.Read, TrackerMatcher.statusFor(0.2, true))
    }
}

class HardcoverParsingTest {
    private val json = Json

    @Test fun `parses typesense search hits`() {
        val results = json.parseToJsonElement(
            """{"found":2,"hits":[
                 {"document":{"id":"427578","title":"Dune","author_names":["Frank Herbert"],"pages":412,
                  "release_year":1965,"image":{"url":"https://img/dune.jpg"}}},
                 {"document":{"title":"No id"}}]}"""
        )
        val books = HardcoverParsing.searchResults(results)
        assertEquals(1, books.size)
        assertEquals(TrackerBook("427578", "Dune", "Frank Herbert", "https://img/dune.jpg", 412, null, 1965), books.single())
    }

    @Test fun `parses an edition found by isbn`() {
        val edition = json.parseToJsonElement(
            """{"id":31,"pages":528,"book_id":427578,"title":"Dune (Deluxe)",
               "book":{"title":"Dune","pages":412,"release_year":1965,
                       "cached_contributors":[{"author":{"name":"Frank Herbert"}}],"image":{"url":"u"}}}"""
        ).jsonObject
        val book = HardcoverParsing.edition(edition)!!
        assertEquals("427578", book.remoteId)
        assertEquals("31", book.editionId)
        assertEquals(528, book.pages)
        assertEquals("Frank Herbert", book.author)
    }

    @Test fun `reads graphql and transport errors`() {
        assertEquals("field not found", HardcoverParsing.errorMessage(json.parseToJsonElement("""{"errors":[{"message":"field not found"}]}""").jsonObject))
        assertEquals("expired", HardcoverParsing.errorMessage(json.parseToJsonElement("""{"error":"invalid_token","error_description":"expired"}""").jsonObject))
        assertNull(HardcoverParsing.errorMessage(json.parseToJsonElement("""{"data":{}}""").jsonObject))
    }

    @Test fun `pkce challenge matches RFC 7636 example`() {
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            HardcoverAuth.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )
    }

    @Test fun `random verifiers are long enough and differ`() {
        val a = HardcoverAuth.randomString(32)
        assertEquals(43, a.length)
        assertNotEquals(a, HardcoverAuth.randomString(32))
    }
}

class GoodreadsParsingTest {
    @Test fun `finds csrf token in either attribute order`() {
        assertEquals("tok1", GoodreadsParsing.csrf("""<head><meta name="csrf-token" content="tok1" /></head>"""))
        assertEquals("tok2", GoodreadsParsing.csrf("""<meta content="tok2" name="csrf-token">"""))
        assertNull(GoodreadsParsing.csrf("<html></html>"))
    }

    @Test fun `detects the signed in user`() {
        val signedIn = """<a href="/user/show/12345-sam">Profile</a> <a href="/user/sign_out">Sign out</a>"""
        assertEquals("12345", GoodreadsParsing.session(signedIn)?.userId)
        assertNull(GoodreadsParsing.session("""<a href="/user/sign_in">Sign in</a>"""))
    }

    @Test fun `parses autocomplete results`() {
        val body = """[{"bookId":"234225","title":"Dune (Dune, #1)","bookTitleBare":"Dune","numPages":658,
                        "imageUrl":"https://i/d.jpg","author":{"name":"Frank Herbert"}},{"title":"no id"}]"""
        val books = GoodreadsParsing.autocomplete(Json, body)
        assertEquals(listOf(TrackerBook("234225", "Dune", "Frank Herbert", "https://i/d.jpg", 658)), books)
        assertTrue(GoodreadsParsing.autocomplete(Json, "<html>").isEmpty())
    }
}
