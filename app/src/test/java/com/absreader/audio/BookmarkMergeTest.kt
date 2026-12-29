package com.absreader.audio

import com.absreader.data.db.BookmarkEntity
import com.absreader.sync.abs.AbsBookmark
import com.absreader.sync.abs.AbsClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookmarkMergeTest {
    private fun local(item: String, time: Double, title: String, pending: String? = null) =
        BookmarkEntity("acc", item, time, title, createdAt = 1, pending = pending)

    private fun remote(item: String, time: Double, title: String) = AbsBookmark(item, time, title, createdAt = 7)

    @Test fun `new bookmarks from the server are added`() {
        val result = BookmarkMerge.merge("acc", emptyList(), listOf(remote("a", 61.0, "Duel")))
        assertEquals(listOf(BookmarkEntity("acc", "a", 61.0, "Duel", createdAt = 7, pending = null)), result.upserts)
        assertTrue(result.deletes.isEmpty())
    }

    @Test fun `a rename on another device is taken, an unchanged bookmark left alone`() {
        val result = BookmarkMerge.merge(
            "acc",
            listOf(local("a", 61.0, "Duel"), local("a", 120.0, "Same")),
            listOf(remote("a", 61.0, "The duel"), remote("a", 120.0, "Same")),
        )
        assertEquals(listOf(local("a", 61.0, "The duel")), result.upserts)
        assertTrue(result.deletes.isEmpty())
    }

    @Test fun `bookmarks deleted on another device are deleted here`() {
        val gone = local("a", 61.0, "Duel")
        val result = BookmarkMerge.merge("acc", listOf(gone), emptyList())
        assertEquals(listOf(gone), result.deletes)
    }

    @Test fun `changes not yet sent are kept`() {
        val added = local("a", 10.0, "New", BookmarkEntity.CREATE)
        val renamed = local("a", 20.0, "Mine", BookmarkEntity.RENAME)
        val deleting = local("a", 30.0, "Old", BookmarkEntity.DELETE)
        val result = BookmarkMerge.merge(
            "acc",
            listOf(added, renamed, deleting),
            listOf(remote("a", 20.0, "Theirs"), remote("a", 30.0, "Old")),
        )
        assertTrue(result.upserts.isEmpty())
        assertTrue(result.deletes.isEmpty())
    }

    @Test fun `a delete waiting to be sent is done once the server no longer has it`() {
        val deleting = local("a", 30.0, "Old", BookmarkEntity.DELETE)
        val result = BookmarkMerge.merge("acc", listOf(deleting), emptyList())
        assertEquals(listOf(deleting), result.deletes)
    }

    @Test fun `bookmarks are told apart by item and time`() {
        val result = BookmarkMerge.merge(
            "acc",
            listOf(local("a", 61.0, "A")),
            listOf(remote("a", 61.0, "A"), remote("b", 61.0, "B")),
        )
        assertEquals(listOf("b"), result.upserts.map { it.itemId })
        assertTrue(result.deletes.isEmpty())
    }

    @Test fun `bookmarks are made at whole seconds and sent back as the server reads them`() {
        assertEquals(61.0, BookmarkMerge.bookmarkTime(61.97), 0.0)
        assertEquals(0.0, BookmarkMerge.bookmarkTime(-2.0), 0.0)
        assertEquals("61", AbsClient.bookmarkTimePath(61.0))
        assertEquals("12.5", AbsClient.bookmarkTimePath(12.5))
        assertEquals("0", AbsClient.bookmarkTimePath(0.0))
    }
}
