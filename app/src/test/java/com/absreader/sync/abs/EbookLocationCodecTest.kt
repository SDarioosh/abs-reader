package com.absreader.sync.abs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EbookLocationCodecTest {
    @Test fun `builds chapter-level CFI`() {
        assertEquals("epubcfi(/6/2!/4)", EbookLocationCodec.buildCfi(0))
        assertEquals("epubcfi(/6/14!/4/2/6)", EbookLocationCodec.buildCfi(6, "/4/2/6"))
    }

    @Test fun `ignores malformed element paths`() {
        assertEquals("epubcfi(/6/4!/4)", EbookLocationCodec.buildCfi(1, "body > p"))
        assertEquals("epubcfi(/6/4!/4[main]/2)", EbookLocationCodec.buildCfi(1, "/4[main]/2"))
    }

    @Test fun `parses spine index from epub-js CFIs`() {
        assertEquals(6, EbookLocationCodec.spineIndex("epubcfi(/6/14[chap05]!/4/2/10/1:120)"))
        assertEquals(0, EbookLocationCodec.spineIndex("epubcfi(/6/2!/4)"))
        assertEquals(3, EbookLocationCodec.spineIndex("  epubcfi(/6/8!/4/2[x],/1:0,/1:20)  ".trim().replace(",/1:0,/1:20", "")))
    }

    @Test fun `rejects non CFI locations`() {
        assertNull(EbookLocationCodec.spineIndex(null))
        assertNull(EbookLocationCodec.spineIndex("12"))
        assertNull(EbookLocationCodec.spineIndex("epubcfi(/6/3!/4)"))
    }

    @Test fun `round trips our own CFIs`() {
        repeat(40) { i -> assertEquals(i, EbookLocationCodec.spineIndex(EbookLocationCodec.buildCfi(i, "/4/2"))) }
    }

    @Test fun `converts element path to css selector`() {
        assertEquals(
            ":root > :nth-child(2) > :nth-child(1) > :nth-child(5)",
            EbookLocationCodec.cssSelector("epubcfi(/6/14[c5]!/4/2/10/1:120)"),
        )
        assertEquals(":root > :nth-child(2)", EbookLocationCodec.cssSelector("epubcfi(/6/2!/4[body01])"))
        assertNull(EbookLocationCodec.cssSelector("epubcfi(/6/2!)"))
    }

    @Test fun `pdf pages`() {
        assertEquals("12", EbookLocationCodec.pdfLocation(12))
        assertEquals("1", EbookLocationCodec.pdfLocation(0))
        assertEquals(12, EbookLocationCodec.pdfPage("12"))
        assertNull(EbookLocationCodec.pdfPage("epubcfi(/6/2!/4)"))
        assertNull(EbookLocationCodec.pdfPage("0"))
    }

    @Test fun `script escapes quotes in selectors`() {
        val script = EbookLocationCodec.elementPathScript("p[title='a']")
        assert(script.contains("p[title=\\'a\\']"))
    }
}
