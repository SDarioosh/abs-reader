package com.absreader.ui

import android.app.Application
import com.absreader.data.prefs.ReaderSettings
import com.absreader.data.prefs.ReaderTheme
import com.absreader.reader.Annotations
import com.absreader.reader.pageColor
import com.absreader.reader.toEpubPreferences
import com.absreader.ui.theme.EInk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.readium.r2.navigator.preferences.Theme
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric because Readium's EpubPreferences calls into Android when it's built.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class EInkTest {

    @Test
    fun `e-ink readers are detected by maker, brand or model`() {
        assertTrue(EInk.looksLikeEInk("ONYX", "Onyx", "NoteAir3C"))
        assertTrue(EInk.looksLikeEInk("rockchip", "rockchip", "MobiScribe Wave"))
        assertTrue(EInk.looksLikeEInk("Bigme", null, "inkNote Color"))
        assertTrue(EInk.looksLikeEInk(null, null, "BOOX Palma"))
    }

    @Test
    fun `phones and tablets are not e-ink`() {
        assertFalse(EInk.looksLikeEInk("Google", "google", "Pixel 9"))
        assertFalse(EInk.looksLikeEInk("samsung", "samsung", "SM-X710"))
        assertFalse(EInk.looksLikeEInk(null, null, null))
    }

    @Test
    fun `the five highlight colors get five different e-ink styles`() {
        val styles = Annotations.highlightColors.map(Annotations::einkStyle)
        assertEquals(5, styles.toSet().size)
        assertTrue(styles.all { it.shade != null || it.underline != null })
        // Highlights saved without a color draw like the first color.
        assertEquals(styles.first(), Annotations.einkStyle(null))
    }

    @Test
    fun `e-ink pages are pure black and white`() {
        val light = ReaderSettings(theme = ReaderTheme.Sepia).toEpubPreferences(eink = true)
        assertEquals(Theme.LIGHT, light.theme)
        assertEquals(0xFFFFFFFF.toInt(), light.backgroundColor?.int)
        assertEquals(0xFF000000.toInt(), light.textColor?.int)

        val dark = ReaderSettings(theme = ReaderTheme.Dark).toEpubPreferences(eink = true)
        assertEquals(0xFF000000.toInt(), dark.backgroundColor?.int)
        assertEquals(0xFFFFFFFF.toInt(), dark.textColor?.int)
        assertEquals(0xFF000000, ReaderTheme.Dark.pageColor(eink = true))
    }

    @Test
    fun `outside e-ink mode the themes are unchanged`() {
        val sepia = ReaderSettings(theme = ReaderTheme.Sepia).toEpubPreferences()
        assertEquals(Theme.SEPIA, sepia.theme)
        assertNull(sepia.backgroundColor)
        assertEquals(0xFFFAF4E8, ReaderTheme.Sepia.pageColor())
    }
}
