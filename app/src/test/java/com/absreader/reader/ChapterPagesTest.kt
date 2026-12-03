package com.absreader.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChapterPagesTest {
    @Test fun `parses the script result`() {
        assertEquals(ChapterPages(3, 10), ChapterPages.parse("[3,10]"))
        assertEquals(ChapterPages(0, 1), ChapterPages.parse(" [0, 1] "))
    }

    @Test fun `rejects missing or impossible results`() {
        assertNull(ChapterPages.parse(null))
        assertNull(ChapterPages.parse("null"))
        assertNull(ChapterPages.parse("[5,5]"))
        assertNull(ChapterPages.parse("[0,0]"))
        assertNull(ChapterPages.parse("\"oops\""))
    }

    @Test fun `the last screen has no pages left`() {
        assertEquals(0, ChapterPages(9, 10).left)
        assertEquals("Last page in chapter", chapterPagesLeftLabel(ChapterPages(9, 10).left))
        assertEquals("1 page left in chapter", chapterPagesLeftLabel(ChapterPages(8, 10).left))
        assertEquals("7 pages left in chapter", chapterPagesLeftLabel(ChapterPages(2, 10).left))
        assertEquals("", chapterPagesLeftLabel(null))
    }
}
