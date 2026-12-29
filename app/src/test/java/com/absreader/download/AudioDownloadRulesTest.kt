package com.absreader.download

import com.absreader.data.db.AudioDownloadEntity
import com.absreader.sync.abs.AbsAudioTrack
import com.absreader.sync.abs.AbsBookMedia
import com.absreader.sync.abs.AbsChapter
import com.absreader.sync.abs.AbsFileMetadata
import com.absreader.sync.abs.AbsLibraryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDownloadRulesTest {
    private fun track(index: Int, ino: String?, duration: Double, ext: String? = ".mp3", size: Long = 1000, mime: String? = "audio/mpeg") =
        AbsAudioTrack(
            index = index,
            startOffset = 0.0,
            duration = duration,
            // Without a file id it's a transcoded stream, as the server sends it.
            contentUrl = if (ino.isNullOrBlank()) "/hls/session/output.m3u8" else "/api/items/li/file/$ino",
            mimeType = mime,
            ino = ino,
            metadata = AbsFileMetadata(filename = "part$index$ext", ext = ext, size = size),
        )

    private fun item(tracks: List<AbsAudioTrack>, chapters: List<AbsChapter> = emptyList(), duration: Double? = null) =
        AbsLibraryItem(id = "li", libraryId = "lib", media = AbsBookMedia(tracks = tracks, chapters = chapters, duration = duration))

    @Test fun `tracks map to files in playing order with summed offsets`() {
        val files = AudioDownloadRules.files("a", item(listOf(track(3, "c", 50.0), track(1, "a", 100.0), track(2, "b", 200.0, ext = ".m4b"))))
        assertEquals(listOf("a", "b", "c"), files.map { it.ino })
        assertEquals(listOf(0, 1, 2), files.map { it.position })
        assertEquals(listOf(0.0, 100.0, 300.0), files.map { it.startOffset })
        assertEquals(listOf("001.mp3", "002.m4b", "003.mp3"), files.map { it.fileName })
        assertTrue(files.all { it.accountId == "a" && it.itemId == "li" && !it.done && it.size == 1000L })
    }

    @Test fun `tracks without a file id are left out`() {
        val files = AudioDownloadRules.files("a", item(listOf(track(1, null, 100.0), track(2, "", 10.0), track(3, "x", 20.0))))
        assertEquals(listOf("x"), files.map { it.ino })
        assertEquals(0.0, files.single().startOffset, 0.0)
    }

    @Test fun `servers before 2_17 give the file id only in the track's URL`() {
        val old = AbsAudioTrack(index = 1, duration = 100.0, contentUrl = "/api/items/li/file/9876543", mimeType = "audio/mpeg")
        val hls = AbsAudioTrack(index = 1, duration = 100.0, contentUrl = "/hls/session-id/output.m3u8", mimeType = "application/vnd.apple.mpegurl")
        assertEquals("9876543", AudioDownloadRules.ino(old))
        assertEquals(null, AudioDownloadRules.ino(hls))
        assertEquals("given", AudioDownloadRules.ino(old.copy(ino = "given")))
        assertEquals(listOf("9876543"), AudioDownloadRules.files("a", item(listOf(old, hls))).map { it.ino })
    }

    @Test fun `extensions are cleaned and fall back to the mime type`() {
        assertEquals("m4b", AudioDownloadRules.extension(".M4B", null))
        assertEquals("mp3", AudioDownloadRules.extension(null, "audio/mpeg"))
        assertEquals("flac", AudioDownloadRules.extension("../../evil", "audio/flac"))
        assertEquals("audio", AudioDownloadRules.extension("", null))
    }

    @Test fun `the length is the server's or the end of the last file`() {
        val tracks = listOf(track(1, "a", 100.0), track(2, "b", 200.0))
        assertEquals(305.5, AudioDownloadRules.duration(item(tracks, duration = 305.5), AudioDownloadRules.files("a", item(tracks))), 0.0)
        assertEquals(300.0, AudioDownloadRules.duration(item(tracks), AudioDownloadRules.files("a", item(tracks))), 0.0)
    }

    @Test fun `chapters are kept in order without empty ones`() {
        val chapters = AudioDownloadRules.chapters(
            item(emptyList(), listOf(AbsChapter(2, 60.0, 120.0, "Two"), AbsChapter(1, 0.0, 60.0, "One"), AbsChapter(3, 120.0, 120.0, "Empty"))),
        )
        assertEquals(listOf(StoredChapter(0.0, 60.0, "One"), StoredChapter(60.0, 120.0, "Two")), chapters)
    }

    @Test fun `percent goes by bytes, or by files without sizes`() {
        assertEquals(25, AudioDownloadRules.percent(250, 1000, 0, 4, 0.0))
        assertEquals(100, AudioDownloadRules.percent(1200, 1000, 4, 4, 0.0))
        assertEquals(62, AudioDownloadRules.percent(0, 0, 2, 4, 0.5))
        assertEquals(-1, AudioDownloadRules.percent(0, 0, 0, 0, 0.0))
    }

    @Test fun `a file replaced on the server with another size is noticed`() {
        assertEquals(1000L, AudioDownloadRules.responseSize(206, "bytes 400-999/1000", 600))
        assertEquals(-1L, AudioDownloadRules.responseSize(206, "bytes 400-999/*", 600))
        assertEquals(-1L, AudioDownloadRules.responseSize(206, null, 600))
        assertEquals(1000L, AudioDownloadRules.responseSize(200, null, 1000))
        assertEquals(-1L, AudioDownloadRules.responseSize(200, null, -1))
        assertFalse(AudioDownloadRules.sizeChanged(1000, 1000))
        assertTrue(AudioDownloadRules.sizeChanged(1000, 1200))
        assertTrue(AudioDownloadRules.sizeChanged(1000, 800))
        // Unknown on either side: nothing to go by.
        assertFalse(AudioDownloadRules.sizeChanged(0, 1200))
        assertFalse(AudioDownloadRules.sizeChanged(1000, -1))
    }

    @Test fun `folder names keep only safe characters`() {
        assertEquals("li_123-abc", AudioDownloadRules.folderName("li_123-abc"))
        assertEquals("______etc", AudioDownloadRules.folderName("../../etc"))
    }

    private fun row(completedAt: Long?) = AudioDownloadEntity("a", "li", "Dune", null, 100.0, "[]", "/x", 5000, 1, completedAt)

    @Test fun `a finished download shows as downloaded whatever the work says`() {
        assertEquals(AudioDownloadState.Downloaded(5000), AudioDownloadRules.resolve(row(9), AudioWork(AudioWork.Phase.Ended)))
        assertEquals(AudioDownloadState.Downloaded(5000), AudioDownloadRules.resolve(row(9), null))
    }

    @Test fun `work in progress shows its progress`() {
        assertEquals(
            AudioDownloadState.Running(40, 2, 5),
            AudioDownloadRules.resolve(row(null), AudioWork(AudioWork.Phase.Running, percent = 40, file = 2, files = 5)),
        )
        assertEquals(AudioDownloadState.Queued(wifiOnly = true), AudioDownloadRules.resolve(null, AudioWork(AudioWork.Phase.Queued, wifiOnly = true)))
        assertTrue(AudioDownloadRules.resolve(null, AudioWork(AudioWork.Phase.Queued)).inProgress)
    }

    @Test fun `failures and unfinished downloads can be resumed`() {
        assertEquals(AudioDownloadState.Failed("Disk full"), AudioDownloadRules.resolve(row(null), AudioWork(AudioWork.Phase.Failed, error = "Disk full")))
        val stopped = AudioDownloadRules.resolve(row(null), AudioWork(AudioWork.Phase.Ended))
        assertTrue(stopped is AudioDownloadState.Failed)
        assertFalse(stopped.inProgress)
        assertTrue(AudioDownloadRules.resolve(row(null), null) is AudioDownloadState.Failed)
    }

    @Test fun `nothing saved and no work is no download`() {
        assertEquals(AudioDownloadState.None, AudioDownloadRules.resolve(null, null))
        assertEquals(AudioDownloadState.None, AudioDownloadRules.resolve(null, AudioWork(AudioWork.Phase.Ended)))
    }

    @Test fun `a failed download that was cancelled is gone`() {
        assertEquals(AudioDownloadState.None, AudioDownloadRules.resolve(null, AudioWork(AudioWork.Phase.Failed, error = "Disk full")))
    }

    @Test fun `turning Wi-Fi only on restarts downloads running over any network`() {
        val running = AudioWork.Phase.Running
        assertTrue(AudioDownloadRules.requeue(running, wasWifiOnly = false, wifiOnly = true))
        assertFalse(AudioDownloadRules.requeue(running, wasWifiOnly = true, wifiOnly = true))
        assertFalse(AudioDownloadRules.requeue(running, wasWifiOnly = true, wifiOnly = false))
        assertTrue(AudioDownloadRules.requeue(AudioWork.Phase.Queued, wasWifiOnly = true, wifiOnly = false))
        assertFalse(AudioDownloadRules.requeue(AudioWork.Phase.Failed, wasWifiOnly = false, wifiOnly = true))
    }
}
