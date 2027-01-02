package com.absreader.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.absreader.sync.abs.AbsSort
import com.absreader.ui.components.BookGrid
import com.absreader.ui.components.BookTile
import com.absreader.ui.components.CollapsingHeader
import com.absreader.ui.components.CollapsingHeaderState
import com.absreader.ui.components.LoadingState
import com.absreader.ui.components.MessageState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    openBook: (String) -> Unit,
    openFiltered: (kind: String, id: String, title: String, libraryId: String?) -> Unit,
    readBook: (String) -> Unit,
    modifier: Modifier = Modifier,
    onSignInAgain: (accountId: String) -> Unit = {},
    openPlayer: (String) -> Unit = openBook,
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val signInExpired by viewModel.signInExpired.collectAsStateWithLifecycle()
    val books by viewModel.books.collectAsStateWithLifecycle()
    val continueReading by viewModel.continueReading.collectAsStateWithLifecycle()
    val continueListening by viewModel.continueListening.collectAsStateWithLifecycle()

    // On a phone held sideways the title, search and tabs would leave no room for books, so they scroll away.
    val short = LocalConfiguration.current.screenHeightDp < 480
    val header = remember { CollapsingHeaderState() }
    LaunchedEffect(state.mode, state.query, state.error, state.libraryId) { header.expand() }

    val searchAndTabs: @Composable () -> Unit = {
        OutlinedTextField(
            value = state.query,
            onValueChange = viewModel::setQuery,
            placeholder = { Text("Search titles, authors, series") },
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = {
                if (state.query.isNotEmpty()) {
                    IconButton(onClick = { viewModel.setQuery("") }) { Icon(Icons.Filled.Clear, "Clear search") }
                }
            },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp),
        )
        if (state.query.isBlank()) {
            PrimaryTabRow(selectedTabIndex = state.mode.ordinal) {
                LibraryMode.entries.forEach { mode ->
                    Tab(
                        selected = state.mode == mode,
                        onClick = { viewModel.setMode(mode) },
                        text = { Text(mode.name) },
                    )
                }
            }
        }
    }

    Scaffold(
        modifier = if (short) modifier.nestedScroll(header) else modifier,
        topBar = {
            val title: @Composable () -> Unit = { LibraryPicker(state, viewModel::selectLibrary) }
            val actions: @Composable RowScope.() -> Unit = {
                if (state.mode == LibraryMode.Books) SortMenu(state.sort, state.descending, viewModel::setSort)
            }
            if (short) {
                CollapsingHeader(header) {
                    TopAppBar(title = title, actions = actions, windowInsets = TopAppBarDefaults.windowInsets.only(WindowInsetsSides.Horizontal))
                    Column(Modifier.windowInsetsPadding(TopAppBarDefaults.windowInsets.only(WindowInsetsSides.Horizontal))) { searchAndTabs() }
                }
            } else {
                TopAppBar(title = title, actions = actions)
            }
        },
    ) { padding ->
        // The sides too: in landscape the camera cutout can be on either of them.
        val direction = LocalLayoutDirection.current
        val sides = PaddingValues(start = padding.calculateStartPadding(direction), end = padding.calculateEndPadding(direction))
        Column(Modifier.padding(top = padding.calculateTopPadding()).padding(sides).fillMaxSize()) {
            if (!short) searchAndTabs()
            PullToRefreshBox(
                isRefreshing = state.loading && (books.isNotEmpty() || state.series.isNotEmpty()),
                onRefresh = viewModel::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                val mode = if (state.query.isNotBlank()) LibraryMode.Books else state.mode
                when {
                    state.error != null && books.isEmpty() && signInExpired ->
                        MessageState(
                            "Your sign-in expired. Sign in again to see your library. Your downloads are still here.",
                            actionLabel = "Sign in again",
                            onAction = { viewModel.activeAccountId()?.let(onSignInAgain) },
                        )
                    state.error != null && books.isEmpty() -> {
                        RetryWhenOnline(viewModel::refresh)
                        MessageState(state.error!!, actionLabel = "Try again", onAction = viewModel::refresh)
                    }
                    state.loading && books.isEmpty() && state.series.isEmpty() && state.authors.isEmpty() ->
                        LoadingState()
                    mode == LibraryMode.Books && books.isEmpty() && continueReading.isEmpty() && continueListening.isEmpty() ->
                        MessageState(emptyMessage(state))
                    mode == LibraryMode.Books -> BookGrid(
                        books = books,
                        onClick = { openBook(it.itemId) },
                        loadingMore = state.loadingMore,
                        canLoadMore = state.canLoadMore,
                        onLoadMore = viewModel::loadMore,
                        header = if (state.query.isBlank() && (continueReading.isNotEmpty() || continueListening.isNotEmpty())) {
                            {
                                if (continueListening.isNotEmpty()) {
                                    item(span = { GridItemSpan(maxLineSpan) }) {
                                        ContinueListeningRow(continueListening, onOpen = { openPlayer(it.itemId) }, onDetails = { openBook(it.itemId) })
                                    }
                                }
                                if (continueReading.isNotEmpty()) {
                                    item(span = { GridItemSpan(maxLineSpan) }) {
                                        // Books read on another device may not be downloaded here yet: show their page instead.
                                        ContinueReadingRow(
                                            continueReading,
                                            onOpen = { b -> if (b.downloaded) readBook(b.itemId) else openBook(b.itemId) },
                                            onRemove = { viewModel.hideFromContinueReading(it.itemId) },
                                            onMarkUnread = { viewModel.markUnread(it.itemId) },
                                        )
                                    }
                                }
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Text(
                                        "All books",
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                                    )
                                }
                                if (books.isEmpty() && !state.loading) {
                                    item(span = { GridItemSpan(maxLineSpan) }) {
                                        Text(
                                            emptyMessage(state),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                                        )
                                    }
                                }
                            }
                        } else null,
                    )
                    mode == LibraryMode.Series -> LazyColumn(Modifier.fillMaxSize()) {
                        items(state.series, key = { it.id }) { series ->
                            ListItem(
                                headlineContent = { Text(series.name) },
                                supportingContent = { Text("${series.books.size} books") },
                                modifier = Modifier.clickable { openFiltered("series", series.id, series.name, state.libraryId) },
                            )
                            HorizontalDivider()
                        }
                    }
                    else -> LazyColumn(Modifier.fillMaxSize()) {
                        items(state.authors, key = { it.id }) { author ->
                            ListItem(
                                headlineContent = { Text(author.name) },
                                supportingContent = { Text("${author.numBooks} books") },
                                modifier = Modifier.clickable { openFiltered("author", author.id, author.name, state.libraryId) },
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}

private fun emptyMessage(state: LibraryUiState) =
    if (state.query.isNotBlank()) "No books match \"${state.query}\"." else "This library has no books yet."

/** Audiobooks in progress. A tap opens the player; a long press offers the book's page. */
@Composable
private fun ContinueListeningRow(
    books: List<com.absreader.ui.components.UiBook>,
    onOpen: (com.absreader.ui.components.UiBook) -> Unit,
    onDetails: (com.absreader.ui.components.UiBook) -> Unit,
) {
    var menuFor by remember { mutableStateOf<String?>(null) }
    Column {
        Text(
            "Continue listening",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
            items(books, key = { it.itemId }) { book ->
                Box {
                    BookTile(
                        book,
                        onClick = { onOpen(book) },
                        modifier = Modifier.width(112.dp),
                        onLongClick = { menuFor = book.itemId },
                        onLongClickLabel = "More options",
                    )
                    DropdownMenu(expanded = menuFor == book.itemId, onDismissRequest = { menuFor = null }) {
                        DropdownMenuItem(
                            text = { Text("Show book") },
                            onClick = { menuFor = null; onDetails(book) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ContinueReadingRow(
    books: List<com.absreader.ui.components.UiBook>,
    onOpen: (com.absreader.ui.components.UiBook) -> Unit,
    onRemove: (com.absreader.ui.components.UiBook) -> Unit,
    onMarkUnread: (com.absreader.ui.components.UiBook) -> Unit,
) {
    var menuFor by remember { mutableStateOf<String?>(null) }
    var confirmUnread by remember { mutableStateOf<com.absreader.ui.components.UiBook?>(null) }
    confirmUnread?.let { book ->
        com.absreader.ui.components.MarkUnreadDialog(
            book.title,
            onConfirm = { onMarkUnread(book) },
            onDismiss = { confirmUnread = null },
        )
    }
    Column {
        Text(
            "Continue reading",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
            items(books, key = { it.itemId }) { book ->
                Box {
                    BookTile(
                        book,
                        onClick = { onOpen(book) },
                        modifier = Modifier.width(112.dp),
                        onLongClick = { menuFor = book.itemId },
                        onLongClickLabel = "More options",
                    )
                    DropdownMenu(expanded = menuFor == book.itemId, onDismissRequest = { menuFor = null }) {
                        DropdownMenuItem(
                            text = { Text("Remove from Continue reading") },
                            onClick = { menuFor = null; onRemove(book) },
                        )
                        DropdownMenuItem(
                            text = { Text("Mark as unread") },
                            onClick = { menuFor = null; confirmUnread = book },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryPicker(state: LibraryUiState, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val current = state.libraries.firstOrNull { it.id == state.libraryId }
    if (state.libraries.size <= 1) {
        Text(current?.name ?: "Library", maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    TextButton(onClick = { open = true }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(current?.name ?: "Library", style = MaterialTheme.typography.titleLarge, maxLines = 1)
            Icon(Icons.Filled.ArrowDropDown, "Choose library")
        }
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        state.libraries.forEach { library ->
            DropdownMenuItem(
                text = { Text(library.name) },
                leadingIcon = { if (library.id == state.libraryId) Icon(Icons.Filled.Check, null) },
                trailingIcon = {
                    if (library.id == state.defaultLibraryId) {
                        Text("Default", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                onClick = {
                    open = false
                    onSelect(library.id)
                },
            )
        }
    }
}

@Composable
private fun SortMenu(sort: AbsSort, descending: Boolean, onChange: (AbsSort, Boolean) -> Unit) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Sort") }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        val labels = mapOf(
            AbsSort.Title to "Title",
            AbsSort.Author to "Author",
            AbsSort.AddedAt to "Recently added",
            AbsSort.PublishedYear to "Published year",
        )
        labels.forEach { (option, label) ->
            DropdownMenuItem(
                text = { Text(label) },
                leadingIcon = { if (option == sort) Icon(Icons.Filled.Check, null) },
                onClick = {
                    open = false
                    // Choosing the active option flips the direction.
                    onChange(option, if (option == sort) !descending else option == AbsSort.AddedAt)
                },
            )
        }
    }
}
