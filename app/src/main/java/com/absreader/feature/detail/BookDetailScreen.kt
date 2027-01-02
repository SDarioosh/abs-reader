package com.absreader.feature.detail

import com.absreader.ui.components.LoadingIndicator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.text.HtmlCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.absreader.data.AccountRepository
import com.absreader.data.BookFormat
import com.absreader.data.BookRepository
import com.absreader.data.db.BookEntity
import com.absreader.data.db.ProgressEntity
import com.absreader.download.DownloadState
import com.absreader.download.Downloads
import com.absreader.sync.ProgressRepository
import com.absreader.sync.abs.AbsLibraryItem
import com.absreader.ui.components.BookCover
import com.absreader.ui.components.LoadingState
import com.absreader.ui.components.MessageState
import com.absreader.ui.components.readableWidth
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class BookDetailState(
    val loading: Boolean = true,
    val error: String? = null,
    val item: AbsLibraryItem? = null,
    val cached: BookEntity? = null,
    val progress: ProgressEntity? = null,
    val download: DownloadState = DownloadState.Idle,
    val coverUrl: String? = null,
    val readingMs: Long = 0,
    val squareCover: Boolean = false,
) {
    val title get() = item?.media?.metadata?.title ?: cached?.title ?: ""
    val format get() = item?.media?.resolvedEbookFormat ?: cached?.ebookFormat
    val supported get() = BookFormat.from(format) != null
    val downloaded get() = cached?.filePath != null
    /** The item has audio files the player can stream. */
    val hasAudio get() = (item?.media?.numTracks ?: 0) > 0 || (item?.media?.duration ?: 0.0) > 0
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class BookDetailViewModel @Inject constructor(
    private val accounts: AccountRepository,
    private val books: BookRepository,
    private val progress: ProgressRepository,
    private val downloads: Downloads,
    private val sessions: com.absreader.data.db.ReadingSessionDao,
    private val trackers: com.absreader.trackers.TrackerRepository,
    private val trackerSync: com.absreader.trackers.TrackerSyncScheduler,
    private val hardcoverService: com.absreader.trackers.hardcover.HardcoverService,
    private val trackerCredentials: com.absreader.trackers.TrackerCredentials,
    private val annotationDao: com.absreader.data.db.AnnotationDao,
    private val listeningRepo: com.absreader.audio.ListeningRepository,
    private val player: com.absreader.audio.AudioPlayerController,
    private val audioDownloads: com.absreader.download.AudioDownloads,
    private val settings: com.absreader.data.prefs.SettingsRepository,
) : ViewModel() {

    private val remote = MutableStateFlow<Triple<Boolean, String?, AbsLibraryItem?>>(Triple(true, null, null))
    private val itemId = MutableStateFlow<String?>(null)
    private val _openReader = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val openReader: SharedFlow<String> = _openReader
    private var readAfterDownload = false

    private val connectedTrackers = MutableStateFlow<List<com.absreader.trackers.TrackerId>>(emptyList())

    /** Connected trackers with this book's link (if any). */
    val trackerUi: StateFlow<List<TrackerUi>> = combine(itemId, accounts.activeAccount) { id, account -> id to account }.flatMapLatest { (id, account) ->
        if (id == null || account == null) flowOf(emptyList())
        else combine(connectedTrackers, trackers.observeLinks(account.id, id)) { connected, links ->
            connected.map { t -> TrackerUi(t, links.firstOrNull { it.tracker == t.name }) }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    suspend fun searchTracker(id: com.absreader.trackers.TrackerId, query: String): Result<List<com.absreader.trackers.TrackerBook>> =
        runCatching { trackers.search(id, query) }

    fun linkTracker(id: com.absreader.trackers.TrackerId, book: com.absreader.trackers.TrackerBook) {
        val account = accounts.activeAccount.value ?: return
        val item = itemId.value ?: return
        viewModelScope.launch { trackers.link(account.id, item, id, book) }
    }

    fun unlinkTracker(id: com.absreader.trackers.TrackerId) {
        val account = accounts.activeAccount.value ?: return
        val item = itemId.value ?: return
        viewModelScope.launch { trackers.unlink(account.id, item, id) }
    }

    fun toggleTracker(link: com.absreader.data.db.TrackerLinkEntity, enabled: Boolean) {
        viewModelScope.launch { trackers.setEnabled(link, enabled) }
    }

    /** Sends this book's progress again even if it hasn't moved. */
    fun syncTrackers() {
        val account = accounts.activeAccount.value ?: return
        val item = itemId.value ?: return
        trackerSync.schedule(delaySeconds = 0, force = true, only = com.absreader.trackers.BookKey(account.id, item))
    }

    // --- Hardcover ---------------------------------------------------------------------------

    private val _hardcover = MutableStateFlow(HardcoverPanelState())
    val hardcover: StateFlow<HardcoverPanelState> = _hardcover
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages
    private var hardcoverBookId: String? = null

    /** The rating dialog, opened from the panel or after "Mark as finished". */
    private val _rateDialog = MutableStateFlow<Boolean?>(null)
    /** Non-null while the dialog is open; true when it also marks the book finished. */
    val rateDialog: StateFlow<Boolean?> = _rateDialog

    /** Highlights already on (and waiting for) the Hardcover journal. */
    val journalCounts: StateFlow<Pair<Int, Int>> = combine(itemId, accounts.activeAccount) { id, account -> id to account }.flatMapLatest { (id, account) ->
        if (id == null || account == null) flowOf(0 to 0)
        else combine(annotationDao.observeJournalPosted(account.id, id), annotationDao.observeJournalPending(account.id, id)) { a, b -> a to b }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0 to 0)

    private fun hardcoverLink() = trackerUi.value.firstOrNull { it.id == com.absreader.trackers.TrackerId.Hardcover }?.link

    /** Loads catalog details, your entry and your lists for the matched book. Each part fails on its own. */
    fun refreshHardcover(force: Boolean = false) {
        val link = hardcoverLink() ?: run { _hardcover.value = HardcoverPanelState(); hardcoverBookId = null; return }
        if (!force && hardcoverBookId == link.remoteBookId) return
        hardcoverBookId = link.remoteBookId
        val bookId = link.remoteBookId.toIntOrNull() ?: return
        _hardcover.value = HardcoverPanelState(loading = true)
        viewModelScope.launch {
            val details = runCatching { hardcoverService.details(bookId) }
            val entry = runCatching { hardcoverService.entry(bookId) }
            val lists = runCatching { hardcoverService.listsFor(bookId) }
            listOf(details, entry, lists).forEach { r -> r.exceptionOrNull()?.let { if (it is CancellationException) throw it } }
            _hardcover.value = HardcoverPanelState(
                loading = false,
                details = details.getOrNull(),
                entry = entry.getOrNull(),
                entryLoaded = entry.isSuccess,
                lists = lists.getOrNull(),
                error = (entry.exceptionOrNull() ?: details.exceptionOrNull())?.message,
                listsError = lists.exceptionOrNull()?.message,
            )
        }
    }

    fun setHardcoverStatus(statusId: Int) {
        val link = hardcoverLink() ?: return
        val bookId = link.remoteBookId.toIntOrNull() ?: return
        viewModelScope.launch {
            try {
                hardcoverService.setStatus(bookId, link.editionId?.toIntOrNull(), statusId)
                hardcoverService.invalidateStats()
                _hardcover.value = _hardcover.value.copy(entry = runCatching { hardcoverService.entry(bookId) }.getOrNull(), entryLoaded = true)
                _messages.tryEmit(if (statusId == com.absreader.trackers.hardcover.HardcoverStatus.WANT_TO_READ) "Added to Want to Read" else "Updated on Hardcover")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.tryEmit(e.message ?: "Couldn't update Hardcover.")
            }
        }
    }

    fun openRateDialog(markFinished: Boolean = false) {
        _rateDialog.value = markFinished
    }

    /** [update] is what the dialog changed; null when nothing did. */
    fun answerRateDialog(confirmed: Boolean, update: com.absreader.trackers.hardcover.RatingUpdate?) {
        val markFinished = _rateDialog.value ?: return
        _rateDialog.value = null
        if (!confirmed) return
        val account = accounts.activeAccount.value ?: return
        val id = itemId.value ?: return
        viewModelScope.launch {
            if (markFinished) progress.setFinished(account.id, id, true)
            update ?: return@launch
            if (trackers.rate(account.id, id, update)) {
                // Show it right away; the sync sends it (now, or once online), then the panel reloads.
                _hardcover.update { state ->
                    state.copy(entry = state.entry?.let { e -> withRating(e, update) })
                }
                _messages.tryEmit("Rating saved to Hardcover")
            }
        }
    }

    private fun withRating(e: com.absreader.trackers.hardcover.HardcoverEntry, u: com.absreader.trackers.hardcover.RatingUpdate) = e.copy(
        rating = when (u.rating) {
            null -> e.rating
            com.absreader.trackers.hardcover.RatingUpdate.CLEAR_RATING -> null
            else -> u.rating
        },
        review = when (u.review) {
            null -> e.review
            "" -> null
            else -> u.review
        },
        reviewHasSpoilers = if (u.review != null) u.spoilers && u.review.isNotEmpty() else e.reviewHasSpoilers,
    )

    /** Lists with a change on its way to Hardcover; tapping them again is ignored until it lands. */
    private val listsInFlight = mutableSetOf<Int>()

    fun setOnList(list: com.absreader.trackers.hardcover.HardcoverList, on: Boolean) {
        val link = hardcoverLink() ?: return
        val bookId = link.remoteBookId.toIntOrNull() ?: return
        val current = _hardcover.value.lists ?: return
        if (on == list.id in current.listBookIds) return
        if (!listsInFlight.add(list.id)) return
        viewModelScope.launch {
            try {
                if (on) {
                    val entryId = hardcoverService.addToList(list.id, bookId, link.editionId?.toIntOrNull())
                    updateListIds { it + (list.id to (entryId ?: 0)) }
                } else {
                    current.listBookIds[list.id]?.let { hardcoverService.removeFromList(it) }
                    updateListIds { it - list.id }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.tryEmit(e.message ?: "Couldn't update the list.")
            } finally {
                listsInFlight.remove(list.id)
            }
        }
    }

    /** Applies one list change to the latest state, so changes finishing out of order all stick. */
    private fun updateListIds(change: (Map<Int, Int>) -> Map<Int, Int>) = _hardcover.update { state ->
        state.copy(lists = state.lists?.let { it.copy(listBookIds = change(it.listBookIds)) })
    }

    /** Hardcover already says it's read: mark it here without asking for a rating again. */
    fun setFinishedLocally() {
        val account = accounts.activeAccount.value ?: return
        val id = itemId.value ?: return
        viewModelScope.launch { progress.setFinished(account.id, id, true) }
    }

    fun postHighlights() {
        val account = accounts.activeAccount.value ?: return
        val id = itemId.value ?: return
        viewModelScope.launch {
            val n = trackers.postHighlightsToJournal(account.id, id)
            _messages.tryEmit(if (n == 0) "No new highlights to post" else "Posting $n highlights to your Hardcover journal")
        }
    }


    // Combined with the account: right after a cold start it may not have loaded yet.
    val state: StateFlow<BookDetailState> = combine(itemId, accounts.activeAccount) { id, account -> id to account }.flatMapLatest { (id, account) ->
        if (id == null || account == null) return@flatMapLatest flowOf(BookDetailState())
        combine(
            remote,
            books.observe(account.id, id),
            progress.observe(account.id, id),
            downloads.observe(account.id, id),
            sessions.observeBookTime(account.id, id),
        ) { (loading, error, item), cached, p, d, readingMs ->
            BookDetailState(loading, error, item, cached, p, d, accounts.client(account).coverUrl(id, 800), readingMs)
        }.combine(settings.squareLibraries(account.id)) { s, square ->
            s.copy(squareCover = (s.item?.libraryId ?: s.cached?.libraryId) in square)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BookDetailState())

    /** Where listening stands, kept apart from reading: they go to Hardcover as separate reads. */
    val listening: StateFlow<com.absreader.data.db.ListeningEntity?> =
        combine(itemId, accounts.activeAccount) { id, account -> id to account }.flatMapLatest { (id, account) ->
            if (id == null || account == null) flowOf(null) else listeningRepo.observe(account.id, id)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Starts (or resumes) the audiobook; the screen then opens the player. */
    fun listen() {
        player.play(itemId.value ?: return)
    }

    /** The audiobook's download, separate from the ebook's ([state]'s `download`). */
    val audioDownload: StateFlow<com.absreader.download.AudioDownloadState> =
        combine(itemId, accounts.activeAccount) { id, account -> id to account }.flatMapLatest { (id, account) ->
            if (id == null || account == null) flowOf(com.absreader.download.AudioDownloadState.None)
            else audioDownloads.observe(account.id, id)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.absreader.download.AudioDownloadState.None)

    fun downloadAudio() {
        val account = accounts.activeAccount.value ?: return
        val id = itemId.value ?: return
        val s = state.value
        val title = s.title.ifBlank { "Untitled" }
        val author = s.item?.media?.metadata?.displayAuthor ?: s.cached?.author
        viewModelScope.launch { audioDownloads.enqueue(account.id, id, title, author) }
    }

    fun cancelAudioDownload() {
        val account = accounts.activeAccount.value ?: return
        val id = itemId.value ?: return
        viewModelScope.launch { audioDownloads.cancel(account.id, id) }
    }

    fun deleteAudioDownload() {
        val account = accounts.activeAccount.value ?: return
        val id = itemId.value ?: return
        player.onDownloadRemoved(id)
        viewModelScope.launch { audioDownloads.delete(account.id, id) }
    }

    fun load(id: String) {
        if (itemId.value == id) return
        itemId.value = id
        viewModelScope.launch { connectedTrackers.value = trackers.connected().map { it.id } }
        viewModelScope.launch {
            trackerUi.map { list -> list.firstOrNull { it.id == com.absreader.trackers.TrackerId.Hardcover }?.link?.remoteBookId }
                .distinctUntilChanged()
                .collect { refreshHardcover() }
        }
        viewModelScope.launch {
            // Once a queued rating reaches Hardcover, show the entry as Hardcover now has it (a book
            // that wasn't on any shelf gets one by being rated).
            var wasPending = false
            trackerUi.map { list -> list.firstOrNull { it.id == com.absreader.trackers.TrackerId.Hardcover }?.link?.ratingPending == true }
                .distinctUntilChanged()
                .collect { pending ->
                    if (wasPending && !pending) refreshHardcover(force = true)
                    wasPending = pending
                }
        }
        viewModelScope.launch {
            val (account, client) = accounts.activeClient() ?: return@launch
            // Show "Download" rather than a broken "Read" if the file was deleted outside the app.
            books.verifyDownload(account.id, id)
            try {
                val item = client.item(id)
                books.cache(account.id, item)
                item.userMediaProgress?.let {
                    progress.applyRemote(account.id, it)
                    listeningRepo.applyRemote(account.id, it)
                }
                remote.value = Triple(false, null, item)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Offline: fall back to what we cached.
                val cached = books.get(account.id, id)
                remote.value = Triple(false, if (cached == null) e.message else null, null)
            }
        }
        // Open the reader once a download started from "Read" finishes.
        viewModelScope.launch {
            state.filter { it.downloaded && readAfterDownload }.collect {
                readAfterDownload = false
                _openReader.tryEmit(id)
            }
        }
    }

    fun read() {
        val s = state.value
        val id = itemId.value ?: return
        if (s.downloaded) {
            _openReader.tryEmit(id)
        } else {
            readAfterDownload = true
            download()
        }
    }

    fun download() {
        val account = accounts.activeAccount.value ?: return
        downloads.enqueue(account.id, itemId.value ?: return)
    }

    fun cancelDownload() {
        val account = accounts.activeAccount.value ?: return
        readAfterDownload = false
        downloads.cancel(account.id, itemId.value ?: return)
    }

    fun deleteDownload() {
        val account = accounts.activeAccount.value ?: return
        val id = itemId.value ?: return
        viewModelScope.launch { downloads.delete(account.id, id) }
    }

    fun markUnread() {
        val account = accounts.activeAccount.value ?: return
        val id = itemId.value ?: return
        viewModelScope.launch { progress.markUnread(account.id, id) }
    }

    fun hideFromContinueReading() {
        val account = accounts.activeAccount.value ?: return
        val id = itemId.value ?: return
        viewModelScope.launch { progress.hideFromContinueReading(account.id, id) }
    }

    fun setFinished(finished: Boolean) {
        val account = accounts.activeAccount.value ?: return
        val id = itemId.value ?: return
        viewModelScope.launch {
            progress.setFinished(account.id, id, finished)
            // As in the reader: the book is finished whatever the answer, then the rating is offered.
            if (finished && hardcoverLink() != null && trackerCredentials.askRatingOnFinish.first()) {
                openRateDialog()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookDetailScreen(
    itemId: String,
    onBack: () -> Unit,
    onRead: (String) -> Unit,
    openFiltered: (kind: String, id: String, title: String, libraryId: String?) -> Unit,
    onListen: (String) -> Unit = {},
    viewModel: BookDetailViewModel = hiltViewModel(),
) {
    LaunchedEffect(itemId) { viewModel.load(itemId) }
    LaunchedEffect(Unit) { viewModel.openReader.collect(onRead) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var menu by remember { mutableStateOf(false) }
    var confirmUnread by remember { mutableStateOf(false) }
    val snackbar = remember { androidx.compose.material3.SnackbarHostState() }
    LaunchedEffect(Unit) { viewModel.messages.collect { snackbar.showSnackbar(it) } }
    val rateDialog by viewModel.rateDialog.collectAsStateWithLifecycle()
    val hardcover by viewModel.hardcover.collectAsStateWithLifecycle()
    rateDialog?.let { markFinished ->
        com.absreader.feature.hardcover.RateBookDialog(
            title = state.title.ifBlank { "this book" },
            initialRating = hardcover.entry?.rating,
            initialReview = hardcover.entry?.review,
            initialSpoilers = hardcover.entry?.reviewHasSpoilers == true,
            markFinished = markFinished,
            onConfirm = { update -> viewModel.answerRateDialog(true, update) },
            onDismiss = { viewModel.answerRateDialog(false, null) },
        )
    }
    if (confirmUnread) {
        com.absreader.ui.components.MarkUnreadDialog(
            state.title.ifBlank { "this book" },
            onConfirm = viewModel::markUnread,
            onDismiss = { confirmUnread = false },
        )
    }

    Scaffold(
        snackbarHost = { androidx.compose.material3.SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    val listening by viewModel.listening.collectAsStateWithLifecycle()
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        val finished = state.progress?.isFinished == true
                        DropdownMenuItem(
                            text = { Text(if (finished) "Mark as not finished" else "Mark as finished") },
                            onClick = { menu = false; viewModel.setFinished(!finished) },
                        )
                        val p = state.progress
                        if (p != null && !p.isFinished && !p.hidden && p.progress > 0) {
                            DropdownMenuItem(
                                text = { Text("Remove from Continue reading") },
                                onClick = { menu = false; viewModel.hideFromContinueReading() },
                            )
                        }
                        // Unread forgets the listening position too, which may be all there is.
                        val listened = listening?.let { it.currentTime > 0 || it.isFinished } == true
                        if (listened || p != null && (p.isFinished || p.progress > 0)) {
                            DropdownMenuItem(
                                text = { Text("Mark as unread") },
                                onClick = { menu = false; confirmUnread = true },
                            )
                        }
                        if (state.downloaded) {
                            DropdownMenuItem(
                                text = { Text(if (state.hasAudio) "Remove ebook download" else "Remove download") },
                                onClick = { menu = false; viewModel.deleteDownload() },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        when {
            state.loading && state.cached == null -> LoadingState(Modifier.padding(padding))
            state.error != null -> MessageState(state.error!!, Modifier.padding(padding))
            else -> DetailContent(state, viewModel, openFiltered, { onListen(itemId) }, Modifier.padding(padding))
        }
    }
}

@Composable
private fun DetailContent(
    state: BookDetailState,
    viewModel: BookDetailViewModel,
    openFiltered: (kind: String, id: String, title: String, libraryId: String?) -> Unit,
    onListen: () -> Unit,
    modifier: Modifier,
) {
    val metadata = state.item?.media?.metadata
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .readableWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            BookCover(state.coverUrl, state.title, Modifier.width(140.dp), square = state.squareCover, fit = state.squareCover && !state.hasAudio)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(state.title, style = MaterialTheme.typography.headlineSmall)
                metadata?.subtitle?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                (metadata?.displayAuthor ?: state.cached?.author)?.let {
                    Text(it, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                }
                (metadata?.displaySeries ?: state.cached?.series)?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
                listOfNotNull(metadata?.publishedYear, metadata?.publisher, state.format?.uppercase())
                    .joinToString(" · ").takeIf { it.isNotEmpty() }
                    ?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }

        state.progress?.let { p ->
            Column {
                LinearProgressIndicator(progress = { p.progress.toFloat() }, modifier = Modifier.fillMaxWidth())
                Text(
                    listOfNotNull(
                        if (p.isFinished) "Finished" else "${(p.progress * 100).toInt()}% read",
                        state.readingMs.takeIf { it >= 60_000 }?.let {
                            com.absreader.stats.ReadingStatsCalculator.formatDuration(it) + " spent reading"
                        },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }

        val audioDownload by viewModel.audioDownload.collectAsStateWithLifecycle()
        // Offline the item isn't loaded, but a downloaded audiobook still plays.
        val hasAudio = state.hasAudio || audioDownload != com.absreader.download.AudioDownloadState.None
        if (hasAudio) {
            val listening by viewModel.listening.collectAsStateWithLifecycle()
            // Android 13+ hides the download's progress notification (and its Pause button) until
            // the app may post notifications. The download runs either way.
            val context = androidx.compose.ui.platform.LocalContext.current
            val notifications = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
            ) {}
            ListenButton(
                listening,
                audioDownload,
                onListen = {
                    viewModel.listen()
                    onListen()
                },
                onDownload = {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
                        androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    }
                    viewModel.downloadAudio()
                },
                onCancel = viewModel::cancelAudioDownload,
                onDelete = viewModel::deleteAudioDownload,
            )
        }
        if (!state.supported) {
            // An audiobook without an ebook is normal; only say so when there's nothing to play either.
            if (state.format != null || !hasAudio) {
                Text(
                    if (state.format == null) "This item has no ebook file." else
                        "${state.format!!.uppercase()} isn't supported yet. EPUB, PDF and CBZ are.",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        } else {
            ReadButtons(state, viewModel)
        }

        val authors = metadata?.authors.orEmpty().filter { it.id != null }
        val series = metadata?.series.orEmpty().filter { it.id != null }
        if (authors.isNotEmpty() || series.isNotEmpty()) {
            // Chips keep 48 dp of touch height, so the rows are already spaced.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                authors.forEach { a -> AssistChip(onClick = { openFiltered("author", a.id!!, a.name, state.item?.libraryId ?: state.cached?.libraryId) }, label = { Text(a.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }) }
                series.forEach { s -> AssistChip(onClick = { openFiltered("series", s.id!!, s.name, state.item?.libraryId ?: state.cached?.libraryId) }, label = { Text(s.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }) }
            }
        }

        (metadata?.description ?: state.cached?.description)?.let { html ->
            Text(
                HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT).toString().trim(),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        metadata?.genres?.takeIf { it.isNotEmpty() }?.let {
            Text(it.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        }

        val trackerUi by viewModel.trackerUi.collectAsStateWithLifecycle()
        TrackerSection(
            trackers = trackerUi,
            defaultQuery = metadata?.isbn ?: listOfNotNull(state.title, metadata?.displayAuthor).joinToString(" "),
            search = viewModel::searchTracker,
            onLink = viewModel::linkTracker,
            onUnlink = viewModel::unlinkTracker,
            onToggle = viewModel::toggleTracker,
            onSync = viewModel::syncTrackers,
        )
        if (trackerUi.any { it.id == com.absreader.trackers.TrackerId.Hardcover && it.link != null }) {
            val hardcover by viewModel.hardcover.collectAsStateWithLifecycle()
            val journal by viewModel.journalCounts.collectAsStateWithLifecycle()
            HardcoverPanel(
                state = hardcover,
                localFinished = state.progress?.isFinished == true,
                hasAbsDescription = !(metadata?.description ?: state.cached?.description).isNullOrBlank(),
                journalPosted = journal.first,
                journalPending = journal.second,
                onWantToRead = { viewModel.setHardcoverStatus(com.absreader.trackers.hardcover.HardcoverStatus.WANT_TO_READ) },
                onRate = { viewModel.openRateDialog() },
                onMarkFinishedHere = { viewModel.setFinishedLocally() },
                onSetList = viewModel::setOnList,
                onPostHighlights = viewModel::postHighlights,
                onRetry = { viewModel.refreshHardcover(force = true) },
            )
        }
    }
}

@Composable
private fun ListenButton(
    listening: com.absreader.data.db.ListeningEntity?,
    download: com.absreader.download.AudioDownloadState,
    onListen: () -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (listening != null && (listening.currentTime > 0 || listening.isFinished)) {
            LinearProgressIndicator(progress = { listening.progress.toFloat() }, modifier = Modifier.fillMaxWidth())
            Text(
                if (listening.isFinished) "Finished listening"
                else "${(listening.progress * 100).toInt()}% listened · " +
                    com.absreader.audio.formatLength(listening.duration - listening.currentTime) + " left",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = onListen) {
                Icon(Icons.Filled.Headphones, null)
                val started = listening != null && listening.currentTime > 0 && !listening.isFinished
                Text(if (started) "  Continue listening" else "  Listen")
            }
            AudioDownloadButtons(download, onDownload, onCancel, onDelete)
        }
        when (download) {
            is com.absreader.download.AudioDownloadState.Failed ->
                Text(download.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            is com.absreader.download.AudioDownloadState.Queued ->
                Text(
                    if (download.wifiOnly) "Waiting for Wi-Fi. You can change this in Settings." else "Waiting for a connection.",
                    style = MaterialTheme.typography.bodySmall,
                )
            is com.absreader.download.AudioDownloadState.Downloaded ->
                Text("Downloaded · plays without a connection", style = MaterialTheme.typography.bodySmall)
            else -> Unit
        }
    }
}

/** Download, Downloading n% (with Cancel) or Delete download, for the audio files only. */
@Composable
private fun AudioDownloadButtons(
    download: com.absreader.download.AudioDownloadState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    when (download) {
        com.absreader.download.AudioDownloadState.None ->
            OutlinedButton(onClick = onDownload) { Text("Download") }
        is com.absreader.download.AudioDownloadState.Queued, is com.absreader.download.AudioDownloadState.Running -> {
            val percent = (download as? com.absreader.download.AudioDownloadState.Running)?.percent ?: -1
            OutlinedButton(onClick = onCancel) {
                LoadingIndicator(small = 18.dp)
                Text(if (percent >= 0) "  Downloading $percent% · Cancel" else "  Downloading… · Cancel")
            }
        }
        is com.absreader.download.AudioDownloadState.Failed -> {
            OutlinedButton(onClick = onDownload) { Text("Resume download") }
            androidx.compose.material3.TextButton(onClick = onCancel) { Text("Cancel") }
        }
        is com.absreader.download.AudioDownloadState.Downloaded ->
            OutlinedButton(onClick = onDelete) { Text("Delete download") }
    }
}

@Composable
private fun ReadButtons(state: BookDetailState, viewModel: BookDetailViewModel) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        when (val d = state.download) {
            is DownloadState.Running, DownloadState.Queued -> {
                val percent = (d as? DownloadState.Running)?.percent ?: -1
                Button(onClick = {}, enabled = false) {
                    LoadingIndicator(small = 18.dp)
                    Text(
                        when {
                            d == DownloadState.Queued -> "  Waiting…"
                            percent >= 0 -> "  Downloading $percent%"
                            else -> "  Downloading…"
                        },
                    )
                }
                OutlinedButton(onClick = viewModel::cancelDownload) { Text("Cancel") }
            }
            else -> {
                Button(onClick = viewModel::read) {
                    Icon(Icons.AutoMirrored.Filled.MenuBook, null)
                    val started = (state.progress?.progress ?: 0.0) > 0
                    Text(if (started) "  Continue reading" else "  Read")
                }
                if (!state.downloaded) {
                    // "Download" next to Listen is the audiobook's; this one is the ebook file's.
                    OutlinedButton(onClick = viewModel::download) { Text(if (state.hasAudio) "Download ebook" else "Download") }
                }
                if (d is DownloadState.Failed) {
                    Text(d.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    if (state.download == DownloadState.Queued) {
        Text("Waiting for a connection.", style = MaterialTheme.typography.bodySmall)
    }
}
