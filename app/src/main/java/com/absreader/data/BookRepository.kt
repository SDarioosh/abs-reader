package com.absreader.data

import android.content.Context
import com.absreader.data.db.BookDao
import com.absreader.data.db.BookEntity
import com.absreader.data.db.BookWithProgress
import com.absreader.sync.abs.AbsLibraryItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Formats the bundled Readium engine can open. */
enum class BookFormat(val extension: String) {
    Epub("epub"), Pdf("pdf"), Cbz("cbz");

    companion object {
        fun from(ebookFormat: String?): BookFormat? = when (ebookFormat?.lowercase()) {
            "epub" -> Epub
            "pdf" -> Pdf
            "cbz" -> Cbz
            else -> null
        }
    }
}

@Singleton
class BookRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: BookDao,
) {
    fun observe(accountId: String, itemId: String): Flow<BookEntity?> = dao.observe(accountId, itemId)

    suspend fun get(accountId: String, itemId: String): BookEntity? = dao.get(accountId, itemId)

    fun observeDownloaded(accountId: String): Flow<List<BookWithProgress>> = dao.observeDownloaded(accountId)

    fun observeContinueReading(accountId: String): Flow<List<BookWithProgress>> = dao.observeContinueReading(accountId)

    /** Stores or refreshes metadata without touching download state. */
    suspend fun cache(accountId: String, item: AbsLibraryItem) {
        val m = item.media.metadata
        val title = m.title ?: "Untitled"
        val updated = dao.updateMetadata(
            accountId, item.id, item.libraryId, title, m.displayAuthor, m.displaySeries, m.description,
            item.media.resolvedEbookFormat, m.isbn, m.asin,
        )
        if (updated == 0) {
            dao.upsert(
                BookEntity(
                    accountId = accountId,
                    itemId = item.id,
                    libraryId = item.libraryId,
                    title = title,
                    author = m.displayAuthor,
                    series = m.displaySeries,
                    description = m.description,
                    ebookFormat = item.media.resolvedEbookFormat,
                    isbn = m.isbn,
                    asin = m.asin,
                )
            )
        }
    }

    fun fileFor(accountId: String, itemId: String, format: BookFormat): File =
        File(File(context.filesDir, "books/${hash(accountId)}"), "$itemId.${format.extension}")

    suspend fun markDownloaded(accountId: String, itemId: String, file: File) =
        dao.setDownloaded(accountId, itemId, file.absolutePath, file.length(), System.currentTimeMillis())

    suspend fun deleteDownload(accountId: String, itemId: String) {
        dao.get(accountId, itemId)?.filePath?.let { File(it).delete() }
        dao.setDownloaded(accountId, itemId, null, 0, null)
    }

    /**
     * Clears the download state when the file is gone (deleted outside the app, storage cleared,
     * an SD card removed). Returns true if the book is still readable.
     */
    suspend fun verifyDownload(accountId: String, itemId: String): Boolean {
        val path = dao.get(accountId, itemId)?.filePath ?: return false
        if (File(path).isFile) return true
        dao.setDownloaded(accountId, itemId, null, 0, null)
        return false
    }

    suspend fun markOpened(accountId: String, itemId: String) =
        dao.setLastOpened(accountId, itemId, System.currentTimeMillis())

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
}
