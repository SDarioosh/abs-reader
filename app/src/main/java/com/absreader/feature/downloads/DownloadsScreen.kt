package com.absreader.feature.downloads

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.absreader.data.AccountRepository
import com.absreader.data.BookRepository
import com.absreader.data.db.BookWithProgress
import com.absreader.download.Downloads
import com.absreader.ui.components.BookCover
import com.absreader.ui.components.MessageState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class DownloadsViewModel @Inject constructor(
    private val accounts: AccountRepository,
    books: BookRepository,
    private val downloads: Downloads,
) : ViewModel() {
    val books: StateFlow<List<BookWithProgress>> = accounts.activeAccount.flatMapLatest { a ->
        if (a == null) flowOf(emptyList()) else books.observeDownloaded(a.id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun coverUrl(itemId: String): String? = accounts.activeAccount.value?.let { accounts.client(it).coverUrl(itemId) }

    fun delete(itemId: String) {
        val a = accounts.activeAccount.value ?: return
        viewModelScope.launch { downloads.delete(a.id, itemId) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(
    openBook: (String) -> Unit,
    readBook: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: DownloadsViewModel = hiltViewModel(),
) {
    val books by viewModel.books.collectAsStateWithLifecycle()
    val context = LocalContext.current
    Scaffold(modifier = modifier, topBar = { TopAppBar(title = { Text("Downloads") }) }) { padding ->
        if (books.isEmpty()) {
            MessageState("Books you download are available offline here.", Modifier.padding(padding))
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            items(books, key = { it.itemId }) { book ->
                ListItem(
                    leadingContent = { BookCover(viewModel.coverUrl(book.itemId), book.title, Modifier.width(48.dp)) },
                    headlineContent = { Text(book.title) },
                    supportingContent = {
                        val progress = when {
                            book.isFinished == true -> "Finished"
                            (book.progress ?: 0.0) > 0 -> "${((book.progress ?: 0.0) * 100).toInt()}%"
                            else -> "Not started"
                        }
                        Text(listOfNotNull(book.author, progress, Formatter.formatShortFileSize(context, book.fileSize)).joinToString(" · "))
                    },
                    trailingContent = {
                        androidx.compose.foundation.layout.Row {
                            IconButton(onClick = { openBook(book.itemId) }) { Icon(Icons.Outlined.Info, "Details") }
                            IconButton(onClick = { viewModel.delete(book.itemId) }) { Icon(Icons.Outlined.Delete, "Remove download") }
                        }
                    },
                    modifier = Modifier.clickable { readBook(book.itemId) },
                )
                HorizontalDivider()
            }
        }
    }
}
