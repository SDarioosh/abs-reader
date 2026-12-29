package com.absreader.update

import com.absreader.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateAssetsTest {
    private fun asset(name: String) = GitHubAsset(name, 1, "https://github.com/o/r/releases/download/v1.0.0/$name")

    private val foss = asset("abs-reader-v1.0.0.apk")
    private val play = asset("abs-reader-with-cast-v1.0.0.apk")

    @Test fun `each flavor takes its own APK, whatever the order`() {
        assertEquals(foss, UpdateAssets.pick(listOf(foss, play), "foss"))
        assertEquals(foss, UpdateAssets.pick(listOf(play, foss), "foss"))
        assertEquals(play, UpdateAssets.pick(listOf(foss, play), "play"))
        assertEquals(play, UpdateAssets.pick(listOf(play, foss), "play"))
    }

    @Test fun `other files are ignored`() {
        val notes = asset("notes.txt")
        val mapping = asset("mapping.zip")
        assertEquals(foss, UpdateAssets.pick(listOf(notes, mapping, play, foss), "foss"))
        assertEquals(play, UpdateAssets.pick(listOf(notes, foss, mapping, play), "play"))
    }

    @Test fun `a release without this build's APK offers none`() {
        // A play build doesn't switch to the foss build (it would lose Cast), nor the other way round.
        assertNull(UpdateAssets.pick(listOf(foss), "play"))
        assertNull(UpdateAssets.pick(listOf(play), "foss"))
        assertNull(UpdateAssets.pick(emptyList(), "foss"))
    }

    @Test fun `older updaters, which take the first APK, still get the foss build`() {
        // GitHub lists assets in upload order (the release uploads the foss APK first), and the names sort that way too.
        assertEquals(listOf(foss, play), listOf(play, foss).sortedBy { it.name })
    }

    @Test fun `this build picks the APK of its own flavor`() {
        val expected = if (BuildConfig.FLAVOR == "play") play else foss
        assertEquals(expected, UpdateAssets.pick(listOf(foss, play), BuildConfig.FLAVOR))
    }
}
