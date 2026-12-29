package com.absreader.sync.abs

import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class AbsSocketParseTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false }

    @Test fun `parses the progress event payload`() {
        val payload = JSONObject(
            """{"id":"p1","sessionId":null,"deviceDescription":"Firefox","data":{"id":"p1","libraryItemId":"item",
               "ebookLocation":"epubcfi(/6/8!/4)","ebookProgress":0.42,"isFinished":false,"lastUpdate":1700000000000}}"""
        )
        val progress = AbsSocket.parseProgressPayload(json, payload)!!
        assertEquals("item", progress.libraryItemId)
        assertEquals(0.42, progress.ebookProgress!!, 0.0)
    }

    @Test fun `parses progress lists from user_updated`() {
        val payload = JSONObject(
            """{"id":"u","username":"sam","mediaProgress":[
               {"libraryItemId":"a","ebookProgress":0.1,"lastUpdate":1},
               {"libraryItemId":"b","progress":0.5,"lastUpdate":2},
               {"bad":true}]}"""
        )
        assertEquals(listOf("a", "b"), AbsSocket.parseUserProgress(json, payload).map { it.libraryItemId })
        assertEquals(emptyList<AbsMediaProgress>(), AbsSocket.parseUserProgress(json, "nope"))
    }

    @Test fun `parses bookmarks from user_updated, and none when the payload has no list`() {
        val payload = JSONObject(
            """{"id":"u","bookmarks":[
               {"libraryItemId":"a","time":61,"title":"The duel","createdAt":5},
               {"libraryItemId":"b","time":12.5,"title":"Quote"},
               {"title":"no item"}]}"""
        )
        val bookmarks = AbsSocket.parseUserBookmarksOrNull(json, payload)!!
        assertEquals(listOf("a" to 61.0, "b" to 12.5), bookmarks.map { it.libraryItemId to it.time })
        assertEquals("The duel", bookmarks.first().title)
        assertNull(AbsSocket.parseUserBookmarksOrNull(json, JSONObject("""{"id":"u","mediaProgress":[]}""")))
        assertEquals(emptyList<AbsBookmark>(), AbsSocket.parseUserBookmarksOrNull(json, JSONObject("""{"bookmarks":[]}""")))
    }

    @Test fun `an empty user_updated list is a real empty list`() {
        assertEquals(emptyList<AbsMediaProgress>(), AbsSocket.parseUserProgressOrNull(json, JSONObject("""{"mediaProgress":[]}""")))
        assertEquals(null, AbsSocket.parseUserProgressOrNull(json, JSONObject("""{"id":"u"}""")))
    }

    @Test fun `splits sub-path servers into origin and socket path`() {
        assertEquals("https://example.com", AbsSocket.origin("https://example.com/abs"))
        assertEquals("/abs", AbsSocket.basePath("https://example.com/abs/"))
        assertEquals("http://10.0.0.2:13378", AbsSocket.origin("http://10.0.0.2:13378"))
        assertEquals("", AbsSocket.basePath("http://10.0.0.2:13378"))
    }

    @Test fun `ignores unexpected payloads`() {
        assertNull(AbsSocket.parseProgressPayload(json, "text"))
        assertNull(AbsSocket.parseProgressPayload(json, JSONObject("""{"id":"x"}""")))
    }
}
