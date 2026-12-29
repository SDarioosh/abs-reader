package com.absreader.audio.car

import com.absreader.data.db.AudioDownloadEntity
import com.absreader.data.db.ListeningWithBook
import com.absreader.sync.abs.AbsAuthor
import com.absreader.sync.abs.AbsLibrary
import com.absreader.sync.abs.AbsLibraryItem
import com.absreader.sync.abs.AbsSeries
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * A place in the browse tree that car screens (Android Auto, Android Automotive) and other trusted
 * media browsers walk. Each node is written into a media id and read back from it, so the ids the
 * car hands back are all the state there is. Pure, for tests.
 */
sealed interface CarNode {
    data object Root : CarNode
    data object ContinueListening : CarNode
    data object RecentlyAdded : CarNode
    data object Libraries : CarNode
    data object Downloads : CarNode

    /** One library: its books, series and authors. */
    data class Library(val libraryId: String) : CarNode

    /** The library's audiobooks by title; [page] is null for the whole list (or its page folders). */
    data class Books(val libraryId: String, val page: Int? = null) : CarNode

    /** The library's series by name; [page] as for [Books]. */
    data class SeriesList(val libraryId: String, val page: Int? = null) : CarNode
    data class Series(val libraryId: String, val seriesId: String) : CarNode

    /** The library's authors by name; [page] as for [Books]. */
    data class Authors(val libraryId: String, val page: Int? = null) : CarNode
    data class Author(val libraryId: String, val authorId: String) : CarNode

    /** A playable audiobook. */
    data class Book(val itemId: String) : CarNode

    /** A line of text in place of a list (signed out, offline, nothing here). Neither plays nor opens. */
    data class Message(val reason: CarMessage) : CarNode

    companion object {
        /** Writes [node] as a media id. Server ids are escaped, so they can hold any character. */
        fun encode(node: CarNode): String = when (node) {
            Root -> ROOT
            ContinueListening -> CONTINUE
            RecentlyAdded -> RECENT
            Libraries -> LIBRARIES
            Downloads -> DOWNLOADS
            is Library -> join("lib", node.libraryId)
            is Books -> join("books", node.libraryId, node.page?.toString())
            is SeriesList -> join("serieslist", node.libraryId, node.page?.toString())
            is Series -> join("series", node.libraryId, node.seriesId)
            is Authors -> join("authors", node.libraryId, node.page?.toString())
            is Author -> join("author", node.libraryId, node.authorId)
            is Book -> join("book", node.itemId)
            is Message -> join("msg", node.reason.name)
        }

        /** Reads a media id back; null for anything this app didn't write. */
        fun parse(mediaId: String?): CarNode? {
            if (mediaId.isNullOrEmpty()) return null
            when (mediaId) {
                ROOT -> return Root
                CONTINUE -> return ContinueListening
                RECENT -> return RecentlyAdded
                LIBRARIES -> return Libraries
                DOWNLOADS -> return Downloads
            }
            val parts = mediaId.split('/').map { segment -> runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrNull() ?: return null }
            val args = parts.drop(1)
            if (args.any { it.isEmpty() }) return null
            fun page(index: Int): Int? = args.getOrNull(index)?.toIntOrNull()?.takeIf { it >= 0 }
            return when (parts.first()) {
                "lib" -> if (args.size == 1) Library(args[0]) else null
                "books" -> pagedNode(args, ::page) { lib, p -> Books(lib, p) }
                "serieslist" -> pagedNode(args, ::page) { lib, p -> SeriesList(lib, p) }
                "series" -> if (args.size == 2) Series(args[0], args[1]) else null
                "authors" -> pagedNode(args, ::page) { lib, p -> Authors(lib, p) }
                "author" -> if (args.size == 2) Author(args[0], args[1]) else null
                "book" -> if (args.size == 1) Book(args[0]) else null
                "msg" -> if (args.size == 1) CarMessage.entries.firstOrNull { it.name == args[0] }?.let(::Message) else null
                else -> null
            }
        }

        /**
         * The audiobook a media id stands for: a browse entry, or one of the files of the book that
         * is playing (`<itemId>#<file>`, which a car may hand back from the now-playing screen).
         */
        fun bookItemId(mediaId: String?): String? = when (val node = parse(mediaId)) {
            is Book -> node.itemId
            null -> mediaId?.substringBefore('#', "")?.takeIf { it.isNotEmpty() && '/' !in it }
            else -> null
        }

        private inline fun pagedNode(args: List<String>, page: (Int) -> Int?, make: (String, Int?) -> CarNode): CarNode? = when (args.size) {
            1 -> make(args[0], null)
            2 -> page(1)?.let { make(args[0], it) }
            else -> null
        }

        private fun join(kind: String, vararg args: String?): String =
            (listOf(kind) + args.filterNotNull().map { URLEncoder.encode(it, "UTF-8") }).joinToString("/")

        const val ROOT = "root"
        const val CONTINUE = "continue"
        const val RECENT = "recent"
        const val LIBRARIES = "libraries"
        const val DOWNLOADS = "downloads"
    }
}

