package com.absreader.sync.abs

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Only the fields the app uses are modelled; everything else is ignored by the Json config.

@Serializable
data class AbsStatus(
    val isInit: Boolean = false,
    val serverVersion: String? = null,
    val authMethods: List<String> = emptyList(),
)

@Serializable
data class AbsLoginRequest(val username: String, val password: String)

@Serializable
data class AbsLoginResponse(
    val user: AbsUser,
    val userDefaultLibraryId: String? = null,
    val serverSettings: AbsServerSettings? = null,
)

@Serializable
data class AbsServerSettings(val version: String? = null)

@Serializable
data class AbsUser(
    val id: String,
    val username: String,
    /** Legacy long-lived token (deprecated by ABS 2.26 but still returned). */
    val token: String? = null,
    /** Short-lived JWT returned by ABS 2.26+. */
    val accessToken: String? = null,
    /** Returned only when the `x-return-tokens: true` header is sent. */
    val refreshToken: String? = null,
    val mediaProgress: List<AbsMediaProgress> = emptyList(),
)

@Serializable
data class AbsRefreshResponse(val user: AbsUser)

@Serializable
data class AbsMediaProgress(
    val id: String? = null,
    val libraryItemId: String,
    val episodeId: String? = null,
    val progress: Double = 0.0,
    val isFinished: Boolean = false,
    val hideFromContinueListening: Boolean = false,
    val ebookLocation: String? = null,
    val ebookProgress: Double? = null,
    /** Audiobook position and length, in seconds (0 for books never listened to). */
    val currentTime: Double = 0.0,
    val duration: Double = 0.0,
    val lastUpdate: Long = 0,
    val startedAt: Long = 0,
    val finishedAt: Long? = null,
)

@Serializable
data class AbsProgressUpdate(
    val ebookLocation: String?,
    val ebookProgress: Double,
    /** Null leaves the server's finished flag as it is. */
    val isFinished: Boolean?,
    /** The server applies this field as sent, so it both hides and unhides. */
    val hideFromContinueListening: Boolean = false,
)

@Serializable
data class AbsLibrariesResponse(val libraries: List<AbsLibrary>)

@Serializable
data class AbsLibrary(
    val id: String,
    val name: String,
    val mediaType: String = "book",
    val displayOrder: Int = 0,
    val settings: AbsLibrarySettings = AbsLibrarySettings(),
) {
    /** The library's covers are shown square, as audiobook covers are. */
    val squareCovers: Boolean get() = settings.coverAspectRatio == 1
}

@Serializable
data class AbsLibrarySettings(
    /** 1 is square; 0 is the shape of a book. */
    val coverAspectRatio: Int = 0,
)

@Serializable
data class AbsItemsPage(
    val results: List<AbsLibraryItem> = emptyList(),
    val total: Int = 0,
    val limit: Int = 0,
    val page: Int = 0,
)

@Serializable
data class AbsSearchResponse(val book: List<AbsSearchBook> = emptyList())

@Serializable
data class AbsSearchBook(val libraryItem: AbsLibraryItem)

@Serializable
data class AbsLibraryItem(
    val id: String,
    val libraryId: String,
    val mediaType: String = "book",
    val addedAt: Long = 0,
    val updatedAt: Long = 0,
    val isMissing: Boolean = false,
    val media: AbsBookMedia = AbsBookMedia(),
    val userMediaProgress: AbsMediaProgress? = null,
)

@Serializable
data class AbsBookMedia(
    val metadata: AbsBookMetadata = AbsBookMetadata(),
    val coverPath: String? = null,
    /** Present on minified items. */
    val ebookFormat: String? = null,
    /** Present on expanded items. */
    val ebookFile: AbsEbookFile? = null,
    val numTracks: Int? = null,
    val duration: Double? = null,
    val tags: List<String> = emptyList(),
    /** Present on expanded items: the audio files in playing order, for downloads. */
    val tracks: List<AbsAudioTrack> = emptyList(),
    /** Present on expanded items. */
    val chapters: List<AbsChapter> = emptyList(),
) {
    val resolvedEbookFormat: String? get() = ebookFile?.ebookFormat ?: ebookFormat
}

@Serializable
data class AbsBookMetadata(
    val title: String? = null,
    val subtitle: String? = null,
    val authorName: String? = null,
    val authors: List<AbsNamed> = emptyList(),
    val narratorName: String? = null,
    val seriesName: String? = null,
    val series: List<AbsSeriesRef> = emptyList(),
    val description: String? = null,
    val publisher: String? = null,
    val publishedYear: String? = null,
    val isbn: String? = null,
    val asin: String? = null,
    val language: String? = null,
    val genres: List<String> = emptyList(),
) {
    val displayAuthor: String? get() = authorName ?: authors.joinToString { it.name }.ifBlank { null }
    val displaySeries: String? get() =
        seriesName ?: series.firstOrNull()?.let { s -> s.sequence?.let { "${s.name} #$it" } ?: s.name }
}

