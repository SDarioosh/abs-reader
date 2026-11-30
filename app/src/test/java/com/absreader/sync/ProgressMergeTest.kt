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
}
