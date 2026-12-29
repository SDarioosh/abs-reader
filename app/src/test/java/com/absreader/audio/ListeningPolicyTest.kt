package com.absreader.audio

import com.absreader.data.db.ListeningWithBook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListeningPolicyTest {
    @Test fun `sessions sync every 15 seconds unmetered and every minute metered`() {
        assertEquals(15_000L, NetworkPolicy.sessionSyncIntervalMs(metered = false))
        assertEquals(60_000L, NetworkPolicy.sessionSyncIntervalMs(metered = true))
    }

    @Test fun `streaming on mobile data follows the setting`() {
        assertTrue(NetworkPolicy.mayStream(metered = false, streamOnMobileData = false))
        assertTrue(NetworkPolicy.mayStream(metered = true, streamOnMobileData = true))
        assertFalse(NetworkPolicy.mayStream(metered = true, streamOnMobileData = false))
    }

    private fun row(id: String, time: Double, local: Long, remote: Long, finished: Boolean = false, duration: Double = 1000.0, title: String = id) =
        ListeningWithBook("a", id, title, null, null, time, duration, finished, local, remote)

    @Test fun `continue listening is newest first by either clock`() {
        val ordered = ContinueListening.order(
            listOf(
                row("old", 10.0, local = 100, remote = 0),
                row("elsewhere", 10.0, local = 0, remote = 500),
                row("here", 10.0, local = 300, remote = 200),
            ),
        )
        assertEquals(listOf("elsewhere", "here", "old"), ordered.map { it.itemId })
    }

    @Test fun `finished, unstarted and ended books are left out`() {
        val ordered = ContinueListening.order(
            listOf(
                row("finished", 500.0, 1, 1, finished = true),
                row("unstarted", 0.0, 2, 2),
                row("at the end", 1000.0, 3, 3),
                row("unknown length", 5.0, 4, 4, duration = 0.0),
                row("listening", 5.0, 5, 5),
            ),
        )
        assertEquals(listOf("listening", "unknown length"), ordered.map { it.itemId })
    }

    @Test fun `audiobooks whose ebook is finished still get their titles for the row`() {
        val all = listOf(
            com.absreader.sync.abs.AbsMediaProgress(libraryItemId = "ebook read", isFinished = true, ebookProgress = 1.0, currentTime = 600.0, duration = 36_000.0, lastUpdate = 3),
            com.absreader.sync.abs.AbsMediaProgress(libraryItemId = "listened", isFinished = true, currentTime = 36_000.0, duration = 36_000.0, lastUpdate = 4),
            com.absreader.sync.abs.AbsMediaProgress(libraryItemId = "ebook only", ebookProgress = 0.4, lastUpdate = 5),
            com.absreader.sync.abs.AbsMediaProgress(libraryItemId = "listening", currentTime = 60.0, duration = 36_000.0, lastUpdate = 2),
        )
        assertEquals(listOf("ebook read", "listening"), ContinueListening.fromServer(all))
        assertEquals(listOf("ebook read"), ContinueListening.fromServer(all, limit = 1))
    }

    @Test fun `ties go by title and the row is capped`() {
        val rows = (1..30).map { row("i$it", 1.0, 7, 7, title = "Book %02d".format(31 - it)) }
        val ordered = ContinueListening.order(rows, limit = 3)
        assertEquals(listOf("Book 01", "Book 02", "Book 03"), ordered.map { it.title })
    }
}