@Serializable
data class AbsNamed(val id: String? = null, val name: String)

@Serializable
data class AbsSeriesRef(val id: String? = null, val name: String, val sequence: String? = null)

@Serializable
data class AbsEbookFile(
    val ino: String,
    val ebookFormat: String,
    val metadata: AbsFileMetadata = AbsFileMetadata(),
)

@Serializable
data class AbsFileMetadata(
    val filename: String? = null,
    val ext: String? = null,
    val size: Long = 0,
)

@Serializable
data class AbsMeResponse(
    val id: String,
    val username: String,
    val mediaProgress: List<AbsMediaProgress> = emptyList(),
    /** Null when the server left them out, so that isn't taken as "no bookmarks". */
    val bookmarks: List<AbsBookmark>? = null,
)

@Serializable
data class AbsPersonalizedShelf(
    val id: String,
    val label: String,
    val type: String,
    val entities: List<kotlinx.serialization.json.JsonElement> = emptyList(),
)

@Serializable
data class AbsSeriesPage(val results: List<AbsSeries> = emptyList(), val total: Int = 0)

@Serializable
data class AbsSeries(
    val id: String,
    val name: String,
    val books: List<AbsLibraryItem> = emptyList(),
)

@Serializable
data class AbsAuthorsResponse(val authors: List<AbsAuthor> = emptyList())

@Serializable
data class AbsAuthor(
    val id: String,
    val name: String,
    val numBooks: Int = 0,
    @SerialName("imagePath") val imagePath: String? = null,
)

// --- audiobook playback ---------------------------------------------------------------------

/** Who is playing, so the server can close this device's older sessions and show it in stats. */
@Serializable
data class AbsDeviceInfo(
    val deviceId: String,
    val clientName: String,
    val clientVersion: String,
    val manufacturer: String?,
    val model: String?,
    val sdkVersion: Int,
)

@Serializable
data class AbsPlayRequest(
    val deviceInfo: AbsDeviceInfo,
    val forceDirectPlay: Boolean,
    val forceTranscode: Boolean,
    /** Formats the player decodes; the server transcodes to HLS when a file isn't among them. */
    val supportedMimeTypes: List<String>,
    val mediaPlayer: String,
)

/** `POST /api/items/:id/play`: the tracks to stream and where the user left off. */
@Serializable
data class AbsPlaybackSession(
    val id: String,
    val libraryItemId: String,
    val displayTitle: String? = null,
    val displayAuthor: String? = null,
    /** Seconds. */
    val duration: Double = 0.0,
    /** Where to start, in seconds over the whole book (0 when the book was finished). */
    val currentTime: Double = 0.0,
    /** Seconds listened in this session, as counted by the server. */
    val timeListening: Double = 0.0,
    val chapters: List<AbsChapter> = emptyList(),
    val audioTracks: List<AbsAudioTrack> = emptyList(),
)

@Serializable
data class AbsChapter(
    val id: Int = 0,
    /** Seconds over the whole book. */
    val start: Double = 0.0,
    val end: Double = 0.0,
    val title: String = "",
)

@Serializable
data class AbsAudioTrack(
    val index: Int = 0,
    /** Where this file starts, in seconds over the whole book. */
    val startOffset: Double = 0.0,
    val duration: Double = 0.0,
    val title: String? = null,
    /** Server-relative path; needs the bearer token. */
    val contentUrl: String = "",
    val mimeType: String? = null,
    /** The file's id on the server (inode), which `/api/items/:id/file/:ino` takes. Absent on HLS tracks. */
    val ino: String? = null,
    val metadata: AbsFileMetadata? = null,
)

/** `POST /api/session/:id/sync`, which also updates the user's progress on the server. */
@Serializable
data class AbsSessionSync(val currentTime: Double, val timeListened: Double, val duration: Double)

/**
 * `PATCH /api/me/progress/:id` for an audiobook, when no session is open. [isFinished] is only sent
 * as true: the server keeps one finished flag for the ebook and the audiobook, and listening
 * mustn't clear a finish the ebook set.
 */
@Serializable
data class AbsListeningUpdate(
    val currentTime: Double,
    val duration: Double,
    val progress: Double,
    val isFinished: Boolean? = null,
)

/** An audiobook bookmark, as the server keeps it on the user (`user.bookmarks`). */
@Serializable
data class AbsBookmark(
    val libraryItemId: String,
    /** Seconds into the book. */
    val time: Double,
    val title: String = "",
    val createdAt: Long = 0,
)

/** Body of `POST` and `PATCH /api/me/item/:id/bookmark`; a rename sends the same time. */
@Serializable
data class AbsBookmarkRequest(val time: Double, val title: String)
