package com.absreader.annotations

import com.absreader.data.db.AnnotationEntity
import com.absreader.data.db.AnnotationType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class AnnotationExportTest {
    private val book = ExportedBook("item1", "Dune", "Frank Herbert")
    private fun a(type: AnnotationType, progression: Double, text: String?, note: String? = null, chapter: String? = "Chapter 1", href: String = "ch1.xhtml") =
        AnnotationEntity(
            accountId = "acc", itemId = "item1", type = type,
            locatorJson = """{"href":"$href","type":"application/xhtml+xml","locations":{"progression":$progression}}""",
            color = 0xFFFFE066.toInt(), note = note, text = text, chapter = chapter, progression = progression,
            createdAt = 1_700_000_000_000, updatedAt = 1_700_000_000_000,
        )

    private val sample = listOf(
        a(AnnotationType.Highlight, 0.5, "Fear is the mind-killer.", note = "Litany", chapter = "Chapter 2", href = "ch2.xhtml"),
        a(AnnotationType.Highlight, 0.1, "A beginning is the time\nfor taking the most delicate care."),
        a(AnnotationType.Bookmark, 0.3, "snippet", note = "come back here"),
    )

    @Test fun `markdown groups highlights by chapter in book order`() {
        val md = AnnotationExport.toMarkdown(book, sample, ZoneOffset.UTC)
        assertTrue(md.startsWith("# Dune\n*by Frank Herbert*"))
        val ch1 = md.indexOf("### Chapter 1")
        val ch2 = md.indexOf("### Chapter 2")
        assertTrue(ch1 in 0 until ch2)
        assertTrue(md.contains("> A beginning is the time\n> for taking the most delicate care."))
        assertTrue(md.contains("**Note:** Litany"))
        assertTrue(md.contains("<sub>50% · 2023-11-14</sub>"))
        assertTrue(md.contains("## Bookmarks\n\n- Chapter 1, 30% — come back here"))
    }

    @Test fun `json round trips and import skips duplicates`() {
        val json = AnnotationExport.toJson(book, sample)
        val parsed = AnnotationExport.parse(json)
        assertEquals("Dune", parsed.book.title)
        assertEquals(3, parsed.annotations.size)

        // Importing into an empty book adds everything, with locators intact.
        val fresh = AnnotationExport.newAnnotations(parsed, "acc", "item1", emptyList())
        assertEquals(3, fresh.size)
        assertEquals("Litany", fresh.first().note)
        assertTrue(fresh.first().locatorJson.contains("ch2.xhtml"))

        // Importing again over the same data adds nothing.
        assertEquals(0, AnnotationExport.newAnnotations(parsed, "acc", "item1", sample).size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects other json`() {
        AnnotationExport.parse("""{"hello":"world"}""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects newer versions`() {
        AnnotationExport.parse("""{"format":"abs-reader-annotations","version":9,"book":{"itemId":"i","title":"t"},"annotations":[]}""")
    }
}
