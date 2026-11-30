package com.absreader.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts ORDER BY createdAt")
    fun observeAll(): Flow<List<AccountEntity>>

    @Query("SELECT * FROM accounts WHERE id = :id")
    suspend fun get(id: String): AccountEntity?

    @Query("SELECT * FROM accounts WHERE id = :id")
    fun observe(id: String): Flow<AccountEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(account: AccountEntity)

    @Query("UPDATE accounts SET accessTokenEnc = :access, refreshTokenEnc = :refresh WHERE id = :id")
    suspend fun updateTokens(id: String, access: String, refresh: String?)

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM books WHERE accountId = :id")
    suspend fun deleteBooks(id: String)

    @Query("DELETE FROM progress WHERE accountId = :id")
    suspend fun deleteProgress(id: String)

    @androidx.room.Transaction
    suspend fun deleteAccountAndData(id: String) {
        deleteProgress(id)
        deleteBooks(id)
        delete(id)
    }
}

/** A book joined with its progress, for lists. */
data class BookWithProgress(
    val accountId: String,
    val itemId: String,
    val libraryId: String,
    val title: String,
    val author: String?,
    val series: String?,
    val ebookFormat: String?,
    val filePath: String?,
    val fileSize: Long,
    val lastOpenedAt: Long?,
    val progress: Double?,
    val isFinished: Boolean?,
)

@Dao
interface BookDao {
    @Query("SELECT * FROM books WHERE accountId = :accountId AND itemId = :itemId")
    suspend fun get(accountId: String, itemId: String): BookEntity?

    @Query("SELECT * FROM books WHERE accountId = :accountId AND itemId = :itemId")
    fun observe(accountId: String, itemId: String): Flow<BookEntity?>

    @Upsert
    suspend fun upsert(book: BookEntity)

    @Query(
        """
        UPDATE books SET title = :title, author = :author, series = :series, description = :description,
            ebookFormat = :ebookFormat, isbn = :isbn, asin = :asin, libraryId = :libraryId
        WHERE accountId = :accountId AND itemId = :itemId
        """
    )
    suspend fun updateMetadata(
        accountId: String, itemId: String, libraryId: String, title: String, author: String?, series: String?,
        description: String?, ebookFormat: String?, isbn: String?, asin: String?,
    ): Int

    @Query("UPDATE books SET filePath = :path, fileSize = :size, downloadedAt = :at WHERE accountId = :accountId AND itemId = :itemId")
    suspend fun setDownloaded(accountId: String, itemId: String, path: String?, size: Long, at: Long?)

    @Query("SELECT filePath FROM books WHERE accountId = :accountId AND filePath IS NOT NULL")
    suspend fun downloadedPaths(accountId: String): List<String>

    @Query("UPDATE books SET lastOpenedAt = :at WHERE accountId = :accountId AND itemId = :itemId")
    suspend fun setLastOpened(accountId: String, itemId: String, at: Long)

    @Query(
        """
        SELECT b.accountId, b.itemId, b.libraryId, b.title, b.author, b.series, b.ebookFormat, b.filePath,
               b.fileSize, b.lastOpenedAt, p.progress, p.isFinished
        FROM books b LEFT JOIN progress p ON p.accountId = b.accountId AND p.itemId = b.itemId
        WHERE b.accountId = :accountId AND b.filePath IS NOT NULL
        ORDER BY b.title COLLATE NOCASE
        """
    )
    fun observeDownloaded(accountId: String): Flow<List<BookWithProgress>>

    @Query(
        """
        SELECT b.accountId, b.itemId, b.libraryId, b.title, b.author, b.series, b.ebookFormat, b.filePath,
               b.fileSize, b.lastOpenedAt, p.progress, p.isFinished
        FROM books b JOIN progress p ON p.accountId = b.accountId AND p.itemId = b.itemId
        WHERE b.accountId = :accountId AND p.isFinished = 0 AND p.progress > 0
        ORDER BY MAX(COALESCE(b.lastOpenedAt, 0), p.localUpdatedAt, p.remoteUpdatedAt) DESC
        LIMIT :limit
        """
    )
    fun observeContinueReading(accountId: String, limit: Int = 20): Flow<List<BookWithProgress>>
}

@Dao
interface ProgressDao {
    @Query("SELECT * FROM progress WHERE accountId = :accountId AND itemId = :itemId")
    suspend fun get(accountId: String, itemId: String): ProgressEntity?

    @Query("SELECT * FROM progress WHERE accountId = :accountId AND itemId = :itemId")
    fun observe(accountId: String, itemId: String): Flow<ProgressEntity?>

    @Query("SELECT * FROM progress WHERE accountId = :accountId")
    fun observeAll(accountId: String): Flow<List<ProgressEntity>>

    @Query("SELECT * FROM progress WHERE accountId = :accountId")
    suspend fun getAll(accountId: String): List<ProgressEntity>

    @Query("SELECT * FROM progress WHERE dirty = 1")
    suspend fun getDirty(): List<ProgressEntity>

    @Upsert
    suspend fun upsert(progress: ProgressEntity)

    /** Clears the dirty flag only if nothing changed locally since the push started. */
    @Query(
        """
        UPDATE progress SET dirty = 0, remoteUpdatedAt = :remoteUpdatedAt
        WHERE accountId = :accountId AND itemId = :itemId AND localUpdatedAt = :pushedLocalUpdatedAt
        """
    )
    suspend fun markPushed(accountId: String, itemId: String, pushedLocalUpdatedAt: Long, remoteUpdatedAt: Long)
}
