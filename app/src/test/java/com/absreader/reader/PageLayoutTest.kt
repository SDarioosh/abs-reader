package com.absreader.reader

import com.absreader.data.prefs.ReaderColumns
import com.absreader.data.prefs.ReaderLineWidth
import com.absreader.data.prefs.ReaderSettings
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.readium.r2.shared.ExperimentalReadiumApi

@OptIn(ExperimentalReadiumApi::class)
class PageLayoutTest {

    private fun css(lineWidth: ReaderLineWidth, columns: ReaderColumns) =
        PageLayout(lineWidth, columns).toRsProperties().toCssProperties().filterValues { it != null }

    @Test
    fun `standard width and auto columns leave Readium CSS's own layout alone`() {
        assertEquals(emptyMap<String, String>(), css(ReaderLineWidth.Standard, ReaderColumns.Auto))
    }

    @Test
    fun `wider settings raise the line length cap`() {
        fun cap(w: ReaderLineWidth) = css(w, ReaderColumns.Auto)["--RS__maxLineLength"]!!.removeSuffix("rem").toDouble()
        assertTrue(cap(ReaderLineWidth.Wide) > 40.0)
        assertTrue(cap(ReaderLineWidth.Full) > cap(ReaderLineWidth.Wide))
    }

    @Test
    fun `a column choice sets both the count and a width that allows it`() {
        val one = css(ReaderLineWidth.Standard, ReaderColumns.One)
        assertEquals("1", one["--RS__colCount"])
        assertEquals("100vw", one["--RS__colWidth"]!!.replace(".0", ""))

        val two = css(ReaderLineWidth.Standard, ReaderColumns.Two)
        assertEquals("2", two["--RS__colCount"])
        assertTrue(two["--RS__colWidth"]!!.endsWith("rem"))

        assertNull(css(ReaderLineWidth.Standard, ReaderColumns.Auto)["--RS__colCount"])
    }

    @Test
    fun `two columns fall back to one on a phone held upright`() {
        val two = ReaderSettings(columns = ReaderColumns.Two)
        assertEquals(ReaderColumns.One, two.pageLayout(411, 891).columns)
        assertEquals(ReaderColumns.Two, two.pageLayout(914, 411).columns)
        assertEquals(ReaderColumns.Two, two.pageLayout(600, 960).columns)
        assertEquals(ReaderColumns.Auto, ReaderSettings().pageLayout(411, 891).columns)
    }

    @Test
    fun `settings saved before the layout options existed get the defaults`() {
        val settings = Json { ignoreUnknownKeys = true }.decodeFromString<ReaderSettings>("""{"fontSize":1.2}""")
        assertEquals(PageLayout(ReaderLineWidth.Wide, ReaderColumns.Auto), settings.pageLayout(411, 891))
    }
}