/** Why a list shows a line of text instead of entries. */
enum class CarMessage(val text: String) {
    SignedOut("Sign in to ABS Reader on your phone to listen here."),
    SignInExpired("Your sign-in expired. Open ABS Reader on your phone and sign in again."),
    Offline("Can't reach your server. Downloaded audiobooks are under Downloads."),
    ServerError("Your server didn't answer. Try again in a moment."),
    NothingInProgress("Audiobooks you start show up here."),
    NoDownloads("Download audiobooks in ABS Reader on your phone to listen without a connection."),
    NoLibraries("This server has no book libraries."),
    Empty("No audiobooks here."),
    NoResults("No audiobooks match."),
}

/** What a car list shows for one entry; turned into a media item by the service. */
data class CarEntry(
    val node: CarNode,
    val title: String,
    /** The second line: the author for a book. */
    val subtitle: String? = null,
    /** How the entries inside a folder are laid out: covers in a grid, or a plain list. */
    val childrenAsGrid: Boolean = false,
    /** 0..1 listened, for books started and not finished. */
    val progress: Double? = null,
    val finished: Boolean = false,
    /** Playable with no connection. */
    val downloaded: Boolean = false,
) {
    val id: String get() = CarNode.encode(node)
    val playable: Boolean get() = node is CarNode.Book
    val browsable: Boolean get() = node !is CarNode.Book && node !is CarNode.Message

    /** The audiobook whose cover goes with this entry, if any. */
    val coverItemId: String? get() = (node as? CarNode.Book)?.itemId
}

/**
 * How to list a library's audiobooks. The server mixes ebooks in, and can only filter for books
 * with one audio file or with several, not for both at once. Pure, for tests.
 */
enum class CarScan {
    /** Everything in the library is an audiobook: page through it as it is. */
    All,
    /** All its audiobooks have one file, or all have several: the server's filter pages through them. */
    Single,
    Multi,
    /** Some of each: fetch both and put them together. */
    Both,
    /** The server doesn't know the filter: fetch every item and pick. */
    Everything;

    companion object {
        /** From how many items the library has, and how many the server says each filter finds. */
        fun pick(total: Int, single: Int, multi: Int): CarScan = when {
            total == 0 || single + multi == total -> All
            // An older server ignores the filter (finding everything twice) or finds nothing by it.
            single + multi > total || single + multi == 0 -> Everything
            multi == 0 -> Single
            single == 0 -> Multi
            else -> Both
        }
    }
}

/** Builds the car's lists from what the server and the device know. Pure, for tests. */
object CarTree {
    /** How many entries one request brings from the server; longer lists are split into folders of this size. */
    const val FOLDER_SIZE = 100

    /** At most this many recently added audiobooks, over every library. */
    const val RECENT_LIMIT = 30

    /** At most this many search results, over every library. */
    const val SEARCH_LIMIT = 50

    /** The four tabs car screens show along the top. */
    fun root(): List<CarEntry> = listOf(
        CarEntry(CarNode.ContinueListening, "Continue listening", childrenAsGrid = true),
        CarEntry(CarNode.RecentlyAdded, "Recently added", childrenAsGrid = true),
        CarEntry(CarNode.Libraries, "Libraries"),
        CarEntry(CarNode.Downloads, "Downloads", childrenAsGrid = true),
    )

