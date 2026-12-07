package com.absreader.sync

import com.absreader.data.db.ProgressEntity
import com.absreader.sync.ProgressMerge.Decision
import com.absreader.sync.abs.AbsMediaProgress
import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressMergeTest {
    private fun local(
        progress: Double = 0.3,
        location: String? = "epubcfi(/6/4!/4)",
        localAt: Long = 1_000,
        remoteAt: Long = 900,
        dirty: Boolean = false,
        finished: Boolean = false,
    ) = ProgressEntity("acc", "item", "{}", progress, location, finished, localAt, remoteAt, dirty)

    private fun remote(progress: Double = 0.5, location: String? = "epubcfi(/6/8!/4)", at: Long = 2_000, finished: Boolean = false) =
        AbsMediaProgress(libraryItemId = "item", ebookProgress = progress, ebookLocation = location, lastUpdate = at, isFinished = finished)

    @Test fun `takes remote when nothing local`() =
        assertEquals(Decision.TakeRemote, ProgressMerge.decide(null, remote()))

    @Test fun `ignores remote already seen`() =
        assertEquals(Decision.KeepLocal, ProgressMerge.decide(local(remoteAt = 2_000), remote(at = 2_000)))

    @Test fun `newer remote replaces clean local`() =
        assertEquals(Decision.TakeRemote, ProgressMerge.decide(local(), remote(at = 5_000)))

    @Test fun `newer remote replaces even unpushed local - last update wins`() =
        assertEquals(Decision.TakeRemote, ProgressMerge.decide(local(dirty = true, localAt = 3_000), remote(at = 5_000)))

    @Test fun `newer unpushed local wins over older remote`() =
        assertEquals(Decision.KeepLocal, ProgressMerge.decide(local(dirty = true, localAt = 6_000), remote(at = 5_000)))

    @Test fun `server echo of our push keeps precise locator`() =
        assertEquals(
            Decision.AcknowledgeOnly,
            ProgressMerge.decide(local(progress = 0.5, location = "epubcfi(/6/8!/4)"), remote(progress = 0.5002, at = 5_000)),
        )

    @Test fun `finished on another device is taken`() =
        assertEquals(Decision.TakeRemote, ProgressMerge.decide(local(), remote(progress = 1.0, finished = true, at = 5_000)))

    @Test fun `our own late push of a page we left is a stale echo`() {
        // We pushed 0.5 at 4_000, then turned back to 0.3 at 4_500; the server stamped the push at 5_000.
        val pushed = listOf(ProgressMerge.Pushed("epubcfi(/6/8!/4)", 0.5, false, sentAtServerMs = 4_000))
        val back = local(dirty = true, localAt = 4_500)
        assertEquals(Decision.TakeRemote, ProgressMerge.decide(back, remote(at = 5_000)))
        assertEquals(Decision.StaleEcho, ProgressMerge.decide(back, remote(at = 5_000), pushed))
        assertEquals(Decision.StaleEcho, ProgressMerge.decide(back.copy(dirty = false), remote(at = 5_000), pushed))
    }

    @Test fun `a different position than any we pushed is still taken`() {
        val pushed = listOf(ProgressMerge.Pushed("epubcfi(/6/8!/4)", 0.5, false, sentAtServerMs = 4_000))
        assertEquals(Decision.TakeRemote, ProgressMerge.decide(local(), remote(progress = 0.7, location = "epubcfi(/6/12!/4)", at = 5_000), pushed))
    }

    @Test fun `a server copy older than our push is not its echo`() {
        val pushed = listOf(ProgressMerge.Pushed("epubcfi(/6/8!/4)", 0.5, false, sentAtServerMs = 9_000))
        assertEquals(Decision.TakeRemote, ProgressMerge.decide(local(), remote(at = 5_000), pushed))
    }

    @Test fun `the echo of our latest push is still acknowledged`() {
        val pushed = listOf(ProgressMerge.Pushed("epubcfi(/6/8!/4)", 0.5, false, sentAtServerMs = 4_000))
        assertEquals(
            Decision.AcknowledgeOnly,
            ProgressMerge.decide(local(progress = 0.5, location = "epubcfi(/6/8!/4)"), remote(at = 5_000), pushed),
        )
    }

    @Test fun `pushes are forgotten after a while`() {
        val old = ProgressMerge.Pushed("a", 0.1, false, sentAtServerMs = 0)
        val fresh = ProgressMerge.Pushed("b", 0.2, false, sentAtServerMs = ProgressMerge.PUSH_MEMORY_MS)
        assertEquals(listOf(fresh), ProgressMerge.keepRecent(listOf(old, fresh), now = ProgressMerge.PUSH_MEMORY_MS + 1))
    }
}

