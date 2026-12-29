package com.absreader.feature.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.absreader.data.AccountRepository
import com.absreader.data.BookFormat
import com.absreader.data.BookRepository
import com.absreader.data.db.AccountEntity
import com.absreader.data.db.BookWithProgress
import com.absreader.data.db.ProgressEntity
import com.absreader.data.prefs.SettingsRepository
import com.absreader.sync.ProgressRepository
import com.absreader.sync.abs.AbsAuthor
import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsFilter
import com.absreader.sync.abs.AbsLibrary
import com.absreader.sync.abs.AbsLibraryItem
import com.absreader.sync.abs.AbsSeries
import com.absreader.sync.abs.AbsSort
import com.absreader.ui.components.UiBook
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class LibraryMode { Books, Series, Authors }

data class LibraryUiState(
    val libraries: List<AbsLibrary> = emptyList(),
    val libraryId: String? = null,
    /** The library chosen in Settings to open on launch, if any. */
    val defaultLibraryId: String? = null,
    val mode: LibraryMode = LibraryMode.Books,
    val sort: AbsSort = AbsSort.Title,
    val descending: Boolean = false,
    val query: String = "",
    val items: List<AbsLibraryItem> = emptyList(),
    val total: Int = 0,
    val page: Int = 0,
    val series: List<AbsSeries> = emptyList(),
    val authors: List<AbsAuthor> = emptyList(),
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val error: String? = null,
) {
    val canLoadMore: Boolean get() = query.isBlank() && items.size < total
}

/**
 * Which library to show. A refresh keeps the one being browsed; on launch the app opens the
 * library chosen in Settings, else the last one browsed, else the user's default on the server.
 * Ids of libraries that no longer exist (or aren't book libraries) are skipped.
 */
internal fun pickLibrary(
    libraries: List<AbsLibrary>,
    current: String?,
    pinned: String?,
    lastUsed: String?,
    serverDefault: String?,
): String? = listOf(current, pinned, lastUsed, serverDefault)
    .firstOrNull { id -> id != null && libraries.any { it.id == id } }
    ?: libraries.firstOrNull()?.id

internal fun AbsLibraryItem.toUiBook(
    client: AbsClient?,
    progress: Map<String, ProgressEntity>,
    downloaded: Set<String>,
    squareLibraries: Set<String>,
): UiBook {
    val format = media.resolvedEbookFormat
    val p = progress[id]
    return UiBook(
        itemId = id,
        title = media.metadata.title ?: "Untitled",
        author = media.metadata.displayAuthor,
        coverUrl = client?.coverUrl(id),
        format = format,
        supported = BookFormat.from(format) != null,
        audio = (media.numTracks ?: 0) > 0 || (media.duration ?: 0.0) > 0,
        progress = p?.progress,
        finished = p?.isFinished == true,
        downloaded = id in downloaded,
        squareCover = libraryId in squareLibraries,
    )
}