    fun message(reason: CarMessage): List<CarEntry> = listOf(CarEntry(CarNode.Message(reason), reason.text))

    /** Book libraries; with only one, its folders straight away (one tap less while driving). */
    fun libraries(libraries: List<AbsLibrary>): List<CarEntry> {
        val books = libraries.filter { it.mediaType == "book" }
        return when (books.size) {
            0 -> message(CarMessage.NoLibraries)
            1 -> library(books[0].id)
            else -> books.map { CarEntry(CarNode.Library(it.id), it.name) }
        }
    }

    /** A library's folders. */
    fun library(libraryId: String): List<CarEntry> = listOf(
        CarEntry(CarNode.Books(libraryId), "Books", childrenAsGrid = true),
        CarEntry(CarNode.SeriesList(libraryId), "Series"),
        CarEntry(CarNode.Authors(libraryId), "Authors"),
    )

    /** True for items with audio; ebook-only items can't play in the car. */
    fun isAudiobook(item: AbsLibraryItem): Boolean =
        item.mediaType == "book" && !item.isMissing && ((item.media.numTracks ?: 0) > 0 || (item.media.duration ?: 0.0) > 0)

    fun book(item: AbsLibraryItem, downloaded: Set<String> = emptySet()): CarEntry {
        val p = item.userMediaProgress?.takeIf { it.episodeId == null }
        val finished = p != null && p.isFinished && (p.duration <= 0 || p.currentTime >= p.duration - 60)
        return CarEntry(
            CarNode.Book(item.id),
            item.media.metadata.title ?: "Untitled",
            item.media.metadata.displayAuthor,
            progress = p?.takeIf { !finished && it.duration > 0 && it.currentTime > 0 }?.let { (it.currentTime / it.duration).coerceIn(0.0, 1.0) },
            finished = finished,
            downloaded = item.id in downloaded,
        )
    }

    /** The audiobooks among [items], in their order; [empty] when there are none. */
    fun books(items: List<AbsLibraryItem>, downloaded: Set<String> = emptySet(), empty: CarMessage = CarMessage.Empty): List<CarEntry> =
        items.filter(::isAudiobook).distinctBy { it.id }.map { book(it, downloaded) }.ifEmpty { message(empty) }

    /** [items] by title, as the server sorts them. */
    fun byTitle(items: List<AbsLibraryItem>): List<AbsLibraryItem> =
        items.filter(::isAudiobook).distinctBy { it.id }.sortedBy { it.media.metadata.title.orEmpty().lowercase() }

    /** The series that hold audiobooks, with only those. */
    fun audioSeries(series: List<AbsSeries>): List<AbsSeries> =
        series.map { it.copy(books = it.books.filter(::isAudiobook)) }.filter { it.books.isNotEmpty() }

    /** The authors who have audiobooks among [audiobooks], counting only those. Names may hold commas. */
    fun audioAuthors(authors: List<AbsAuthor>, audiobooks: List<AbsLibraryItem>): List<AbsAuthor> {
        val credits = audiobooks.mapNotNull { it.media.metadata.displayAuthor }.map { ", $it, " }
        return authors.map { a -> a.copy(numBooks = credits.count { ", ${a.name}, " in it }) }.filter { it.numBooks > 0 }
    }

    /** The first audiobook among [entries], or null. */
    fun firstBook(entries: List<CarEntry>): String? = entries.firstNotNullOfOrNull { (it.node as? CarNode.Book)?.itemId }

    /** Why a voice search for [query] started nothing, from what the search came back with. */
    fun searchFailure(found: List<CarEntry>, query: String): String {
        val reason = (found.firstOrNull()?.node as? CarNode.Message)?.reason
        return if (reason == null || reason == CarMessage.NoResults) "Couldn't find \u201c$query\u201d in your libraries." else reason.text
    }

    /**
     * A long list as folders of [FOLDER_SIZE] (`1–100`, `101–200`, …). [label] names what is
     * counted ("Titles"); [node] makes the folder for a page.
     */
    fun pageFolders(total: Int, label: String, node: (page: Int) -> CarNode): List<CarEntry> =
        (0 until pageCount(total)).map { page ->
            val folder = node(page)
            CarEntry(folder, "$label ${pageRange(page, total)}", childrenAsGrid = folder is CarNode.Books)
        }