/**
 * Device and server clocks disagree. Every timestamp in the progress table must be on the
 * server's clock, or "newest wins" picks the wrong side.
 */
class ClockSkewTest {
    private class MemoryStorage : ClockOffsets.Storage {
        val saved = mutableMapOf<String, Long>()
        override fun load(server: String) = saved[server]
        override fun save(server: String, offsetMs: Long) { saved[server] = offsetMs }
    }

    private val server = "https://abs.example.com"
    private val tenMinutes = 10 * 60_000L

    @Test fun `parses HTTP dates`() {
        assertEquals(784111777000L, ClockOffsets.parseHttpDate("Sun, 06 Nov 1994 08:49:37 GMT"))
        assertEquals(null, ClockOffsets.parseHttpDate("yesterday"))
        assertEquals(null, ClockOffsets.parseHttpDate(null))
    }

    @Test fun `estimates offset from Date headers and persists it`() {
        val storage = MemoryStorage()
        val clock = ClockOffsets(storage)
        assertEquals(0L, clock.offset(server))
        // Server is 10 minutes behind the phone.
        clock.record(server, serverDateMs = 1_000_000, localMs = 1_000_000 + tenMinutes)
        assertEquals(-tenMinutes + 500, clock.offset(server))
        assertEquals(-tenMinutes + 500, ClockOffsets(storage).offset(server))
        assertEquals("https://abs.example.com", ClockOffsets.serverOf("https://abs.example.com|user-1"))
    }

    @Test fun `phone running fast no longer ignores another device's newer position`() {
        val clock = ClockOffsets(MemoryStorage())
        val serverNow = 50_000_000L
        val phoneNow = serverNow + tenMinutes
        clock.record(server, serverNow, phoneNow)

        // We push at serverNow; another device saves 2 minutes later (server time).
        val pushedAt = ProgressMerge.pushedRemoteUpdatedAt(clock.toServer(server, phoneNow), previousRemoteUpdatedAt = 0)
        val ours = ProgressEntity("acc", "item", "{}", 0.3, "epubcfi(/6/4!/4)", false,
            localUpdatedAt = clock.toServer(server, phoneNow), remoteUpdatedAt = pushedAt, dirty = false)
        val theirs = AbsMediaProgress(libraryItemId = "item", ebookProgress = 0.6, ebookLocation = "epubcfi(/6/10!/4)",
            lastUpdate = serverNow + 2 * 60_000)
        assertEquals(ProgressMerge.Decision.TakeRemote, ProgressMerge.decide(ours, theirs))

        // The old code stored the phone's own clock as remoteUpdatedAt and kept the stale position.
        val old = ours.copy(localUpdatedAt = phoneNow, remoteUpdatedAt = phoneNow)
        assertEquals(ProgressMerge.Decision.KeepLocal, ProgressMerge.decide(old, theirs))
    }

    @Test fun `phone running slow keeps its newer unpushed page turn`() {
        val clock = ClockOffsets(MemoryStorage())
        val serverNow = 50_000_000L
        val phoneNow = serverNow - tenMinutes
        clock.record(server, serverNow, phoneNow)
        // Another device saved a minute ago; then we turned a page offline.
        val theirs = AbsMediaProgress(libraryItemId = "item", ebookProgress = 0.2, ebookLocation = "epubcfi(/6/4!/4)",
            lastUpdate = serverNow - 60_000)
        val ours = ProgressEntity("acc", "item", "{}", 0.5, "epubcfi(/6/8!/4)", false,
            localUpdatedAt = clock.toServer(server, phoneNow), remoteUpdatedAt = 0, dirty = true)
        assertEquals(ProgressMerge.Decision.KeepLocal, ProgressMerge.decide(ours, theirs))
        // With the phone's clock it lost to the older server copy.
        assertEquals(ProgressMerge.Decision.TakeRemote, ProgressMerge.decide(ours.copy(localUpdatedAt = phoneNow), theirs))
    }

    @Test fun `server echo of our push is still recognized`() {
        val pushedAt = ProgressMerge.pushedRemoteUpdatedAt(sentAtServerMs = 10_000, previousRemoteUpdatedAt = 0)
        val ours = ProgressEntity("acc", "item", "{}", 0.5, "loc", false, 9_000, pushedAt, dirty = false)
        val echo = AbsMediaProgress(libraryItemId = "item", ebookProgress = 0.5, ebookLocation = "loc", lastUpdate = 10_050)
        assertEquals(ProgressMerge.Decision.AcknowledgeOnly, ProgressMerge.decide(ours, echo))
    }
}
