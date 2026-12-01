package com.absreader.screenshots

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.absreader.data.db.AnnotationEntity
import com.absreader.data.db.AnnotationType
import com.absreader.data.prefs.AppTheme
import com.absreader.data.prefs.ReaderSettings
import com.absreader.feature.detail.TrackerSection
import com.absreader.feature.detail.TrackerUi
import com.absreader.lookup.Definition
import com.absreader.lookup.DictionaryEntry
import com.absreader.lookup.LookupResult
import com.absreader.lookup.Meaning
import com.absreader.reader.AnnotationEditor
import com.absreader.reader.LookupSheet
import com.absreader.reader.LookupState
import com.absreader.reader.ReaderSettingsSheet
import com.absreader.reader.TtsSettingsSheet
import com.absreader.trackers.TrackerId
import com.absreader.tts.SleepTimer
import com.absreader.tts.TtsState
import com.absreader.ui.components.BookGrid
import com.absreader.ui.components.UiBook
import com.absreader.ui.theme.AbsReaderTheme
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Renders key screens to PNGs (phone size) for review and store listings. Run with
 * `-Dscreenshots.dir=<dir>` or SCREENSHOTS_DIR; skipped otherwise so normal test runs stay fast.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class Screenshots {
    @get:Rule val compose = createComposeRule()

    private val dir = (System.getProperty("screenshots.dir") ?: System.getenv("SCREENSHOTS_DIR"))?.let(::File)

    private fun shot(name: String, dark: Boolean = false, content: @Composable () -> Unit) {
        assumeTrue("set SCREENSHOTS_DIR to render screenshots", dir != null)
        compose.setContent {
            AbsReaderTheme(if (dark) AppTheme.Dark else AppTheme.Light, dynamicColor = false) {
                Surface(Modifier.fillMaxSize()) { content() }
            }
        }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        dir!!.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val books = listOf(
        UiBook("1", "The Left Hand of Darkness", "Ursula K. Le Guin", null, "epub", true, progress = 0.42),
        UiBook("2", "Piranesi", "Susanna Clarke", null, "epub", true, downloaded = true),
        UiBook("3", "A Wizard of Earthsea", "Ursula K. Le Guin", null, "epub", true, finished = true),
        UiBook("4", "The Dispossessed", "Ursula K. Le Guin", null, "pdf", true, progress = 0.08, downloaded = true),
        UiBook("5", "Project Hail Mary", "Andy Weir", null, null, false),
        UiBook("6", "Kindred", "Octavia E. Butler", null, "epub", true),
    )

    @Test fun library() = shot("1-library") { BookGrid(books, onClick = {}) }

    @Test fun readerSettings() = shot("2-reader-settings") {
        ReaderSettingsSheet(ReaderSettings(publisherStyles = false, lineHeight = 1.6, fontFamily = "serif")) {}
    }

    @Test fun highlightEditor() = shot("3-highlight") {
        AnnotationEditor(
            AnnotationEntity(
                accountId = "a", itemId = "i", type = AnnotationType.Highlight, locatorJson = "{}",
                color = 0xFF9BE08A.toInt(), note = "The theme of the whole book in one line.",
                text = "Light is the left hand of darkness, and darkness the right hand of light.",
                createdAt = 0, updatedAt = 0,
            ),
            onSave = {}, onDelete = {}, onDefine = {},
        )
    }

    @Test fun dictionary() = shot("4-dictionary") {
        LookupSheet(
            LookupState(
                "shifgrethor",
                LookupResult.Found(listOf(DictionaryEntry("prestige", "/ˈprɛstiːʒ/", listOf(
                    Meaning("noun", listOf(Definition("Widespread respect and admiration based on achievements.", "a job of high prestige"))),
                )))),
            ),
            onWikipedia = {}, onOtherApp = {},
        )
    }

    @Test fun readAloud() = shot("5-read-aloud", dark = true) {
        TtsSettingsSheet(TtsState(active = true, playing = true, speed = 1.3, sleepTimer = SleepTimer.EndOfChapter), {}, {}, {})
    }

    @Test fun trackers() = shot("6-trackers") {
        Column(Modifier.padding(16.dp)) {
            TrackerSection(
                trackers = listOf(
                    TrackerUi(TrackerId.Hardcover, com.absreader.data.db.TrackerLinkEntity(
                        "a", "i", "Hardcover", "1", title = "The Left Hand of Darkness", author = "Ursula K. Le Guin", pages = 304,
                        lastSyncedAt = System.currentTimeMillis() - 120_000, lastPushedProgress = 0.42,
                    )),
                    TrackerUi(TrackerId.Goodreads, null),
                ),
                defaultQuery = "", search = { _, _ -> Result.success(emptyList()) },
                onLink = { _, _ -> }, onUnlink = {}, onToggle = { _, _ -> }, onSync = {},
            )
        }
    }
}