    fun pageCount(total: Int, size: Int = FOLDER_SIZE): Int = if (total <= 0) 0 else (total + size - 1) / size

    /** "1–100" for the first page; the last page ends at [total]. */
    fun pageRange(page: Int, total: Int, size: Int = FOLDER_SIZE): String {
        val first = page * size + 1
        val last = minOf(total, (page + 1) * size)
        return "$first–$last"
    }

    fun series(libraryId: String, series: List<AbsSeries>): List<CarEntry> = series.map { s ->
        val count = s.books.size
        CarEntry(CarNode.Series(libraryId, s.id), s.name, if (count == 0) null else if (count == 1) "1 book" else "$count books", childrenAsGrid = true)
    }.ifEmpty { message(CarMessage.Empty) }

    fun authors(libraryId: String, authors: List<AbsAuthor>): List<CarEntry> = authors.filter { it.numBooks > 0 }.map { a ->
        CarEntry(CarNode.Author(libraryId, a.id), a.name, if (a.numBooks == 1) "1 book" else "${a.numBooks} books", childrenAsGrid = true)
    }.ifEmpty { message(CarMessage.Empty) }

    /** A series' audiobooks in reading order (by the number after `#` in the series name), then by title. */
    fun seriesBooks(items: List<AbsLibraryItem>, seriesName: String?, downloaded: Set<String> = emptySet()): List<CarEntry> =
        books(items.sortedWith(compareBy<AbsLibraryItem> { seriesSequence(it, seriesName) }.thenBy { it.media.metadata.title?.lowercase() }), downloaded)

    /**
     * The book's place in the series from the minified series name (`Name #2, Other #5`): the
     * number after the series called [seriesName], else after the first `#`. Last when it has none.
     */
    fun seriesSequence(item: AbsLibraryItem, seriesName: String?): Double {
        val meta = item.media.metadata
        meta.series.firstOrNull { seriesName != null && it.name == seriesName }?.sequence?.toDoubleOrNull()?.let { return it }
        val names = meta.seriesName ?: return meta.series.firstOrNull()?.sequence?.toDoubleOrNull() ?: Double.MAX_VALUE
        val parts = names.split(", ")
        val part = parts.firstOrNull { seriesName != null && it.startsWith("$seriesName #") } ?: parts.first()
        return part.substringAfterLast('#', "").trim().toDoubleOrNull() ?: Double.MAX_VALUE
    }

    /** "Continue listening": started and not finished, newest first (already ordered by the repository). */
    fun continueListening(rows: List<ListeningWithBook>, downloaded: Set<String> = emptySet()): List<CarEntry> =
        rows.map { row ->
            CarEntry(CarNode.Book(row.itemId), row.title, row.author, progress = row.progress.takeIf { it > 0 }, downloaded = row.itemId in downloaded)
        }.ifEmpty { message(CarMessage.NothingInProgress) }

    /** Audiobooks downloaded in full, by title. */
    fun downloads(rows: List<AudioDownloadEntity>): List<CarEntry> =
        rows.filter { it.completedAt != null }
            .sortedBy { it.title.lowercase() }
            .map { CarEntry(CarNode.Book(it.itemId), it.title, it.author, downloaded = true) }
            .ifEmpty { message(CarMessage.NoDownloads) }

    /** The newest audiobooks over every library, at most [RECENT_LIMIT]. */
    fun recentlyAdded(perLibrary: List<List<AbsLibraryItem>>, downloaded: Set<String> = emptySet()): List<CarEntry> =
        books(perLibrary.flatten().filter(::isAudiobook).distinctBy { it.id }.sortedByDescending { it.addedAt }.take(RECENT_LIMIT), downloaded)

    /** Search results over every library, without repeats, at most [SEARCH_LIMIT]. */
    fun searchResults(perLibrary: List<List<AbsLibraryItem>>, downloaded: Set<String> = emptySet()): List<CarEntry> =
        books(perLibrary.flatten().filter(::isAudiobook).distinctBy { it.id }.take(SEARCH_LIMIT), downloaded, empty = CarMessage.NoResults)

