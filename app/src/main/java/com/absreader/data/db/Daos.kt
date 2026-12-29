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

    /** After signing in again: new tokens, everything else about the account kept. */
    @Query(
        "UPDATE accounts SET accessTokenEnc = :access, refreshTokenEnc = :refresh, username = :username, " +
            "serverVersion = COALESCE(:serverVersion, serverVersion), trustedCertSha256 = :trustedCertSha256 WHERE id = :id",
    )
    suspend fun updateSignIn(
        id: String,
        access: String,
        refresh: String?,
        username: String,
        serverVersion: String?,
        trustedCertSha256: String?,
    )

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE accounts SET headersEnc = :headersEnc WHERE id = :id")
    suspend fun updateHeaders(id: String, headersEnc: String?)

    @Query("DELETE FROM books WHERE accountId = :id")
    suspend fun deleteBooks(id: String)

    @Query("DELETE FROM progress WHERE accountId = :id")
    suspend fun deleteProgress(id: String)

    @Query("DELETE FROM listening WHERE accountId = :id")
    suspend fun deleteListening(id: String)

    @Query("DELETE FROM bookmarks WHERE accountId = :id")
    suspend fun deleteBookmarks(id: String)

    @Query("DELETE FROM audio_files WHERE accountId = :id")
    suspend fun deleteAudioFiles(id: String)

    @Query("DELETE FROM audio_downloads WHERE accountId = :id")
    suspend fun deleteAudioDownloads(id: String)

    /** Folders of the account's audiobook downloads, finished or not, to delete with the account. */
    @Query("SELECT directory FROM audio_downloads WHERE accountId = :id")
    suspend fun audioDownloadDirectories(id: String): List<String>

    /** Annotations and reading stats are kept: they exist only on this device and return on sign-in. */
    @androidx.room.Transaction
    suspend fun deleteAccountAndData(id: String) {
        deleteProgress(id)
        deleteListening(id)
        deleteBookmarks(id)
        deleteAudioFiles(id)
        deleteAudioDownloads(id)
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

    /** The book opened in the reader most recently. */
    @Query("SELECT * FROM books WHERE accountId = :accountId AND lastOpenedAt IS NOT NULL ORDER BY lastOpenedAt DESC LIMIT 1")
    suspend fun lastOpened(accountId: String): BookEntity?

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
        WHERE b.accountId = :accountId AND p.isFinished = 0 AND p.progress > 0 AND p.hidden = 0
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
        WHERE accountId = :accountId AND itemId = :itemId AND localUpdatedAt = :pushedLocalUpdatedAt AND dirty = 1
        """
    )
    suspend fun markPushed(accountId: String, itemId: String, pushedLocalUpdatedAt: Long, remoteUpdatedAt: Long)

    /** Like [markPushed], for a discard: the row stays as an empty, synced position. */
    @Query(
        """
        UPDATE progress SET dirty = 0, discardPending = 0, remoteUpdatedAt = :remoteUpdatedAt
        WHERE accountId = :accountId AND itemId = :itemId AND localUpdatedAt = :pushedLocalUpdatedAt
          AND dirty = 1 AND discardPending = 1
        """
    )
    suspend fun markDiscarded(accountId: String, itemId: String, pushedLocalUpdatedAt: Long, remoteUpdatedAt: Long)
}

@Dao
interface AnnotationDao {
    @Query("SELECT * FROM annotations WHERE accountId = :accountId AND itemId = :itemId ORDER BY progression, createdAt")
    fun observe(accountId: String, itemId: String): Flow<List<AnnotationEntity>>

    @Query("SELECT * FROM annotations WHERE accountId = :accountId AND itemId = :itemId ORDER BY progression, createdAt")
    suspend fun getAll(accountId: String, itemId: String): List<AnnotationEntity>

    @Query("SELECT * FROM annotations WHERE id = :id")
    suspend fun get(id: Long): AnnotationEntity?

    @Insert
    suspend fun insert(annotation: AnnotationEntity): Long

    @Insert
    suspend fun insertAll(annotations: List<AnnotationEntity>)

    @androidx.room.Update
    suspend fun update(annotation: AnnotationEntity)

    @Query("DELETE FROM annotations WHERE id = :id")
    suspend fun delete(id: Long)

    /**
     * Saves an edit in one statement, leaving the journal columns to the sync: a posted highlight
     * whose words changed is queued to be updated on Hardcover. (SQLite compares with the old row.)
     */
    @Query(
        """UPDATE annotations SET locatorJson = :locatorJson, color = :color, chapter = :chapter,
           progression = :progression, updatedAt = :updatedAt,
           journalPending = CASE WHEN journalId IS NOT NULL AND (note IS NOT :note OR text IS NOT :text) THEN 1 ELSE journalPending END,
           note = :note, text = :text
           WHERE id = :id"""
    )
    suspend fun updateEdit(
        id: Long, locatorJson: String, color: Int?, note: String?, text: String?, chapter: String?,
        progression: Double, updatedAt: Long,
    ): Int

    @Query("UPDATE annotations SET journalPending = 1 WHERE id = :id AND type = 'Highlight'")
    suspend fun markOneJournalPending(id: Long): Int

    @Query("SELECT COUNT(*) FROM annotations WHERE accountId = :accountId AND type = :type")
    fun observeCount(accountId: String, type: AnnotationType): Flow<Int>

    @Query("SELECT * FROM annotations WHERE journalPending = 1 ORDER BY accountId, itemId, progression")
    suspend fun getJournalPending(): List<AnnotationEntity>

    @Query("UPDATE annotations SET journalPending = 0 WHERE id = :id")
    suspend fun clearJournalPending(id: Long)

    /** Marks the book's highlights that have something to post and aren't on Hardcover yet. */
    @Query(
        """UPDATE annotations SET journalPending = 1 WHERE accountId = :accountId AND itemId = :itemId
           AND type = 'Highlight' AND journalId IS NULL AND (text IS NOT NULL OR note IS NOT NULL)"""
    )
    suspend fun markJournalPending(accountId: String, itemId: String): Int

    /** Records the posted entry; an edit made while posting leaves it pending, to be sent as an update. */
    @Query(
        """UPDATE annotations SET journalId = :journalId,
           journalPending = CASE WHEN updatedAt = :postedUpdatedAt THEN 0 ELSE 1 END WHERE id = :id"""
    )
    suspend fun markJournalPosted(id: Long, postedUpdatedAt: Long, journalId: Long): Int

    @Query("SELECT COUNT(*) FROM annotations WHERE accountId = :accountId AND itemId = :itemId AND journalId IS NOT NULL")
    fun observeJournalPosted(accountId: String, itemId: String): Flow<Int>

    @Query("SELECT COUNT(*) FROM annotations WHERE accountId = :accountId AND itemId = :itemId AND journalPending = 1")
    fun observeJournalPending(accountId: String, itemId: String): Flow<Int>
}

/** Reading time per day (local midnight-based key computed by the caller). */
data class DailyReading(val day: Long, val durationMs: Long)

data class BookReading(val itemId: String, val title: String?, val durationMs: Long, val lastReadAt: Long)

@Dao
interface ReadingSessionDao {
    @Insert
    suspend fun insert(session: ReadingSessionEntity): Long

    @Query("SELECT * FROM reading_sessions WHERE accountId = :accountId ORDER BY startedAt")
    fun observeAll(accountId: String): Flow<List<ReadingSessionEntity>>

    @Query(
        """
        SELECT s.itemId AS itemId, b.title AS title, SUM(s.durationMs) AS durationMs, MAX(s.endedAt) AS lastReadAt
        FROM reading_sessions s LEFT JOIN books b ON b.accountId = s.accountId AND b.itemId = s.itemId
        WHERE s.accountId = :accountId
        GROUP BY s.itemId ORDER BY lastReadAt DESC
        """
    )
    fun observePerBook(accountId: String): Flow<List<BookReading>>

    @Query("SELECT COALESCE(SUM(durationMs), 0) FROM reading_sessions WHERE accountId = :accountId AND itemId = :itemId")
    fun observeBookTime(accountId: String, itemId: String): Flow<Long>
}

@Dao
interface TrackerLinkDao {
    @Query("SELECT * FROM tracker_links WHERE accountId = :accountId AND itemId = :itemId")
    fun observe(accountId: String, itemId: String): Flow<List<TrackerLinkEntity>>

    @Query("SELECT * FROM tracker_links WHERE accountId = :accountId AND itemId = :itemId AND tracker = :tracker")
    suspend fun get(accountId: String, itemId: String, tracker: String): TrackerLinkEntity?

    @Query("SELECT * FROM tracker_links WHERE enabled = 1")
    suspend fun getEnabled(): List<TrackerLinkEntity>

    @Query("SELECT * FROM tracker_links WHERE ratingPending = 1")
    suspend fun getRatingPending(): List<TrackerLinkEntity>

    @Query("SELECT * FROM tracker_links WHERE accountId = :accountId AND tracker = :tracker AND remoteBookId = :remoteBookId LIMIT 1")
    suspend fun findByRemote(accountId: String, tracker: String, remoteBookId: String): TrackerLinkEntity?

    @Upsert
    suspend fun upsert(link: TrackerLinkEntity)

    @Query("DELETE FROM tracker_links WHERE accountId = :accountId AND itemId = :itemId AND tracker = :tracker")
    suspend fun delete(accountId: String, itemId: String, tracker: String)

    @Query("DELETE FROM tracker_links WHERE tracker = :tracker")
    suspend fun deleteAllFor(tracker: String)
}

@Dao
interface ListeningDao {
    @Query("SELECT * FROM listening WHERE accountId = :accountId AND itemId = :itemId")
    suspend fun get(accountId: String, itemId: String): ListeningEntity?

    @Query("SELECT * FROM listening WHERE accountId = :accountId AND itemId = :itemId")
    fun observe(accountId: String, itemId: String): Flow<ListeningEntity?>

    @Query("SELECT * FROM listening WHERE dirty = 1")
    suspend fun getDirty(): List<ListeningEntity>

    @Query("SELECT * FROM listening WHERE accountId = :accountId")
    suspend fun getAll(accountId: String): List<ListeningEntity>

    /** Audiobooks started and not finished, with their titles; [com.absreader.audio.ContinueListening] orders them. */
    @Query(
        """
        SELECT l.accountId, l.itemId, b.title, b.author, b.ebookFormat, l.currentTime, l.duration, l.isFinished,
               l.localUpdatedAt, l.remoteUpdatedAt
        FROM listening l JOIN books b ON b.accountId = l.accountId AND b.itemId = l.itemId
        WHERE l.accountId = :accountId AND l.isFinished = 0 AND l.currentTime > 0 AND l.hidden = 0
        """
    )
    fun observeInProgress(accountId: String): Flow<List<ListeningWithBook>>

    @Upsert
    suspend fun upsert(listening: ListeningEntity)

    /** Clears the dirty flag only if nothing changed locally since the push started. */
    @Query(
        """
        UPDATE listening SET dirty = 0, remoteUpdatedAt = :remoteUpdatedAt, serverTime = currentTime
        WHERE accountId = :accountId AND itemId = :itemId AND localUpdatedAt = :pushedLocalUpdatedAt AND dirty = 1
        """
    )
    suspend fun markPushed(accountId: String, itemId: String, pushedLocalUpdatedAt: Long, remoteUpdatedAt: Long)

    @Query("DELETE FROM listening WHERE accountId = :accountId AND itemId = :itemId")
    suspend fun delete(accountId: String, itemId: String)
}

/** A listening position with the book's title, for "Continue listening". */
data class ListeningWithBook(
    val accountId: String,
    val itemId: String,
    val title: String,
    val author: String?,
    val ebookFormat: String?,
    val currentTime: Double,
    val duration: Double,
    val isFinished: Boolean,
    val localUpdatedAt: Long,
    val remoteUpdatedAt: Long,
) {
    /** 0..1 over the whole book. */
    val progress: Double get() = if (duration > 0) (currentTime / duration).coerceIn(0.0, 1.0) else 0.0
}

@Dao
interface AudioDownloadDao {
    @Query("SELECT * FROM audio_downloads WHERE accountId = :accountId AND itemId = :itemId")
    suspend fun get(accountId: String, itemId: String): AudioDownloadEntity?

    @Query("SELECT * FROM audio_downloads WHERE accountId = :accountId AND itemId = :itemId")
    fun observe(accountId: String, itemId: String): Flow<AudioDownloadEntity?>

    @Query("SELECT * FROM audio_downloads WHERE accountId = :accountId ORDER BY title COLLATE NOCASE")
    fun observeAll(accountId: String): Flow<List<AudioDownloadEntity>>

    @Query("SELECT * FROM audio_downloads WHERE completedAt IS NULL")
    suspend fun incomplete(): List<AudioDownloadEntity>

    @Query("SELECT * FROM audio_files WHERE accountId = :accountId AND itemId = :itemId ORDER BY position")
    suspend fun files(accountId: String, itemId: String): List<AudioFileEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfMissing(download: AudioDownloadEntity)

    @Upsert
    suspend fun upsert(download: AudioDownloadEntity)

    @Upsert
    suspend fun upsertFiles(files: List<AudioFileEntity>)

    @Query("UPDATE audio_files SET done = :done WHERE accountId = :accountId AND itemId = :itemId AND ino = :ino")
    suspend fun setFileDone(accountId: String, itemId: String, ino: String, done: Boolean)

    @Query("UPDATE audio_downloads SET completedAt = :at WHERE accountId = :accountId AND itemId = :itemId")
    suspend fun setCompleted(accountId: String, itemId: String, at: Long?)

    @Query("DELETE FROM audio_files WHERE accountId = :accountId AND itemId = :itemId")
    suspend fun deleteFiles(accountId: String, itemId: String)

    @Query("DELETE FROM audio_downloads WHERE accountId = :accountId AND itemId = :itemId")
    suspend fun deleteDownload(accountId: String, itemId: String)

    /** Replaces the download's details and file list (a fresh plan from the server). */
    @androidx.room.Transaction
    suspend fun replace(download: AudioDownloadEntity, files: List<AudioFileEntity>) {
        deleteFiles(download.accountId, download.itemId)
        upsert(download)
        upsertFiles(files)
    }

    @androidx.room.Transaction
    suspend fun delete(accountId: String, itemId: String) {
        deleteFiles(accountId, itemId)
        deleteDownload(accountId, itemId)
    }
}

@Dao
interface BookmarkDao {
    /** The item's bookmarks in book order, without those waiting to be deleted on the server. */
    @Query("SELECT * FROM bookmarks WHERE accountId = :accountId AND itemId = :itemId AND (pending IS NULL OR pending != 'delete') ORDER BY time")
    fun observe(accountId: String, itemId: String): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks WHERE accountId = :accountId")
    suspend fun getAll(accountId: String): List<BookmarkEntity>

    @Query("SELECT * FROM bookmarks WHERE accountId = :accountId AND itemId = :itemId AND time = :time")
    suspend fun get(accountId: String, itemId: String, time: Double): BookmarkEntity?

    @Query("SELECT * FROM bookmarks WHERE pending IS NOT NULL")
    suspend fun getPending(): List<BookmarkEntity>

    @Upsert
    suspend fun upsert(bookmark: BookmarkEntity)

    @Upsert
    suspend fun upsertAll(bookmarks: List<BookmarkEntity>)

    @Query("DELETE FROM bookmarks WHERE accountId = :accountId AND itemId = :itemId AND time = :time")
    suspend fun delete(accountId: String, itemId: String, time: Double)

    /** Applies a merge with the server's list in one go. */
    @androidx.room.Transaction
    suspend fun apply(upserts: List<BookmarkEntity>, deletes: List<BookmarkEntity>) {
        deletes.forEach { delete(it.accountId, it.itemId, it.time) }
        if (upserts.isNotEmpty()) upsertAll(upserts)
    }
}
