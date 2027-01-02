package com.absreader.feature.downloads

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Refresh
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
import com.absreader.download.AudioDownloadRow
import com.absreader.download.AudioDownloadState
import com.absreader.download.AudioDownloads
import com.absreader.download.Downloads
import com.absreader.ui.components.BookCover
import com.absreader.ui.components.LoadingState
import com.absreader.ui.components.MessageState
import com.absreader.ui.components.readableWidth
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
    private val audioDownloads: AudioDownloads,
    private val player: com.absreader.audio.AudioPlayerController,
) : ViewModel() {
    /** Null until loaded, so an empty list really means no downloads. */
    val books: StateFlow<List<BookWithProgress>?> = accounts.activeAccount.flatMapLatest { a ->
        if (a == null) flowOf(emptyList()) else books.observeDownloaded(a.id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Audiobook downloads, finished or not, apart from ebook files. */
    val audiobooks: StateFlow<List<AudioDownloadRow>?> = accounts.activeAccount.flatMapLatest { a ->
        if (a == null) flowOf(emptyList()) else audioDownloads.observeAll(a.id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun deleteAudio(itemId: String) {
        val a = accounts.activeAccount.value ?: return
        player.onDownloadRemoved(itemId)
        viewModelScope.launch { audioDownloads.delete(a.id, itemId) }
    }

    fun resumeAudio(row: AudioDownloadRow) {
        val a = accounts.activeAccount.value ?: return
        viewModelScope.launch { audioDownloads.enqueue(a.id, row.download.itemId, row.download.title, row.download.author) }
    }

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
    openPlayer: (String) -> Unit = openBook,
    viewModel: DownloadsViewModel = hiltViewModel(),
) {
    val loadedBooks by viewModel.books.collectAsStateWithLifecycle()
    val loadedAudiobooks by viewModel.audiobooks.collectAsStateWithLifecycle()
    val context = LocalContext.current
    Scaffold(modifier = modifier, topBar = { TopAppBar(title = { Text("Downloads") }) }) { padding ->
        val books = loadedBooks
        val audiobooks = loadedAudiobooks
        if (books == null || audiobooks == null) {
            LoadingState(Modifier.padding(padding))
            return@Scaffold
        }
        if (books.isEmpty() && audiobooks.isEmpty()) {
            MessageState("Books and audiobooks you download are available offline here.", Modifier.padding(padding))
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            if (audiobooks.isNotEmpty()) {
                item(key = "audio-header") { SectionTitle("Audiobooks") }
                items(audiobooks, key = { "audio|" + it.download.itemId }) { row ->
                    AudioDownloadItem(
                        row,
                        coverUrl = viewModel.coverUrl(row.download.itemId),
                        onPlay = { openPlayer(row.download.itemId) },
                        onDetails = { openBook(row.download.itemId) },
                        onDelete = { viewModel.deleteAudio(row.download.itemId) },
                        onResume = { viewModel.resumeAudio(row) },
                    )
                    HorizontalDivider(Modifier.readableWidth())
                }
            }
            if (books.isNotEmpty() && audiobooks.isNotEmpty()) {
                item(key = "ebook-header") { SectionTitle("Ebooks") }
            }
            items(books, key = { "ebook|" + it.itemId }) { book ->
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
                    modifier = Modifier.readableWidth().clickable { readBook(book.itemId) },
                )
                HorizontalDivider(Modifier.readableWidth())
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = androidx.compose.material3.MaterialTheme.typography.titleSmall,
        color = androidx.compose.material3.MaterialTheme.colorScheme.primary,
        modifier = Modifier.readableWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

/** One audiobook download: played from the device when finished, otherwise its progress. */
@Composable
private fun AudioDownloadItem(
    row: AudioDownloadRow,
    coverUrl: String?,
    onPlay: () -> Unit,
    onDetails: () -> Unit,
    onDelete: () -> Unit,
    onResume: () -> Unit,
) {
    val context = LocalContext.current
    val state = row.state
    ListItem(
        leadingContent = { BookCover(coverUrl, row.download.title, Modifier.width(48.dp), square = true) },
        headlineContent = { Text(row.download.title) },
        supportingContent = {
            val status = when (state) {
                is AudioDownloadState.Downloaded -> Formatter.formatShortFileSize(context, state.bytes)
                is AudioDownloadState.Running ->
                    if (state.percent >= 0) "Downloading ${state.percent}%" + (if (state.files > 1) " · file ${state.file} of ${state.files}" else "")
                    else "Downloading…"
                is AudioDownloadState.Queued -> if (state.wifiOnly) "Waiting for Wi-Fi" else "Waiting for a connection"
                is AudioDownloadState.Failed -> state.message
                AudioDownloadState.None -> ""
            }
            Column {
                Text(listOfNotNull(row.download.author, status.ifBlank { null }).joinToString(" · "))
                if (state is AudioDownloadState.Running && state.percent >= 0) {
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { state.percent / 100f },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                }
            }
        },
        trailingContent = {
            androidx.compose.foundation.layout.Row {
                if (state is AudioDownloadState.Failed) {
                    IconButton(onClick = onResume) { Icon(Icons.Outlined.Refresh, "Resume download") }
                }
                IconButton(onClick = onDetails) { Icon(Icons.Outlined.Info, "Details") }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Outlined.Delete, if (state is AudioDownloadState.Downloaded) "Remove download" else "Cancel download")
                }
            }
        },
        modifier = Modifier.readableWidth().clickable(enabled = state is AudioDownloadState.Downloaded, onClick = onPlay),
    )
}
