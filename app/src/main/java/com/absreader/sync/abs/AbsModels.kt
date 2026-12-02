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
    val lastUpdate: Long = 0,
    val startedAt: Long = 0,
    val finishedAt: Long? = null,
)

@Serializable
data class AbsProgressUpdate(
    val ebookLocation: String?,
    val ebookProgress: Double,
    val isFinished: Boolean,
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
