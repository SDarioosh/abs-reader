package com.absreader.data.db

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
)
