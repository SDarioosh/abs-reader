package com.absreader.cast

import com.absreader.sync.abs.AbsAudioTrack
import com.absreader.sync.abs.AbsFileMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CastUrlsTest {
    private val base = "https://abs.example.com/audiobookshelf"
    private val file = AbsAudioTrack(index = 2, contentUrl = "/api/items/li_1/file/12345", mimeType = "audio/mpeg", ino = "12345")
    private val hls = AbsAudioTrack(index = 1, contentUrl = "/hls/play_1/output.m3u8", mimeType = "application/vnd.apple.mpegurl")

    private fun track(t: AbsAudioTrack = file, session: String? = "play_1", open: Boolean = true, version: String? = "2.26.0", token: String? = "tok") =
        CastUrls.track(base, t, session, open, version, token)

    @Test fun `newer servers serve an open session's files without a token`() {
        assertEquals("$base/public/session/play_1/track/2", track())
        assertEquals("$base/public/session/play_1/track/2", track(version = "2.22.0"))
        // A trailing slash on the server address doesn't double up.
        assertEquals("$base/public/session/play_1/track/2", CastUrls.track("$base/", file, "play_1", true, "v2.30.1", "tok"))
    }

    @Test fun `older or unknown servers, or a dropped session, take the token`() {
        assertEquals("$base/api/items/li_1/file/12345?token=tok", track(version = "2.21.9"))
        assertEquals("$base/api/items/li_1/file/12345?token=tok", track(version = null))
        assertEquals("$base/api/items/li_1/file/12345?token=tok", track(version = "nightly"))
        assertEquals("$base/api/items/li_1/file/12345?token=tok", track(open = false))
        assertEquals("$base/api/items/li_1/file/12345?token=tok", track(session = null))
    }

    @Test fun `the token is escaped and joins an existing query`() {
        assertEquals("$base/api/items/li_1/file/12345?token=a%2Bb%2Fc%3D", track(version = "2.0.0", token = "a+b/c="))
        assertEquals("https://x/y?width=400&token=t%20u", CastUrls.withToken("https://x/y?width=400", "t u"))
        assertEquals("https://x/y", CastUrls.withToken("https://x/y", null))
        assertEquals("https://x/y", CastUrls.withToken("https://x/y", ""))
    }

    @Test fun `transcoded streams need no token`() {
        assertEquals("$base/hls/play_1/output.m3u8", track(t = hls))
        assertEquals("$base/hls/play_1/output.m3u8", track(t = hls, version = "2.0.0"))
    }

    @Test fun `covers never carry the token`() {
        // The cover is the media session's artwork too, which other apps on the phone can read.
        val cover = "$base/api/items/li_1/cover?width=800"
        assertEquals(cover, CastUrls.cover(cover, "2.17.0"))
        assertEquals(cover, CastUrls.cover(cover, "2.30.1"))
        // Unknown version: the public address, which an older server just doesn't serve.
        assertEquals(cover, CastUrls.cover(cover, null))
        assertEquals(cover, CastUrls.cover(cover, "nightly"))
        // Before 2.17 the cover needs the token: no cover rather than the token in it.
        assertNull(CastUrls.cover(cover, "2.16.2"))
    }

    @Test fun `content types come from the server or the file name`() {
        assertEquals("audio/mpeg", CastUrls.mimeType(file))
        assertEquals("application/vnd.apple.mpegurl", CastUrls.mimeType(hls))
        assertEquals(CastUrls.HLS_MIME_TYPE, CastUrls.mimeType(hls.copy(mimeType = null)))
        assertEquals("audio/mp4", CastUrls.mimeType(file.copy(mimeType = null, metadata = AbsFileMetadata(ext = ".m4b"))))
        assertEquals("audio/flac", CastUrls.mimeType(file.copy(mimeType = "", metadata = AbsFileMetadata(filename = "01 Part.FLAC"))))
        assertEquals("audio/mpeg", CastUrls.mimeType(file.copy(mimeType = null)))
    }
}
