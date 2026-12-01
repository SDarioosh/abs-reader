package com.absreader.reader

import android.app.Application
import com.absreader.data.BookFormat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ReaderSessionsTest {

    private fun session(item: String, onClose: () -> Unit): ReaderSession = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val http = DefaultHttpClient()
        val retriever = AssetRetriever(context.contentResolver, http)
        val asset = retriever.retrieve(TestEpubs.build(listOf(TestEpubs.Item("a", paragraphs = 1)))).getOrElse { error("$it") }
        val pub = PublicationOpener(DefaultPublicationParser(context, http, retriever, null))
            .open(asset, allowUserInteraction = false).getOrElse { error("$it") }
        object : ReaderSession("acc", item, item, BookFormat.Epub, pub, emptyList(), null) {
            override fun close() {
                onClose()
                super.close()
            }
        }
    }

    @Test fun `opening a second book keeps the first one open for its reader`() {
        val sessions = ReaderSessions()
        var aClosed = false
        val a = sessions.acquire(session("a") { aClosed = true })
        sessions.acquire(session("b") {})
        assertTrue("first book was closed under its reader", !aClosed)
        assertSame(a, sessions.get("acc", "a"))
        sessions.release(a)
        assertTrue(aClosed)
        assertNull(sessions.get("acc", "a"))
    }

    @Test fun `read-aloud keeps the book open after the reader closes`() {
        val sessions = ReaderSessions()
        var closed = 0
        val s = sessions.acquire(session("a") { closed++ })
        sessions.acquire(s) // read-aloud
        sessions.release(s) // reader closed
        assertEquals(0, closed)
        assertSame(s, sessions.findByItem("a"))
        sessions.release(s) // speech stopped
        assertEquals(1, closed)
    }

    @Test fun `opening the same book twice shares one publication`() {
        val sessions = ReaderSessions()
        var secondClosed = false
        val first = sessions.acquire(session("a") {})
        val second = sessions.acquire(session("a") { secondClosed = true })
        assertSame(first, second)
        assertTrue(secondClosed)
    }
}