internal fun BookWithProgress.toUiBook(client: AbsClient?) = UiBook(
    itemId = itemId,
    title = title,
    author = author,
    coverUrl = client?.coverUrl(itemId),
    format = ebookFormat,
    supported = BookFormat.from(ebookFormat) != null,
    progress = progress,
    finished = isFinished == true,
    downloaded = filePath != null,
)

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val accounts: AccountRepository,
    private val settings: SettingsRepository,
    private val bookRepo: BookRepository,
    private val progress: ProgressRepository,
    private val listening: com.absreader.audio.ListeningRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    private val account: StateFlow<AccountEntity?> = accounts.activeAccount

    /** The active account has to sign in again before the library can load. */
    val signInExpired: StateFlow<Boolean> = accounts.activeSignInExpired

    fun activeAccountId(): String? = account.value?.id
    private val client: AbsClient? get() = account.value?.let(accounts::client)

    private val progressMap: Flow<Map<String, ProgressEntity>> = account.flatMapLatest { a ->
        if (a == null) flowOf(emptyMap()) else progress.observeAll(a.id).map { list -> list.associateBy { it.itemId } }
    }
    private val downloadedIds: Flow<Set<String>> = account.flatMapLatest { a ->
        if (a == null) flowOf(emptySet()) else bookRepo.observeDownloaded(a.id).map { list -> list.map { it.itemId }.toSet() }
    }

    private val squareLibraries: Flow<Set<String>> = account.flatMapLatest { a ->
        if (a == null) flowOf(emptySet()) else settings.squareLibraries(a.id)
    }

    val books: StateFlow<List<UiBook>> = combine(_state, progressMap, downloadedIds, squareLibraries) { s, p, d, square ->
        s.items.map { it.toUiBook(client, p, d, square) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val continueReading: StateFlow<List<UiBook>> = account.flatMapLatest { a ->
        if (a == null) flowOf(emptyList()) else bookRepo.observeContinueReading(a.id).map { list ->
            list.map { it.toUiBook(accounts.client(a)) }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Audiobooks in progress, newest first; listening is kept apart from reading. */
    val continueListening: StateFlow<List<UiBook>> = account.flatMapLatest { a ->
        if (a == null) flowOf(emptyList()) else listening.observeContinueListening(a.id).map { list ->
            val client = accounts.client(a)
            list.map { row ->
                UiBook(
                    itemId = row.itemId,
                    title = row.title,
                    author = row.author,
                    coverUrl = client.coverUrl(row.itemId),
                    format = row.ebookFormat,
                    supported = BookFormat.from(row.ebookFormat) != null,
                    audio = true,
                    progress = row.progress,
                    squareCover = true,
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val queryFlow = MutableStateFlow("")
    private var loadJob: Job? = null
    private var moreJob: Job? = null
    private var refreshJob: Job? = null
    /** Whether the server has answered with its libraries, so having none selected means it has none. */
    private var librariesLoaded = false

    init {
        viewModelScope.launch {
            val (sort, desc) = settings.librarySort.first()
            _state.update { it.copy(sort = sort, descending = desc) }
        }
        account.filterNotNull().map { it.id }.distinctUntilChanged().onEach {
            // Another account: its libraries are different, so start from its default.
            _state.update { s -> s.copy(libraryId = null) }
            refresh()
        }.launchIn(viewModelScope)
        account.filterNotNull().flatMapLatest { settings.defaultLibraryId(it.id) }
            .onEach { id -> _state.update { it.copy(defaultLibraryId = id) } }
            .launchIn(viewModelScope)
        queryFlow.drop(1).debounce(350).distinctUntilChanged().onEach { reload() }.launchIn(viewModelScope)
        // Load again once the account has signed back in.
        var wasExpired = false
        signInExpired.onEach { expired ->
            if (wasExpired && !expired) refresh()
            wasExpired = expired
        }.launchIn(viewModelScope)
    }

    /** Reloads libraries, the current page and progress from the server. */
    fun refresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val a = accounts.awaitActiveAccount() ?: return@launch
            val c = accounts.client(a)
            librariesLoaded = false
            _state.update { it.copy(loading = true, error = null) }
            try {
                val libraries = c.libraries().filter { it.mediaType == "book" }
                val pinned = settings.defaultLibraryId(a.id).first()
                val libraryId = pickLibrary(
                    libraries,
                    current = _state.value.libraryId,
                    pinned = pinned,
                    lastUsed = settings.libraryId(a.id).first(),
                    serverDefault = a.defaultLibraryId,
                )
                librariesLoaded = true
                settings.setSquareLibraries(a.id, libraries.filter { it.squareCovers }.map { it.id }.toSet())
                _state.update { it.copy(libraries = libraries, libraryId = libraryId, defaultLibraryId = pinned) }
                reload()
                syncProgress(a, c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message ?: "Couldn't load your library.") }
            }
        }
    }

    private suspend fun syncProgress(a: AccountEntity, c: AbsClient) {
        val all = runCatching { listening.syncAll(a.id) { progress.pullAll(a.id, c) } }.getOrDefault(emptyList())
        // Make sure books in progress elsewhere show up under "Continue reading".
        progress.observeAll(a.id).first()
            .filter { !it.isFinished && !it.hidden && it.progress > 0 && bookRepo.get(a.id, it.itemId) == null }
            .sortedByDescending { it.remoteUpdatedAt }
            .take(20)
            .forEach { p -> runCatching { bookRepo.cache(a.id, c.item(p.itemId)) } }
        // And audiobooks under "Continue listening" (which needs the title from the books table).
        com.absreader.audio.ContinueListening.fromServer(all)
            .filter { bookRepo.get(a.id, it) == null }
            .forEach { id -> runCatching { bookRepo.cache(a.id, c.item(id)) } }
    }

    fun hideFromContinueReading(itemId: String) {
        val a = account.value ?: return
        viewModelScope.launch { progress.hideFromContinueReading(a.id, itemId) }
    }

    fun markUnread(itemId: String) {
        val a = account.value ?: return
        viewModelScope.launch { progress.markUnread(a.id, itemId) }
    }

    fun selectLibrary(id: String) {
        val a = account.value ?: return
        _state.update { it.copy(libraryId = id) }
        viewModelScope.launch { settings.setLibraryId(a.id, id) }
        reload()
    }

    fun setMode(mode: LibraryMode) {
        if (mode == _state.value.mode) return
        _state.update { it.copy(mode = mode) }
        reload()
    }

    fun setSort(sort: AbsSort, descending: Boolean) {
        _state.update { it.copy(sort = sort, descending = descending) }
        viewModelScope.launch { settings.setLibrarySort(sort, descending) }
        reload()
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
        queryFlow.value = query
    }

    private fun reload() {
        loadJob?.cancel()
        // A page still loading belongs to the old library, sort or query.
        moreJob?.cancel()
        _state.update { it.copy(loadingMore = false) }
        loadJob = viewModelScope.launch {
            val c = client ?: return@launch
            val s = _state.value
            val libraryId = s.libraryId ?: run {
                // The libraries couldn't be loaded before (e.g. the server didn't answer): ask again.
                if (!librariesLoaded) {
                    refresh()
                    return@launch
                }
                _state.update { it.copy(loading = false, error = "This server has no book libraries.") }
                return@launch
            }
            _state.update { it.copy(loading = true, error = null) }
            try {
                when {
                    s.query.isNotBlank() -> {
                        val results = c.search(libraryId, s.query.trim())
                        _state.update { it.copy(items = results, total = results.size, page = 0, loading = false) }
                    }
                    s.mode == LibraryMode.Books -> {
                        val page = c.libraryItems(libraryId, 0, sort = s.sort, descending = s.descending, filter = null)
                        _state.update { it.copy(items = page.results, total = page.total, page = 0, loading = false) }
                    }
                    s.mode == LibraryMode.Series -> {
                        val page = c.series(libraryId, 0, limit = 200)
                        _state.update { it.copy(series = page.results, loading = false) }
                    }
                    else -> {
                        val authors = c.authors(libraryId)
                        _state.update { it.copy(authors = authors, loading = false) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message ?: "Couldn't load your library.") }
            }
        }
    }

    fun loadMore() {
        val s = _state.value
        if (s.loadingMore || !s.canLoadMore || s.mode != LibraryMode.Books) return
        val c = client ?: return
        val libraryId = s.libraryId ?: return
        _state.update { it.copy(loadingMore = true) }
        moreJob = viewModelScope.launch {
            try {
                val page = c.libraryItems(libraryId, s.page + 1, sort = s.sort, descending = s.descending, filter = null)
                _state.update { st ->
                    // Appending a page of a different library or sort order would mix two lists.
                    if (st.libraryId != s.libraryId || st.sort != s.sort || st.descending != s.descending ||
                        st.mode != s.mode || st.query != s.query || st.page != s.page
                    ) return@update st.copy(loadingMore = false)
                    val known = st.items.map { it.id }.toSet()
                    st.copy(
                        items = st.items + page.results.filter { it.id !in known },
                        total = page.total,
                        page = s.page + 1,
                        loadingMore = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loadingMore = false, error = e.message) }
            }
        }
    }
}
