package com.absreader.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

@Entity(tableName = "accounts", primaryKeys = ["id"])
data class AccountEntity(
    /** `<serverUrl>|<userId>` so the same user on two servers stays distinct. */
    val id: String,
    val serverUrl: String,
    val userId: String,
    val username: String,
    val accessTokenEnc: String,
    val refreshTokenEnc: String?,
    val defaultLibraryId: String?,
    val serverVersion: String?,
    val createdAt: Long,
    /** SHA-256 of a self-signed certificate the user approved. */
    val trustedCertSha256: String? = null,
    /** Encrypted JSON object of extra request headers. */
    val headersEnc: String? = null,
)

@Entity(
    tableName = "books",
    primaryKeys = ["accountId", "itemId"],
    indices = [Index("accountId", "lastOpenedAt")],
)
data class BookEntity(
    val accountId: String,
    val itemId: String,
    val libraryId: String,
    val title: String,
    val author: String?,
    val series: String?,
    val description: String?,
    val ebookFormat: String?,
    val isbn: String? = null,
    val asin: String? = null,
    /** Absolute path of the downloaded file, or null when not downloaded. */
    val filePath: String? = null,
    val fileSize: Long = 0,
    val downloadedAt: Long? = null,
    val lastOpenedAt: Long? = null,
)

@Entity(tableName = "progress", primaryKeys = ["accountId", "itemId"])
data class ProgressEntity(
    val accountId: String,
    val itemId: String,
    /** Precise Readium locator JSON. Null when the newest position came from the server. */
    val locatorJson: String?,
    /** 0..1 over the whole book. */
    val progress: Double,
    /** ABS-compatible location (CFI for EPUB, page number for PDF). */
    val ebookLocation: String?,
    val isFinished: Boolean,
    /** When this device last changed the position (epoch ms). */
    val localUpdatedAt: Long,
    /** `lastUpdate` of the server copy we last saw (epoch ms). */
    val remoteUpdatedAt: Long,
    /** True while a local change hasn't been pushed. */
    val dirty: Boolean,
    /** Hidden from "Continue reading" (ABS `hideFromContinueListening`). Reading again clears it. */
    @androidx.room.ColumnInfo(defaultValue = "0") val hidden: Boolean = false,
    /**
     * The user marked the book unread on this device and the server's copy hasn't been deleted yet.
     * The row keeps an empty position until then, and stays afterwards as a marker so late copies
     * of the old progress from the server aren't taken.
     */
    @androidx.room.ColumnInfo(defaultValue = "0") val discardPending: Boolean = false,
)

enum class AnnotationType { Bookmark, Highlight }

@Entity(
    tableName = "annotations",
    indices = [Index("accountId", "itemId")],
)
data class AnnotationEntity(
    @androidx.room.PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: String,
    val itemId: String,
    val type: AnnotationType,
    val locatorJson: String,
    /** ARGB tint for highlights. */
    val color: Int? = null,
    val note: String? = null,
    /** Highlighted text, or a snippet near a bookmark. */
    val text: String? = null,
    val chapter: String? = null,
    /** 0..1 over the whole book, for ordering. */
    val progression: Double = 0.0,
    val createdAt: Long,
    val updatedAt: Long,
    /** The Hardcover reading journal entry this highlight was posted as. */
    val journalId: Long? = null,
    /** Waiting to be posted (or, with [journalId], updated) on Hardcover. */
    @androidx.room.ColumnInfo(defaultValue = "0") val journalPending: Boolean = false,
)

/** One stretch of active reading. Idle gaps end a session. */
@Entity(
    tableName = "reading_sessions",
    indices = [Index("accountId", "startedAt"), Index("accountId", "itemId")],
)
data class ReadingSessionEntity(
    @androidx.room.PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: String,
    val itemId: String,
    val startedAt: Long,
    val endedAt: Long,
    val durationMs: Long,
    val pagesTurned: Int,
    val startProgress: Double,
    val endProgress: Double,
)

