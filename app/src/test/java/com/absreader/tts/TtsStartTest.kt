package com.absreader.tts

import android.app.Application
import com.absreader.reader.TestEpubs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.content.content
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Read-aloud must start on the page being read, not at the top of the chapter. */
@OptIn(ExperimentalReadiumApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class TtsStartTest {
    private lateinit var publication: Publication
    private lateinit var chapter2: Locator

    @Before fun open() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val file = TestEpubs.build(listOf(TestEpubs.Item("a"), TestEpubs.Item("b"), TestEpubs.Item("c")))
        val http = DefaultHttpClient()
        val retriever = AssetRetriever(context.contentResolver, http)
        val asset = retriever.retrieve(file).getOrElse { error("retrieve: $it") }
        publication = PublicationOpener(DefaultPublicationParser(context, http, retriever, null))
            .open(asset, allowUserInteraction = false).getOrElse { error("open: $it") }
        chapter2 = publication.locatorFromLink(publication.readingOrder[1])!!
    }

    @After fun close() = publication.close()

    private suspend fun firstSpoken(from: Locator?): String? {
        val start = TtsStart.resolve(publication, from) ?: return null
        return publication.content(start)!!.iterator().nextOrNull()?.locator?.text?.highlight
    }

    /** The shape `firstVisibleElementLocator()` returns: a DOM path Readium's iterator ignores. */
    private fun visible(paragraph: Int) = chapter2.copy(
        locations = Locator.Locations(otherLocations = mapOf("cssSelector" to ":root > :nth-child(2) > :nth-child($paragraph)")),
        text = Locator.Text(highlight = "Paragraph $paragraph of b. " + "Lorem ipsum dolor sit amet. ".repeat(12)),
    )

    @Test fun `starts at the visible paragraph`() = runBlocking {
        assertTrue(firstSpoken(visible(23))!!.startsWith("Paragraph 23 of b."))
    }

    @Test fun `without text, starts near the reading progression`() = runBlocking {
        val spoken = firstSpoken(chapter2.copy(locations = Locator.Locations(progression = 0.5)))!!
        val n = Regex("Paragraph (\\d+) of b").find(spoken)!!.groupValues[1].toInt()
        assertTrue("started at paragraph $n", n in 19..22)
    }

    @Test fun `chapter start stays at the chapter start`() = runBlocking {
        assertTrue(firstSpoken(chapter2)!!.startsWith("Paragraph 1 of b."))
    }

    @Test fun `no locator starts at the beginning`() = runBlocking {
        assertEquals(null, TtsStart.resolve(publication, null))
    }

    @Test fun `matching compares beginnings and ignores spacing`() {
        assertTrue(TtsStart.matches(TtsStart.normalize("The  success of the iMac\n gave Apple"), "The success of the iMac gave Apple a problem"))
        assertFalse(TtsStart.matches("Paragraph 2 of b.", "Paragraph 23 of b. Lorem"))
        assertFalse(TtsStart.matches("Short", "Shorter text here"))
    }
}