    /** Offline search: the downloads whose title or author holds every word of [query]. */
    fun searchDownloads(rows: List<AudioDownloadEntity>, query: String): List<CarEntry> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        val matches = rows.filter { row ->
            row.completedAt != null && words.all { w -> row.title.lowercase().contains(w) || row.author?.lowercase()?.contains(w) == true }
        }
        return downloads(matches).let { if (matches.isEmpty()) message(CarMessage.NoResults) else it }
    }

    /**
     * One page of [entries] as a browser asked for it ([page] from 0). Browsers that don't page ask
     * for everything at once (a page size of `Int.MAX_VALUE`).
     */
    fun <T> slice(entries: List<T>, page: Int, pageSize: Int): List<T> {
        if (page < 0 || pageSize <= 0) return emptyList()
        val from = page.toLong() * pageSize
        if (from >= entries.size) return emptyList()
        val to = minOf(entries.size.toLong(), from + pageSize)
        return entries.subList(from.toInt(), to.toInt())
    }
}

/** The playback speeds the car's speed button steps through. Pure, for tests. */
object CarSpeeds {
    val STEPS = listOf(0.8f, 1.0f, 1.2f, 1.5f, 1.8f, 2.0f)

    /** The next faster step, back to the slowest after the fastest (or from a speed faster than every step). */
    fun next(current: Float): Float = STEPS.firstOrNull { it > current + 0.01f } ?: STEPS.first()

    /** "1.2×", "1×". */
    fun label(speed: Float): String {
        val rounded = Math.round(speed * 100) / 100.0
        val text = if (rounded == Math.floor(rounded)) rounded.toLong().toString() else rounded.toString().trimEnd('0')
        return "$text×"
    }
}

/** Which jump times have numbered icons; others get a plain one. Pure, for tests. */
object CarJumps {
    val NUMBERED = setOf(5, 10, 15, 30)

    fun numbered(seconds: Int): Int? = seconds.takeIf { it in NUMBERED }
}

/** How much a connecting media controller may do. */
enum class CarAccess {
    /** Browse and search the library, start books, use every control. */
    Full,
    /** See what is playing and nothing more (Media3's default for controllers Android doesn't trust). */
    ReadOnly,
}

/**
 * Who may read the user's library and control playback through the media session. Media3 lets any
 * app on the phone connect to an exported media service and, by default, see it read-only; browsing
 * would hand the whole library (titles, authors, covers) to any app that asks. So the library and
 * the controls are only for:
 *
 * - this app itself (the media notification and lock screen run in this process);
 * - controllers Android trusts for media ([androidx.media3.session.MediaSession.ControllerInfo.isTrusted]:
 *   the system, apps holding `MEDIA_CONTENT_CONTROL` or `STATUS_BAR_SERVICE`, and apps the user gave
 *   notification access to);
 * - the car hosts and system UI by package name, once the package is known to belong to the calling
 *   app: verified by Media3 ([androidx.media3.session.MediaSession.ControllerInfo.isPackageNameVerified]),
 *   or, for a platform controller before Android 13, by the caller's uid. So another app can't
 *   borrow the name, even through the platform session every connected controller is handed.
 *
 * Everyone else gets what Media3 gives untrusted controllers: they can see what is playing.
 * Pure, for tests.
 */
object CarControllerPolicy {
    /** Android Auto, Android Automotive's media centre and launcher, System UI, and the Google app (voice). */
    val CAR_AND_SYSTEM_PACKAGES = setOf(
        "com.google.android.projection.gearhead",
        "com.android.car.media",
        "com.android.car.carlauncher",
        "com.android.systemui",
        "com.google.android.googlequicksearchbox",
    )

    fun access(packageName: String, ownPackage: String, trusted: Boolean, packageVerified: Boolean): CarAccess = when {
        trusted -> CarAccess.Full
        packageVerified && (packageName == ownPackage || packageName in CAR_AND_SYSTEM_PACKAGES) -> CarAccess.Full
        else -> CarAccess.ReadOnly
    }
}
