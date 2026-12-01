package com.absreader.reader

import android.app.Application
import com.absreader.data.BookFormat
import com.absreader.data.db.ProgressEntity
import com.absreader.sync.abs.EbookLocationCodec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.positions
import org.readium.r2.shared.publication.services.search.search
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Opens a real 5-chapter EPUB with Readium and checks position mapping to and from ABS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LocatorResolverTest {
    private lateinit var publication: Publication
    private lateinit var positions: List<Locator>

    @Before fun open() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val file = File.createTempFile("sync-test", ".epub").apply {
            outputStream().use { out -> LocatorResolverTest::class.java.getResourceAsStream("/sync-test.epub")!!.copyTo(out) }
        }
        val http = DefaultHttpClient()
        val retriever = AssetRetriever(context.contentResolver, http)
        val asset = retriever.retrieve(file).getOrElse { error("retrieve: $it") }
        publication = PublicationOpener(DefaultPublicationParser(context, http, retriever, null))
            .open(asset, allowUserInteraction = false).getOrElse { error("open: $it") }
        positions = publication.positions()
    }

    @After fun close() = publication.close()

    private fun progress(location: String?, value: Double, json: String? = null, finished: Boolean = false) =
        ProgressEntity("a", "i", json, value, location, finished, 0, 0, false)

    private fun spineOf(locator: Locator?) = LocatorResolver.spineIndex(publication, locator!!)

    @Test fun `publication has five chapters and many positions`() {
        assertEquals(5, publication.readingOrder.size)
        assertTrue("positions: ${positions.size}", positions.size > 10)
    }

    @Test fun `no progress starts at the beginning`() =
        assertNull(LocatorResolver.initialLocator(publication, BookFormat.Epub, positions, null))

    @Test fun `web reader CFI lands in the right chapter`() {
        // The shape epub.js writes, with an id assertion and character offset.
        val locator = LocatorResolver.initialLocator(
            publication, BookFormat.Epub, positions, progress("epubcfi(/6/6[ch3]!/4/2/1:0)", 0.45),
        )
        assertEquals(2, spineOf(locator))
    }

    @Test fun `progress inside a chapter picks a matching page`() {
        val chapter3 = positions.filter { spineOf(it) == 2 }
        val target = chapter3[chapter3.size / 2]
        val locator = LocatorResolver.initialLocator(
            publication, BookFormat.Epub, positions,
            progress(EbookLocationCodec.buildCfi(2), target.locations.totalProgression!!),
        )
        assertEquals(target.locations.position, locator!!.locations.position)
    }

    @Test fun `progress outside the CFI chapter clamps to that chapter`() {
        val locator = LocatorResolver.initialLocator(
            publication, BookFormat.Epub, positions, progress(EbookLocationCodec.buildCfi(1), 0.95),
        )
        assertEquals(1, spineOf(locator))
    }

    @Test fun `percentage alone is used when there is no CFI`() {
        val locator = LocatorResolver.initialLocator(publication, BookFormat.Epub, positions, progress(null, 0.9))
        assertTrue(spineOf(locator) >= 3)
    }

    @Test fun `saved Readium locator wins and round trips`() {
        val saved = positions[7]
        val locator = LocatorResolver.initialLocator(
            publication, BookFormat.Epub, positions, progress("ignored", 0.0, saved.toJSON().toString()),
        )
        assertEquals(saved.href, locator!!.href)
        assertEquals(saved.locations.position, locator.locations.position)
    }

    @Test fun `finished books open at the end`() {
        val locator = LocatorResolver.initialLocator(publication, BookFormat.Epub, positions, progress(null, 1.0, finished = true))
        assertNotNull(locator)
        assertEquals(positions.last().locations.position, locator!!.locations.position)
    }

    @OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)
    @Test fun `full-text search finds text in the right chapter`() = runBlocking {
        val iterator = publication.search("Paragraph 3 of chapter 4")!!
        val results = mutableListOf<Locator>()
        while (true) {
            val page = iterator.next().getOrElse { error("search failed: $it") } ?: break
            results += page.locators
        }
        iterator.close()
        assertEquals(1, results.size)
        assertEquals(3, spineOf(results.single()))
        assertEquals("Paragraph 3 of chapter 4", results.single().text.highlight)
    }

    @Test fun `bookmarks match the same page only`() {
        fun bookmark(l: Locator) = com.absreader.data.db.AnnotationEntity(
            accountId = "a", itemId = "i", type = com.absreader.data.db.AnnotationType.Bookmark,
            locatorJson = l.toJSON().toString(), createdAt = 0, updatedAt = 0,
        )
        val page = positions[5]
        assertTrue(Annotations.samePage(bookmark(page), page))
        assertTrue(!Annotations.samePage(bookmark(page), positions[6]))
    }

    @Test fun `CFI we write for a position points back to its chapter`() {
        for (p in positions) {
            val cfi = EbookLocationCodec.buildCfi(spineOf(p))
            assertEquals(spineOf(p), EbookLocationCodec.spineIndex(cfi))
        }
    }

    @Test fun `the place a book opened at is not a move`() {
        val opened = positions[7]
        // Readium re-reports the opening page, sometimes with a different JSON shape.
        assertTrue(LocatorResolver.samePlace(opened, Locator.fromJSON(org.json.JSONObject(opened.toJSON().toString()))!!))
        assertTrue(!LocatorResolver.samePlace(opened, positions[8]))
        // A book never opened before: the first page isn't a position worth saving.
        assertTrue(LocatorResolver.samePlace(null, positions.first()))
        assertTrue(!LocatorResolver.samePlace(null, positions[3]))
    }

    @Test fun `CFI past the end of the spine falls back to the percentage`() {
        val locator = LocatorResolver.initialLocator(publication, BookFormat.Epub, positions, progress("epubcfi(/6/40!/4)", 0.5))
        assertNotNull(locator)
        val total = locator!!.locations.totalProgression!!
        assertTrue("got $total", total in 0.4..0.6)
    }
}