/** A local book matched to a book on a reading tracker. */
@Entity(tableName = "tracker_links", primaryKeys = ["accountId", "itemId", "tracker"])
data class TrackerLinkEntity(
    val accountId: String,
    val itemId: String,
    /** [com.absreader.trackers.TrackerId] name. */
    val tracker: String,
    val remoteBookId: String,
    val editionId: String? = null,
    val title: String,
    val author: String? = null,
    val pages: Int? = null,
    val coverUrl: String? = null,
    val userBookId: String? = null,
    val readId: String? = null,
    val enabled: Boolean = true,
    val matchedAutomatically: Boolean = false,
    val lastPushedProgress: Double? = null,
    val lastPushedStatus: String? = null,
    val lastSyncedAt: Long? = null,
    val lastError: String? = null,
    /** A rating and review waiting to be sent (set while offline, or until the next sync). */
    @androidx.room.ColumnInfo(defaultValue = "0") val ratingPending: Boolean = false,
    /** Half stars, 0.5 to 5; 0 clears the rating; null leaves it as it is (see RatingUpdate). */
    val pendingRating: Double? = null,
    /** The review; empty clears it; null leaves it as it is. */
    val pendingReview: String? = null,
    @androidx.room.ColumnInfo(defaultValue = "0") val pendingReviewSpoilers: Boolean = false,
    /** The tracker's audiobook edition, which listening progress is reported against. */
    val audioEditionId: String? = null,
    /** That edition's length in seconds. */
    val audioSeconds: Int? = null,
    /** When the audiobook edition was last looked up, so a book without one isn't looked up on every sync. */
    val audioLookupAt: Long? = null,
    /**
     * Listening is synced as a read of its own, apart from reading ([readId], [lastPushedProgress]),
     * so the ebook and audiobook positions never overwrite each other.
     */
    val audioReadId: String? = null,
    val audioLastPushedProgress: Double? = null,
    val audioLastPushedStatus: String? = null,
)

/** Where the user is in an audiobook, kept apart from the ebook position because ABS keeps both. */
@Entity(tableName = "listening", primaryKeys = ["accountId", "itemId"])
data class ListeningEntity(
    val accountId: String,
    val itemId: String,
    /** Seconds over the whole book. */
    val currentTime: Double,
    /** The book's length in seconds. */
    val duration: Double,
    val isFinished: Boolean,
    /** When this device last changed the position (epoch ms). */
    val localUpdatedAt: Long,
    /** `lastUpdate` of the server copy we last saw, or when this device last saved it there (epoch ms). */
    val remoteUpdatedAt: Long,
    /** True while a local change hasn't reached the server. */
    val dirty: Boolean,
    /**
     * The listening position the server last had, as far as we know. Its record also changes when
     * the ebook is read, so this tells whether someone listened elsewhere. Null when unknown.
     */
    val serverTime: Double? = null,
    /** Hidden from "Continue listening" on the server. Listening again clears it. */
    @ColumnInfo(defaultValue = "0") val hidden: Boolean = false,
) {
    /** 0..1 over the whole book. */
    val progress: Double get() = if (isFinished) 1.0 else if (duration > 0) (currentTime / duration).coerceIn(0.0, 1.0) else 0.0
}

/**
 * An audiobook downloaded (or being downloaded) for offline listening. Holds what the player needs
 * without the server: the length and the chapters; the files are in [AudioFileEntity].
 */
@Entity(tableName = "audio_downloads", primaryKeys = ["accountId", "itemId"])
data class AudioDownloadEntity(
    val accountId: String,
    val itemId: String,
    val title: String,
    val author: String?,
    /** The book's length in seconds; 0 until the worker has read the item. */
    val duration: Double,
    /** The chapters as JSON (`[{"start":0.0,"end":61.5,"title":"…"}]`). */
    val chaptersJson: String,
    /** Absolute path of the folder holding the files. */
    val directory: String,
    /** Sum of the files' sizes, in bytes. */
    val totalBytes: Long,
    val createdAt: Long,
    /** When the last file finished; null while the download is incomplete. */
    val completedAt: Long? = null,
)

/** One audio file of a downloaded audiobook, in playing order. */
@Entity(
    tableName = "audio_files",
    primaryKeys = ["accountId", "itemId", "ino"],
    indices = [Index("accountId", "itemId")],
)
data class AudioFileEntity(
    val accountId: String,
    val itemId: String,
    /** The file's id on the server. */
    val ino: String,
    /** Place in the book, from 0. */
    val position: Int,
    /** Where the file starts in the book, in seconds. */
    val startOffset: Double,
    val duration: Double,
    val mimeType: String?,
    /** Size on the server in bytes; 0 when it didn't say. */
    val size: Long,
    /** Name of the file in the download folder. */
    val fileName: String,
    /** True once the whole file is on the device. */
    val done: Boolean,
)

/**
 * An audiobook bookmark. Audiobookshelf keeps bookmarks on the user and tells them apart by item and
 * time, so [time] is part of the key. [pending] is a change made here that hasn't reached the
 * server: [BookmarkEntity.CREATE], [BookmarkEntity.RENAME] or [BookmarkEntity.DELETE]; null once
 * it's in step with the server.
 */
@Entity(tableName = "bookmarks", primaryKeys = ["accountId", "itemId", "time"])
data class BookmarkEntity(
    val accountId: String,
    val itemId: String,
    /** Seconds into the book. */
    val time: Double,
    val title: String,
    /** Epoch ms. */
    val createdAt: Long,
    val pending: String? = null,
) {
    companion object {
        const val CREATE = "create"
        const val RENAME = "rename"
        const val DELETE = "delete"
    }
}
