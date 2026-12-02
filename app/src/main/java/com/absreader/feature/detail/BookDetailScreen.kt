package com.absreader.feature.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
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
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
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
) {
    val title get() = item?.media?.metadata?.title ?: cached?.title ?: ""
    val format get() = item?.media?.resolvedEbookFormat ?: cached?.ebookFormat
    val supported get() = BookFormat.from(format) != null
    val downloaded get() = cached?.filePath != null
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
) : ViewModel() {

    private val remote = MutableStateFlow<Triple<Boolean, String?, AbsLibraryItem?>>(Triple(true, null, null))
    private val itemId = MutableStateFlow<String?>(null)
    private val _openReader = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val openReader: SharedFlow<String> = _openReader
    private var readAfterDownload = false

    private val connectedTrackers = MutableStateFlow<List<com.absreader.trackers.TrackerId>>(emptyList())

    /** Connected trackers with this book's link (if any). */
    val trackerUi: StateFlow<List<TrackerUi>> = itemId.flatMapLatest { id ->
        val account = accounts.activeAccount.value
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

    fun syncTrackers() = trackerSync.schedule(delaySeconds = 0, force = true)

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
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BookDetailState())

    fun load(id: String) {
        if (itemId.value == id) return
        itemId.value = id
        viewModelScope.launch { connectedTrackers.value = trackers.connected().map { it.id } }
        viewModelScope.launch {
            val (account, client) = accounts.activeClient() ?: return@launch
            // Show "Download" rather than a broken "Read" if the file was deleted outside the app.
            books.verifyDownload(account.id, id)
            try {
                val item = client.item(id)
                books.cache(account.id, item)
                item.userMediaProgress?.let { progress.applyRemote(account.id, it) }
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
        viewModelScope.launch { progress.setFinished(account.id, id, finished) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookDetailScreen(
    itemId: String,
    onBack: () -> Unit,
    onRead: (String) -> Unit,
    openFiltered: (kind: String, id: String, title: String, libraryId: String?) -> Unit,
    viewModel: BookDetailViewModel = hiltViewModel(),
) {
    LaunchedEffect(itemId) { viewModel.load(itemId) }
    LaunchedEffect(Unit) { viewModel.openReader.collect(onRead) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var menu by remember { mutableStateOf(false) }
    var confirmUnread by remember { mutableStateOf(false) }
    if (confirmUnread) {
        com.absreader.ui.components.MarkUnreadDialog(
            state.title.ifBlank { "this book" },
            onConfirm = viewModel::markUnread,
            onDismiss = { confirmUnread = false },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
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
                        if (p != null && (p.isFinished || p.progress > 0)) {
                            DropdownMenuItem(
                                text = { Text("Mark as unread") },
                                onClick = { menu = false; confirmUnread = true },
                            )
                        }
                        if (state.downloaded) {
                            DropdownMenuItem(
                                text = { Text("Remove download") },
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
            else -> DetailContent(state, viewModel, openFiltered, Modifier.padding(padding))
        }
    }
}

@Composable
private fun DetailContent(
    state: BookDetailState,
    viewModel: BookDetailViewModel,
    openFiltered: (kind: String, id: String, title: String, libraryId: String?) -> Unit,
    modifier: Modifier,
) {
    val metadata = state.item?.media?.metadata
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            BookCover(state.coverUrl, state.title, Modifier.width(140.dp))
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

        if (!state.supported) {
            Text(
                if (state.format == null) "This item has no ebook file." else
                    "${state.format!!.uppercase()} isn't supported yet. EPUB, PDF and CBZ are.",
                color = MaterialTheme.colorScheme.error,
            )
        } else {
            ReadButtons(state, viewModel)
        }

        val authors = metadata?.authors.orEmpty().filter { it.id != null }
        val series = metadata?.series.orEmpty().filter { it.id != null }
        if (authors.isNotEmpty() || series.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                authors.forEach { a -> AssistChip(onClick = { openFiltered("author", a.id!!, a.name, state.item?.libraryId ?: state.cached?.libraryId) }, label = { Text(a.name) }) }
                series.forEach { s -> AssistChip(onClick = { openFiltered("series", s.id!!, s.name, state.item?.libraryId ?: state.cached?.libraryId) }, label = { Text(s.name) }) }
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
    }
}

@Composable
private fun ReadButtons(state: BookDetailState, viewModel: BookDetailViewModel) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        when (val d = state.download) {
            is DownloadState.Running, DownloadState.Queued -> {
                val percent = (d as? DownloadState.Running)?.percent ?: -1
                Button(onClick = {}, enabled = false) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(if (percent >= 0) "  Downloading $percent%" else "  Downloading…")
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
                    OutlinedButton(onClick = viewModel::download) { Text("Download") }
                }
                if (d is DownloadState.Failed) {
                    Text(d.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
