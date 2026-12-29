package com.absreader.feature.library

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.absreader.data.AccountRepository
import com.absreader.data.BookRepository
import com.absreader.sync.ProgressRepository
import com.absreader.sync.abs.AbsFilter
import com.absreader.sync.abs.AbsLibraryItem
import com.absreader.sync.abs.AbsSort
import com.absreader.ui.components.BookGrid
import com.absreader.ui.components.LoadingState
import com.absreader.ui.components.MessageState
import com.absreader.ui.components.UiBook
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class FilteredState(val loading: Boolean = true, val error: String? = null, val items: List<AbsLibraryItem> = emptyList())

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class FilteredBooksViewModel @Inject constructor(
    private val accounts: AccountRepository,
    private val settings: com.absreader.data.prefs.SettingsRepository,
    books: BookRepository,
    progress: ProgressRepository,
) : ViewModel() {
    private val state = MutableStateFlow(FilteredState())
    private var loadedFor: String? = null

    val ui: StateFlow<Pair<FilteredState, List<UiBook>>> = accounts.activeAccount.flatMapLatest { a ->
        if (a == null) return@flatMapLatest flowOf(FilteredState(loading = false) to emptyList())
        val client = accounts.client(a)
        combine(
            state,
            progress.observeAll(a.id).map { l -> l.associateBy { it.itemId } },
            books.observeDownloaded(a.id).map { l -> l.map { it.itemId }.toSet() },
            settings.squareLibraries(a.id),
        ) { s, p, d, square -> s to s.items.map { it.toUiBook(client, p, d, square) } }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FilteredState() to emptyList())

    /** [libraryId] is the library the series or author was picked from; it may not be the saved one. */
    fun load(kind: String, id: String, libraryId: String? = null) {
        val key = "$kind:$id"
        if (loadedFor == key) return
        loadedFor = key
        viewModelScope.launch {
            val (account, client) = accounts.activeClient() ?: return@launch
            try {
                val filter = if (kind == "series") AbsFilter.Series(id) else AbsFilter.Author(id)
                val libraryId = libraryId ?: run {
                    // Same choice as the library screen: a saved or default id only if it's still a book library.
                    val books = client.libraries().filter { it.mediaType == "book" }
                    listOf(settings.libraryId(account.id).first(), account.defaultLibraryId)
                        .firstOrNull { saved -> books.any { it.id == saved } } ?: books.firstOrNull()?.id
                } ?: error("No library.")
                val all = mutableListOf<AbsLibraryItem>()
                var page = 0
                do {
                    val result = client.libraryItems(libraryId, page, limit = 100, sort = AbsSort.Title, filter = filter)
                    all += result.results
                    page++
                } while (all.size < result.total && result.results.isNotEmpty())
                val sorted = if (kind == "series") all.sortedBy { seriesSequence(it) } else all
                state.value = FilteredState(loading = false, items = sorted)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.value = FilteredState(loading = false, error = e.message)
            }
        }
    }

    private fun seriesSequence(item: AbsLibraryItem): Double =
        item.media.metadata.seriesName?.substringAfterLast('#', "")?.trim()?.toDoubleOrNull() ?: Double.MAX_VALUE
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilteredBooksScreen(
    kind: String,
    id: String,
    title: String,
    libraryId: String? = null,
    onBack: () -> Unit,
    openBook: (String) -> Unit,
    viewModel: FilteredBooksViewModel = hiltViewModel(),
) {
    LaunchedEffect(kind, id) { viewModel.load(kind, id, libraryId) }
    val (state, books) = viewModel.ui.collectAsStateWithLifecycle().value
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        val modifier = Modifier.padding(padding)
        when {
            state.loading -> LoadingState(modifier)
            state.error != null -> MessageState(state.error, modifier)
            books.isEmpty() -> MessageState("Nothing here yet.", modifier)
            else -> BookGrid(books, onClick = { openBook(it.itemId) }, modifier = modifier)
        }
    }
}
