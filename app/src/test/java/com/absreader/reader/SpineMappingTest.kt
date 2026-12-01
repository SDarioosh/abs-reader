package com.absreader.reader

import android.app.Application
import com.absreader.data.BookFormat
import com.absreader.data.db.ProgressEntity
import com.absreader.sync.abs.EbookLocationCodec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.positions
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * epub.js numbers CFIs by the OPF spine, counting `linear="no"` items such as a cover or pop-up
 * notes. Readium leaves those out of `readingOrder`, so indexes must go through the OPF spine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SpineMappingTest {
    private lateinit var publication: Publication
    private lateinit var positions: List<Locator>
    private lateinit var spine: EpubSpine

    // OPF spine:  0 cover (non-linear), 1 ch1, 2 notes (non-linear), 3 ch2, 4 ch3
    private val items = listOf(
        TestEpubs.Item("cover", linear = false, paragraphs = 2),
        TestEpubs.Item("ch1"),
        TestEpubs.Item("notes", linear = false, paragraphs = 3),
        TestEpubs.Item("ch2"),
        TestEpubs.Item("ch3"),
    )

    @Before fun open() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val http = DefaultHttpClient()
        val retriever = AssetRetriever(context.contentResolver, http)
        val asset = retriever.retrieve(TestEpubs.build(items)).getOrElse { error("retrieve: $it") }
        publication = PublicationOpener(DefaultPublicationParser(context, http, retriever, null))
            .open(asset, allowUserInteraction = false).getOrElse { error("open: $it") }
        positions = publication.positions()
        spine = EpubSpine.read(publication)
    }

    @After fun close() = publication.close()

    private fun chapterOf(locator: Locator?) = locator!!.href.toString().substringAfterLast('/').substringBefore('.')

    private fun progress(location: String?, value: Double) = ProgressEntity("a", "i", null, value, location, false, 0, 0, false)

    @Test fun `readium leaves non-linear items out of the reading order`() {
        assertEquals(listOf("ch1", "ch2", "ch3"), publication.readingOrder.map { it.url().toString().substringAfterLast('/').substringBefore('.') })
        assertEquals(5, spine.size)
    }

    @Test fun `CFI we write uses the OPF spine index and id`() {
        val inCh2 = positions.first { chapterOf(it) == "ch2" }
        val cfi = LocatorResolver.cfiFor(publication, spine, inCh2, elementPath = null)
        // ch2 is the 4th itemref: step (3 + 1) * 2 = 8.
        assertEquals("epubcfi(/6/8[ch2]!/4)", cfi)
    }

    @Test fun `web reader CFI lands in the chapter it names`() {
        // epub.js position in ch3: spine step 10 ((4 + 1) * 2).
        val locator = LocatorResolver.initialLocator(publication, BookFormat.Epub, positions, progress("epubcfi(/6/10[ch3]!/4/2/1:0)", 0.9), spine)
        assertEquals("ch3", chapterOf(locator))
        // Before the fix this resolved readingOrder[4], which doesn't exist, and fell back to the percentage.
        val ch1 = LocatorResolver.initialLocator(publication, BookFormat.Epub, positions, progress("epubcfi(/6/4[ch1]!/4)", 0.0), spine)
        assertEquals("ch1", chapterOf(ch1))
    }

    @Test fun `CFI pointing at a non-linear item opens the next chapter`() {
        val locator = LocatorResolver.initialLocator(publication, BookFormat.Epub, positions, progress("epubcfi(/6/6[notes]!/4)", 0.3), spine)
        assertEquals("ch2", chapterOf(locator))
    }

    @Test fun `round trip for every position`() {
        for (p in positions) {
            val cfi = LocatorResolver.cfiFor(publication, spine, p, null)!!
            val back = LocatorResolver.initialLocator(publication, BookFormat.Epub, positions, progress(cfi, p.locations.totalProgression!!), spine)
            assertEquals(chapterOf(p), chapterOf(back))
        }
    }

    @Test fun `books without non-linear items keep their old indexes`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val http = DefaultHttpClient()
        val retriever = AssetRetriever(context.contentResolver, http)
        val asset = retriever.retrieve(TestEpubs.build(listOf(TestEpubs.Item("a"), TestEpubs.Item("b")), dir = "")).getOrElse { error("$it") }
        val pub = PublicationOpener(DefaultPublicationParser(context, http, retriever, null)).open(asset, allowUserInteraction = false).getOrElse { error("$it") }
        try {
            val s = EpubSpine.read(pub)
            val b = pub.positions().first { chapterOf(it) == "b" }
            assertEquals(EbookLocationCodec.buildCfi(1, null), LocatorResolver.cfiFor(pub, s, b, null)!!.replace("[b]", ""))
        } finally {
            pub.close()
        }
    }
}
