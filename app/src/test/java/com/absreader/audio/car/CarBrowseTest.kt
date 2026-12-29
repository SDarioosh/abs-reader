package com.absreader.audio.car

import com.absreader.data.db.AudioDownloadEntity
import com.absreader.data.db.ListeningWithBook
import com.absreader.sync.abs.AbsAuthor
import com.absreader.sync.abs.AbsBookMedia
import com.absreader.sync.abs.AbsBookMetadata
import com.absreader.sync.abs.AbsLibrary
import com.absreader.sync.abs.AbsLibraryItem
import com.absreader.sync.abs.AbsMediaProgress
import com.absreader.sync.abs.AbsSeries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarBrowseTest {
    private fun item(
        id: String,
        title: String = id,
        library: String = "lib",
        tracks: Int? = 1,
        duration: Double? = 3600.0,
        addedAt: Long = 0,
        seriesName: String? = null,
        progress: AbsMediaProgress? = null,
        missing: Boolean = false,
    ) = AbsLibraryItem(
        id = id,
        libraryId = library,
        addedAt = addedAt,
        isMissing = missing,
        media = AbsBookMedia(
            metadata = AbsBookMetadata(title = title, authorName = "Author of $title", seriesName = seriesName),
            numTracks = tracks,
            duration = duration,
        ),
        userMediaProgress = progress,
    )

    private fun download(id: String, title: String, completed: Boolean = true, author: String? = null) = AudioDownloadEntity(
        accountId = "a", itemId = id, title = title, author = author, duration = 100.0, chaptersJson = "[]",
        directory = "/x/$id", totalBytes = 1, createdAt = 0, completedAt = if (completed) 1L else null,
    )

    private fun ids(entries: List<CarEntry>) = entries.map { it.id }

    // --- libraries with ebooks too -------------------------------------------------------------

    @Test fun `a library's audiobooks are listed with as few requests as its mix allows`() {
        assertEquals(CarScan.All, CarScan.pick(total = 0, single = 0, multi = 0))
        assertEquals(CarScan.All, CarScan.pick(total = 30, single = 10, multi = 20))
        assertEquals(CarScan.Single, CarScan.pick(total = 30, single = 10, multi = 0))
        assertEquals(CarScan.Multi, CarScan.pick(total = 30, single = 0, multi = 20))
        assertEquals(CarScan.Both, CarScan.pick(total = 40, single = 10, multi = 20))
        // A server that ignores the filter, or finds nothing by it.
        assertEquals(CarScan.Everything, CarScan.pick(total = 30, single = 30, multi = 30))
        assertEquals(CarScan.Everything, CarScan.pick(total = 30, single = 0, multi = 0))
    }

    @Test fun `series and authors with only ebooks are left out`() {
        val audio = item("Dune")
        val ebook = item("Emma", tracks = 0, duration = null)
        val series = CarTree.audioSeries(
            listOf(
                com.absreader.sync.abs.AbsSeries(id = "s1", name = "Mixed", books = listOf(audio, ebook)),
                com.absreader.sync.abs.AbsSeries(id = "s2", name = "Ebooks", books = listOf(ebook)),
            ),
        )
        assertEquals(listOf("Mixed" to 1), series.map { it.name to it.books.size })

        fun author(name: String) = com.absreader.sync.abs.AbsAuthor(id = name, name = name, numBooks = 9)
        val two = audio.copy(media = audio.media.copy(metadata = audio.media.metadata.copy(authorName = "Ann Lee, King, Jr.")))
        val authors = CarTree.audioAuthors(listOf(author("Ann Lee"), author("King, Jr."), author("Lee"), author("Austen")), listOf(two))
        assertEquals(listOf("Ann Lee" to 1, "King, Jr." to 1), authors.map { it.name to it.numBooks })
    }

    @Test fun `a voice search that fails says why`() {
        val offline = listOf(CarEntry(CarNode.Message(CarMessage.Offline), "x"))
        assertEquals(CarMessage.Offline.text, CarTree.searchFailure(offline, "dune"))
        assertTrue("dune" in CarTree.searchFailure(listOf(CarEntry(CarNode.Message(CarMessage.NoResults), "x")), "dune"))
        assertTrue("dune" in CarTree.searchFailure(emptyList(), "dune"))
    }

    // --- media ids ---------------------------------------------------------------------------

    @Test fun `every node survives a round trip through its media id`() {
        val odd = "a/b c%#?&é"
        val nodes = listOf(
            CarNode.Root, CarNode.ContinueListening, CarNode.RecentlyAdded, CarNode.Libraries, CarNode.Downloads,
            CarNode.Library(odd),
            CarNode.Books(odd), CarNode.Books(odd, 3),
            CarNode.SeriesList(odd), CarNode.SeriesList(odd, 0),
            CarNode.Series(odd, "s/1"),
            CarNode.Authors(odd), CarNode.Authors(odd, 12),
            CarNode.Author(odd, "au 1"),
            CarNode.Book(odd),
            CarNode.Message(CarMessage.Offline),
        )
        for (node in nodes) assertEquals(node, CarNode.parse(CarNode.encode(node)))
        // Escaped ids keep the separator unambiguous.
        assertEquals(2, CarNode.encode(CarNode.Book("x/y/z")).split('/').size)
    }

    @Test fun `ids this app didn't write are rejected`() {
        val junk = listOf(null, "", "books", "books/", "books/lib/-1", "books/lib/x", "books/lib/1/2", "book", "book/a/b",
            "series/lib", "unknown/x", "msg/Nope", "lib/", "author//x", "book/%zz")
        for (id in junk) assertNull(id, CarNode.parse(id))
    }

    @Test fun `the book behind a media id, from the browse tree or the now-playing files`() {
        assertEquals("item 1", CarNode.bookItemId(CarNode.encode(CarNode.Book("item 1"))))
        assertEquals("li_abc", CarNode.bookItemId("li_abc#3"))
        assertNull(CarNode.bookItemId(CarNode.ROOT))
        assertNull(CarNode.bookItemId(CarNode.encode(CarNode.Books("lib"))))
        assertNull(CarNode.bookItemId(""))
        assertNull(CarNode.bookItemId(null))
        assertNull(CarNode.bookItemId("nothing"))
    }

    // --- paging ------------------------------------------------------------------------------

    @Test fun `browsers get the page they ask for`() {
        val list = (1..5).toList()
        assertEquals(listOf(1, 2), CarTree.slice(list, 0, 2))
        assertEquals(listOf(5), CarTree.slice(list, 2, 2))
        assertEquals(emptyList<Int>(), CarTree.slice(list, 3, 2))
        assertEquals(list, CarTree.slice(list, 0, Int.MAX_VALUE))
        assertEquals(emptyList<Int>(), CarTree.slice(list, 1, Int.MAX_VALUE))
        assertEquals(emptyList<Int>(), CarTree.slice(list, -1, 2))
        assertEquals(emptyList<Int>(), CarTree.slice(list, 0, 0))
    }

    @Test fun `long lists are split into folders of a hundred`() {
        assertEquals(0, CarTree.pageCount(0))
        assertEquals(1, CarTree.pageCount(100))
        assertEquals(2, CarTree.pageCount(101))
        assertEquals("1–100", CarTree.pageRange(0, 250))
        assertEquals("201–250", CarTree.pageRange(2, 250))
        val folders = CarTree.pageFolders(250, "Titles") { CarNode.Books("lib", it) }
        assertEquals(listOf("Titles 1–100", "Titles 101–200", "Titles 201–250"), folders.map { it.title })
        assertEquals(CarNode.Books("lib", 2), folders.last().node)
        assertTrue(folders.all { it.browsable && it.childrenAsGrid && !it.playable })
        assertFalse(CarTree.pageFolders(150, "Authors") { CarNode.Authors("lib", it) }.first().childrenAsGrid)
    }

    // --- tree --------------------------------------------------------------------------------

    @Test fun `the root has four tabs`() {
        val root = CarTree.root()
        assertEquals(listOf(CarNode.ContinueListening, CarNode.RecentlyAdded, CarNode.Libraries, CarNode.Downloads), root.map { it.node })
        assertTrue(root.all { it.browsable })
    }

    @Test fun `one book library opens straight to its folders, several are listed, podcasts are left out`() {
        val books = AbsLibrary("b1", "Audiobooks")
        val podcasts = AbsLibrary("p1", "Podcasts", mediaType = "podcast")
        assertEquals(
            listOf(CarNode.Books("b1"), CarNode.SeriesList("b1"), CarNode.Authors("b1")),
            CarTree.libraries(listOf(books, podcasts)).map { it.node },
        )
        val two = CarTree.libraries(listOf(books, AbsLibrary("b2", "Kids"), podcasts))
        assertEquals(listOf("Audiobooks", "Kids"), two.map { it.title })
        assertEquals(CarNode.Library("b2"), two[1].node)
        assertEquals(CarNode.Message(CarMessage.NoLibraries), CarTree.libraries(listOf(podcasts)).single().node)
    }

    @Test fun `only audiobooks are listed, with progress and downloads`() {
        val entries = CarTree.books(
            listOf(
                item("audio", title = "Audio"),
                item("ebook", tracks = 0, duration = 0.0),
                item("ebook2", tracks = null, duration = null),
                item("missing", missing = true),
                item("started", progress = AbsMediaProgress(libraryItemId = "started", currentTime = 900.0, duration = 3600.0)),
                item("done", progress = AbsMediaProgress(libraryItemId = "done", currentTime = 3600.0, duration = 3600.0, isFinished = true)),
                // The ebook was finished, not the audiobook.
                item("readOnly", progress = AbsMediaProgress(libraryItemId = "readOnly", currentTime = 10.0, duration = 3600.0, isFinished = true)),
                item("audio"),
            ),
            downloaded = setOf("audio"),
        )
        assertEquals(listOf("audio", "started", "done", "readOnly"), entries.map { (it.node as CarNode.Book).itemId })
        val audio = entries[0]
        assertEquals("Audio", audio.title)
        assertEquals("Author of Audio", audio.subtitle)
        assertTrue(audio.playable && !audio.browsable && audio.downloaded)
        assertEquals("audio", audio.coverItemId)
        assertEquals(0.25, entries[1].progress!!, 1e-9)
        assertTrue(entries[2].finished)
        assertNull(entries[2].progress)
        assertFalse(entries[3].finished)
        assertEquals(CarNode.Message(CarMessage.Empty), CarTree.books(listOf(item("e", tracks = 0, duration = 0.0))).single().node)
    }

    @Test fun `messages neither play nor open`() {
        val message = CarTree.message(CarMessage.SignedOut).single()
        assertFalse(message.playable)
        assertFalse(message.browsable)
        assertNull(message.coverItemId)
        assertEquals(CarMessage.SignedOut.text, message.title)
    }

    @Test fun `series books go in reading order`() {
        val items = listOf(
            item("three", title = "C", seriesName = "Saga #3"),
            item("one", title = "A", seriesName = "Other #9, Saga #1"),
            item("none", title = "Z", seriesName = "Saga"),
            item("two", title = "B", seriesName = "Saga #2"),
            item("half", title = "H", seriesName = "Saga #1.5"),
        )
        assertEquals(listOf("one", "half", "two", "three", "none"), ids(CarTree.seriesBooks(items, "Saga")).map { CarNode.bookItemId(it) })
        // Without the series' name, the first number counts.
        assertEquals(9.0, CarTree.seriesSequence(items[1], null), 0.0)
    }

    @Test fun `series and authors are folders of books`() {
        val series = CarTree.series("lib", listOf(AbsSeries("s1", "Saga", books = listOf(item("a"), item("b"))), AbsSeries("s2", "One", books = listOf(item("c")))))
        assertEquals(listOf("2 books", "1 book"), series.map { it.subtitle })
        assertEquals(CarNode.Series("lib", "s1"), series[0].node)
        assertTrue(series.all { it.browsable && it.childrenAsGrid })
        val authors = CarTree.authors("lib", listOf(AbsAuthor("x", "Nobody", numBooks = 0), AbsAuthor("y", "Writer", numBooks = 3)))
        assertEquals(listOf(CarNode.Author("lib", "y")), authors.map { it.node })
        assertEquals("3 books", authors.single().subtitle)
        assertEquals(CarNode.Message(CarMessage.Empty), CarTree.authors("lib", emptyList()).single().node)
    }

    @Test fun `continue listening keeps the repository's order and says when it's empty`() {
        val rows = listOf(
            ListeningWithBook("a", "new", "New", "N", null, 50.0, 100.0, false, 20, 0),
            ListeningWithBook("a", "old", "Old", null, null, 10.0, 0.0, false, 10, 0),
        )
        val entries = CarTree.continueListening(rows, downloaded = setOf("old"))
        assertEquals(listOf("New", "Old"), entries.map { it.title })
        assertEquals(0.5, entries[0].progress!!, 1e-9)
        assertNull(entries[1].progress)
        assertTrue(entries[1].downloaded)
        assertEquals(CarNode.Message(CarMessage.NothingInProgress), CarTree.continueListening(emptyList()).single().node)
    }

    @Test fun `downloads list finished downloads by title`() {
        val entries = CarTree.downloads(listOf(download("b", "beta"), download("p", "Partial", completed = false), download("a", "Alpha")))
        assertEquals(listOf("Alpha", "beta"), entries.map { it.title })
        assertTrue(entries.all { it.downloaded && it.playable })
        assertEquals(CarNode.Message(CarMessage.NoDownloads), CarTree.downloads(listOf(download("p", "P", completed = false))).single().node)
    }

    @Test fun `recently added is newest first over every library`() {
        val entries = CarTree.recentlyAdded(
            listOf(
                listOf(item("a1", addedAt = 10), item("ebook", addedAt = 99, tracks = 0, duration = 0.0)),
                listOf(item("b1", library = "b", addedAt = 30), item("b2", library = "b", addedAt = 20)),
            )
        )
        assertEquals(listOf("b1", "b2", "a1"), entries.map { (it.node as CarNode.Book).itemId })
        val many = CarTree.recentlyAdded(listOf((1..50).map { item("i$it", addedAt = it.toLong()) }))
        assertEquals(CarTree.RECENT_LIMIT, many.size)
        assertEquals("i50", (many.first().node as CarNode.Book).itemId)
    }

    @Test fun `search drops repeats and says when nothing matched`() {
        val results = CarTree.searchResults(listOf(listOf(item("x"), item("y")), listOf(item("x"))))
        assertEquals(listOf("x", "y"), results.map { (it.node as CarNode.Book).itemId })
        assertEquals(CarNode.Message(CarMessage.NoResults), CarTree.searchResults(listOf(emptyList())).single().node)
    }

    @Test fun `offline search looks through the downloads`() {
        val rows = listOf(download("1", "The Long Way", author = "Becky Chambers"), download("2", "Short Stories"), download("3", "Long Partial", completed = false))
        assertEquals(listOf("1"), CarTree.searchDownloads(rows, "long chambers").map { (it.node as CarNode.Book).itemId })
        assertEquals(listOf("1"), CarTree.searchDownloads(rows, "  LONG ").map { (it.node as CarNode.Book).itemId })
        assertEquals(CarNode.Message(CarMessage.NoResults), CarTree.searchDownloads(rows, "dune").single().node)
    }

    // --- buttons and access ------------------------------------------------------------------

    @Test fun `the speed button steps up and starts over`() {
        assertEquals(1.2f, CarSpeeds.next(1.0f))
        assertEquals(2.0f, CarSpeeds.next(1.8f))
        assertEquals(0.8f, CarSpeeds.next(2.0f))
        assertEquals(1.0f, CarSpeeds.next(0.8f))
        // A speed set on the phone between steps goes to the next step up.
        assertEquals(1.5f, CarSpeeds.next(1.3f))
        assertEquals(0.8f, CarSpeeds.next(2.5f))
        assertEquals(0.8f, CarSpeeds.next(0.5f))
        assertEquals("1×", CarSpeeds.label(1.0f))
        assertEquals("1.25×", CarSpeeds.label(1.25f))
        assertEquals("0.8×", CarSpeeds.label(0.8f))
    }

    @Test fun `jump times with their own icons`() {
        assertEquals(15, CarJumps.numbered(15))
        assertNull(CarJumps.numbered(20))
    }

    @Test fun `only the app, trusted controllers and verified car hosts read the library`() {
        val own = "com.absreader"
        fun access(pkg: String, trusted: Boolean = false, verified: Boolean = true) = CarControllerPolicy.access(pkg, own, trusted, verified)
        assertEquals(CarAccess.Full, access(own))
        assertEquals(CarAccess.Full, access("com.google.android.projection.gearhead"))
        assertEquals(CarAccess.Full, access("com.android.car.media"))
        assertEquals(CarAccess.Full, access("com.android.systemui"))
        assertEquals(CarAccess.Full, access("some.app", trusted = true, verified = false))
        // A car host's name that can't be checked against the calling app is just a name.
        assertEquals(CarAccess.ReadOnly, access("com.google.android.projection.gearhead", verified = false))
        assertEquals(CarAccess.ReadOnly, access("com.google.android.googlequicksearchbox", verified = false))
        assertEquals(CarAccess.ReadOnly, access(own, verified = false))
        assertEquals(CarAccess.ReadOnly, access("some.app"))
        assertEquals(CarAccess.ReadOnly, access("com.google.android.projection.gearhead.fake"))
    }
}
