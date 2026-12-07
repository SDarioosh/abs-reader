package com.absreader.feature.stats

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.absreader.data.AccountRepository
import com.absreader.trackers.TrackerId
import com.absreader.trackers.TrackerMatcher
import com.absreader.trackers.TrackerRepository
import com.absreader.trackers.hardcover.HardcoverService
import com.absreader.trackers.hardcover.HardcoverShelfBook
import com.absreader.trackers.hardcover.HardcoverStatus
import com.absreader.ui.components.BookCover
import com.absreader.ui.components.IndeterminateProgressBar
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ShelfUi(
    val loading: Boolean = true,
    val error: String? = null,
    val books: List<HardcoverShelfBook> = emptyList(),
    /** Hardcover book ids already matched to a book in the library, to their item ids. */
    val inLibrary: Map<String, String> = emptyMap(),
    /** The book being looked up in the library. */
    val finding: String? = null,
)

@HiltViewModel
class ShelfViewModel @Inject constructor(
    private val hardcover: HardcoverService,
    private val trackers: TrackerRepository,
    private val accounts: AccountRepository,
) : ViewModel() {
    private val _ui = MutableStateFlow(ShelfUi())
    val ui: StateFlow<ShelfUi> = _ui
    private val _open = MutableSharedFlow<String>(extraBufferCapacity = 1)
    /** Item ids to open. */
    val open: SharedFlow<String> = _open
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 2)
    val messages: SharedFlow<String> = _messages
    private var loadedStatus: Int? = null

    fun load(statusId: Int) {
        if (loadedStatus == statusId) return
        loadedStatus = statusId
        viewModelScope.launch {
            _ui.value = ShelfUi(loading = true)
            _ui.value = try {
                val books = hardcover.shelf(listOf(statusId))
                val account = accounts.activeAccount.value
                val linked = if (account == null) emptyMap() else books.mapNotNull { b ->
                    trackers.linkedItem(account.id, TrackerId.Hardcover, b.book.remoteId)?.let { b.book.remoteId to it.itemId }
                }.toMap()
                ShelfUi(loading = false, books = books, inLibrary = linked)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ShelfUi(loading = false, error = e.message ?: "Couldn't load your shelf.")
            }
        }
    }

    /** Opens the book if it's in the library: matched already, or found by title and author. */
    fun openInLibrary(shelf: HardcoverShelfBook) {
        _ui.value.inLibrary[shelf.book.remoteId]?.let { _open.tryEmit(it); return }
        if (_ui.value.finding != null) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(finding = shelf.book.remoteId)
            try {
                val (account, client) = accounts.activeClient() ?: return@launch
                val match = client.libraries().filter { it.mediaType == "book" }.firstNotNullOfOrNull { library ->
                    client.search(library.id, shelf.book.title, limit = 10).firstOrNull { item ->
                        val m = item.media.metadata
                        val title = m.title
                        title != null && TrackerMatcher.isSameBook(title, m.displayAuthor, shelf.book)
                    }
                }
                if (match == null) {
                    _messages.tryEmit("${shelf.book.title} isn't in your Audiobookshelf library.")
                } else {
                    // Remember the match, so progress syncs and next time it opens directly. A book
                    // already linked (perhaps by hand, to another edition's record) keeps its link.
                    if (trackers.link(account.id, match.id, TrackerId.Hardcover) == null) {
                        trackers.link(account.id, match.id, TrackerId.Hardcover, shelf.book, automatic = true)
                    }
                    _ui.value = _ui.value.copy(inLibrary = _ui.value.inLibrary + (shelf.book.remoteId to match.id))
                    _open.tryEmit(match.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.tryEmit(e.message ?: "Couldn't search your library.")
            } finally {
                _ui.value = _ui.value.copy(finding = null)
            }
        }
    }
}

/** A Hardcover shelf (Currently Reading or Want to Read), with the books that are in your library marked. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShelfScreen(statusId: Int, onBack: () -> Unit, openBook: (String) -> Unit, viewModel: ShelfViewModel = hiltViewModel()) {
    LaunchedEffect(statusId) { viewModel.load(statusId) }
    LaunchedEffect(Unit) { viewModel.open.collect(openBook) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { viewModel.messages.collect { snackbar.showSnackbar(it) } }
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(if (statusId == HardcoverStatus.WANT_TO_READ) "Want to Read" else "Currently Reading") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (ui.loading || ui.finding != null) IndeterminateProgressBar(Modifier.fillMaxWidth())
            ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
            if (!ui.loading && ui.error == null && ui.books.isEmpty()) {
                Text("Nothing on this shelf.", modifier = Modifier.padding(16.dp))
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                items(ui.books, key = { it.userBookId }) { shelf ->
                    val inLibrary = shelf.book.remoteId in ui.inLibrary
                    ListItem(
                        leadingContent = { BookCover(shelf.book.coverUrl, shelf.book.title, Modifier.width(40.dp)) },
                        headlineContent = { Text(shelf.book.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            Text(
                                listOfNotNull(shelf.book.author, if (inLibrary) "In your library" else "Tap to find in your library")
                                    .joinToString(" · "),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        modifier = Modifier.clickable(enabled = ui.finding == null) { viewModel.openInLibrary(shelf) },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}
