package com.absreader.audio.car

import com.absreader.audio.ContinueListening
import com.absreader.audio.ListeningMerge
import com.absreader.audio.ListeningRepository
import com.absreader.data.AccountRepository
import com.absreader.data.BookRepository
import com.absreader.data.db.AccountEntity
import com.absreader.data.db.AudioDownloadDao
import com.absreader.sync.ProgressRepository
import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsException
import com.absreader.sync.abs.AbsFilter
import com.absreader.sync.abs.AbsLibrary
import com.absreader.sync.abs.AbsLibraryItem
import com.absreader.sync.abs.AbsSort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The car's browse tree, filled in from the active account: the server for libraries, series,
 * authors and what was added recently; the device for "Continue listening" and downloads, which
 * therefore work offline. Lists from the server are kept for a couple of minutes, since car screens
 * ask for the same list again each time the driver goes back.
 */
@Singleton
class CarLibrary @Inject constructor(
    private val accounts: AccountRepository,
    private val listening: ListeningRepository,
    private val progress: ProgressRepository,
    private val books: BookRepository,
    private val downloadDao: AudioDownloadDao,
) {
    private class Cached(val at: Long, val entries: List<CarEntry>)

    private val cache = ConcurrentHashMap<String, Cached>()

    /** Names seen while browsing, for the car's look-ups of a single folder. */
    private val names = ConcurrentHashMap<String, String>()

    fun clearCache() = cache.clear()

    /** The entries inside [node]; a message entry in place of an empty or failed list. */
    suspend fun children(node: CarNode): List<CarEntry> {
        if (node == CarNode.Root) return CarTree.root()
        if (node is CarNode.Book || node is CarNode.Message) return emptyList()
        val account = accounts.awaitActiveAccount() ?: return CarTree.message(CarMessage.SignedOut)
        return when (node) {
            CarNode.ContinueListening ->
                CarTree.continueListening(listening.observeContinueListening(account.id).first(), downloadedIds(account.id))
            CarNode.Downloads -> CarTree.downloads(downloadDao.observeAll(account.id).first())
            is CarNode.Library -> CarTree.library(node.libraryId)
            else -> remote(account, CarNode.encode(node)) { client, downloaded -> fetch(client, node, downloaded) }
        }
    }

    /** Search over every library; over the downloads when the server can't be reached. */
    suspend fun search(query: String): List<CarEntry> {
        val account = accounts.awaitActiveAccount() ?: return CarTree.message(CarMessage.SignedOut)
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return CarTree.message(CarMessage.NoResults)
        val found = remote(account, "search|${trimmed.lowercase()}") { client, downloaded ->
            CarTree.searchResults(bookLibraries(client).map { client.search(it.id, trimmed, limit = 25) }, downloaded)
        }
        val failed = found.singleOrNull()?.node.let { it is CarNode.Message && it.reason != CarMessage.NoResults }
        return if (failed) {
            CarTree.searchDownloads(downloadDao.observeAll(account.id).first(), trimmed).takeIf { it.first().node is CarNode.Book } ?: found
        } else {
            found
        }
    }

    /** The audiobook a voice search ("play … on ABS Reader") should start, or null. */
    suspend fun firstSearchHit(query: String): String? = search(query).firstNotNullOfOrNull { (it.node as? CarNode.Book)?.itemId }

    /** The audiobook listened to most recently, to resume with the car's play button. */
    suspend fun mostRecent(): String? {
        val account = accounts.awaitActiveAccount() ?: return null
        return listening.observeContinueListening(account.id, limit = 1).first().firstOrNull()?.itemId
    }

    /** One entry on its own, for browsers that look an id up (Media3 subscriptions do). */
    suspend fun item(node: CarNode): CarEntry? = when (node) {
        CarNode.Root -> CarEntry(CarNode.Root, "ABS Reader")
        is CarNode.Message -> CarEntry(node, node.reason.text)
        CarNode.ContinueListening, CarNode.RecentlyAdded, CarNode.Libraries, CarNode.Downloads -> CarTree.root().first { it.node == node }
        is CarNode.Library -> CarEntry(node, names[CarNode.encode(node)] ?: "Library")
        is CarNode.Books -> CarEntry(node, "Books", childrenAsGrid = true)
        is CarNode.SeriesList -> CarEntry(node, "Series")
        is CarNode.Authors -> CarEntry(node, "Authors")
        is CarNode.Series -> CarEntry(node, names[CarNode.encode(node)] ?: "Series", childrenAsGrid = true)
        is CarNode.Author -> CarEntry(node, names[CarNode.encode(node)] ?: "Author", childrenAsGrid = true)
        is CarNode.Book -> book(node)
    }

    private suspend fun book(node: CarNode.Book): CarEntry? {
        val account = accounts.awaitActiveAccount() ?: return null
        books.get(account.id, node.itemId)?.let { return CarEntry(node, it.title, it.author) }
        downloadDao.get(account.id, node.itemId)?.let { return CarEntry(node, it.title, it.author, downloaded = it.completedAt != null) }
        return try {
            CarTree.book(accounts.client(account).item(node.itemId))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Brings "Continue listening" up to date with the server (books listened to on other devices
     * since the app last synced), as the library screen does. Returns false when it couldn't.
     */
    suspend fun refreshListening(): Boolean {
        val (account, client) = accounts.activeClient() ?: return false
        return try {
            val all = progress.pullAll(account.id, client)
            listening.applyRemoteAll(account.id, all)
            // "Continue listening" takes titles from the books table: fetch the ones it lacks.
            all.filter { ListeningMerge.hasListening(it) && !it.isFinished && it.currentTime > 0 }
                .sortedByDescending { it.lastUpdate }
                .take(ContinueListening.LIMIT)
                .filter { books.get(account.id, it.libraryItemId) == null }
                .forEach { p -> runCatching { books.cache(account.id, client.item(p.libraryItemId)) } }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun fetch(client: AbsClient, node: CarNode, downloaded: Set<String>): List<CarEntry> = when (node) {
        CarNode.RecentlyAdded -> CarTree.recentlyAdded(
            bookLibraries(client).map { library ->
                client.libraryItems(library.id, 0, limit = CarTree.RECENT_LIMIT, sort = AbsSort.AddedAt, descending = true, filter = null).results
            },
            downloaded,
        )
        CarNode.Libraries -> {
            val libraries = client.libraries()
            libraries.forEach { names[CarNode.encode(CarNode.Library(it.id))] = it.name }
            CarTree.libraries(libraries)
        }
        is CarNode.Books -> {
            val page = client.libraryItems(node.libraryId, node.page ?: 0, limit = CarTree.FOLDER_SIZE, sort = AbsSort.Title, filter = null)
            if (node.page == null && page.total > CarTree.FOLDER_SIZE) {
                CarTree.pageFolders(page.total, "Titles") { CarNode.Books(node.libraryId, it) }
            } else {
                CarTree.books(page.results, downloaded)
            }
        }
        is CarNode.SeriesList -> {
            val page = client.series(node.libraryId, node.page ?: 0, limit = CarTree.FOLDER_SIZE)
            page.results.forEach { names[CarNode.encode(CarNode.Series(node.libraryId, it.id))] = it.name }
            if (node.page == null && page.total > CarTree.FOLDER_SIZE) {
                CarTree.pageFolders(page.total, "Series") { CarNode.SeriesList(node.libraryId, it) }
            } else {
                CarTree.series(node.libraryId, page.results)
            }
        }
        is CarNode.Series -> {
            val name = names[CarNode.encode(node)]
            CarTree.seriesBooks(allItems(client, node.libraryId, AbsFilter.Series(node.seriesId)), name, downloaded)
        }
        is CarNode.Authors -> {
            val authors = client.authors(node.libraryId).filter { it.numBooks > 0 }
            authors.forEach { names[CarNode.encode(CarNode.Author(node.libraryId, it.id))] = it.name }
            when {
                node.page != null -> CarTree.authors(node.libraryId, CarTree.slice(authors, node.page, CarTree.FOLDER_SIZE))
                authors.size > CarTree.FOLDER_SIZE -> CarTree.pageFolders(authors.size, "Authors") { CarNode.Authors(node.libraryId, it) }
                else -> CarTree.authors(node.libraryId, authors)
            }
        }
        is CarNode.Author -> CarTree.books(allItems(client, node.libraryId, AbsFilter.Author(node.authorId)), downloaded)
        else -> emptyList()
    }

    /** Every item matching [filter] (a series or an author), a few pages at most. */
    private suspend fun allItems(client: AbsClient, libraryId: String, filter: AbsFilter): List<AbsLibraryItem> {
        val all = mutableListOf<AbsLibraryItem>()
        var page = 0
        do {
            val result = client.libraryItems(libraryId, page, limit = CarTree.FOLDER_SIZE, sort = AbsSort.Title, filter = filter)
            all += result.results
            page++
        } while (all.size < result.total && result.results.isNotEmpty() && page < MAX_FILTER_PAGES)
        return all
    }

    private suspend fun bookLibraries(client: AbsClient): List<AbsLibrary> = client.libraries().filter { it.mediaType == "book" }

    private suspend fun downloadedIds(accountId: String): Set<String> =
        downloadDao.observeAll(accountId).first().filter { it.completedAt != null }.mapTo(HashSet()) { it.itemId }

    /**
     * A list from the server, kept for [CACHE_MS]. Failures become a message entry (and aren't
     * kept): signed out on the server, offline, or a server error.
     */
    private suspend fun remote(account: AccountEntity, key: String, load: suspend (AbsClient, Set<String>) -> List<CarEntry>): List<CarEntry> {
        val cacheKey = "${account.id}|$key"
        val now = System.currentTimeMillis()
        cache[cacheKey]?.takeIf { now - it.at in 0..CACHE_MS }?.let { return it.entries }
        if (account.id in accounts.expiredAccountIds.value) return CarTree.message(CarMessage.SignInExpired)
        return try {
            load(accounts.client(account), downloadedIds(account.id)).also { cache[cacheKey] = Cached(now, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: AbsException.Unauthorized) {
            CarTree.message(CarMessage.SignInExpired)
        } catch (_: AbsException.Network) {
            CarTree.message(CarMessage.Offline)
        } catch (_: Exception) {
            CarTree.message(CarMessage.ServerError)
        }
    }

    private companion object {
        const val CACHE_MS = 2 * 60_000L
        const val MAX_FILTER_PAGES = 5
    }
}
