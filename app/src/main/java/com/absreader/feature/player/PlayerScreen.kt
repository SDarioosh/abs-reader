package com.absreader.feature.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Forward5
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material.icons.filled.Replay5
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.absreader.audio.AudioPlayerController
import com.absreader.audio.BookmarkRepository
import com.absreader.data.db.BookmarkEntity
import com.absreader.data.prefs.ListeningSettings
import com.absreader.ui.theme.LocalEInk
import com.absreader.audio.AudioSleepTimer
import com.absreader.audio.AudioState
import com.absreader.audio.formatClock
import com.absreader.audio.formatLength
import com.absreader.ui.components.BookCover
import com.absreader.ui.components.LoadingIndicator
import com.absreader.ui.components.readableWidth
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class PlayerViewModel @Inject constructor(
    private val player: AudioPlayerController,
    private val bookmarkRepo: BookmarkRepository,
) : ViewModel() {
    val state: StateFlow<AudioState> = player.state
    val listeningSettings: StateFlow<ListeningSettings> = player.listeningSettings

    /** The loaded book's bookmarks, in book order. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val bookmarks: StateFlow<List<BookmarkEntity>> = player.state
        .map { it.accountId to it.itemId }
        .distinctUntilChanged()
        .flatMapLatest { (accountId, itemId) ->
            if (accountId == null || itemId == null) flowOf(emptyList()) else bookmarkRepo.observe(accountId, itemId)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun addBookmark(positionSeconds: Double, title: String) {
        val s = state.value
        val accountId = s.accountId ?: return
        val itemId = s.itemId ?: return
        viewModelScope.launch { bookmarkRepo.add(accountId, itemId, positionSeconds, title) }
    }

    fun renameBookmark(bookmark: BookmarkEntity, title: String) = viewModelScope.launch { bookmarkRepo.rename(bookmark, title) }
    fun deleteBookmark(bookmark: BookmarkEntity) = viewModelScope.launch { bookmarkRepo.delete(bookmark) }
    fun jumpBack() = player.jumpBack()
    fun jumpForward() = player.jumpForward()

    /** Opens [itemId] without starting it, unless it's what is already loaded. */
    fun open(itemId: String) = player.open(itemId, playWhenReady = false)
    fun retry(itemId: String) = player.open(itemId, playWhenReady = true)
    fun togglePlay() = player.togglePlay()
    fun jump(seconds: Double) = player.jump(seconds)
    fun seekTo(seconds: Double) = player.seekTo(seconds)
    fun previousChapter() = player.previousChapter()
    fun nextChapter() = player.nextChapter()
    fun setSpeed(speed: Float) = player.setSpeed(speed)
    fun sleepIn(minutes: Int?) = player.setSleepTimer(minutes)
    fun sleepAtChapterEnd() = player.setSleepTimer(null, endOfChapter = true)
    fun stop() = player.stop()
}

private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.1f, 1.2f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
private val SLEEP_MINUTES = listOf(5, 10, 15, 30, 45, 60)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(itemId: String, onBack: () -> Unit, viewModel: PlayerViewModel = hiltViewModel()) {
    LaunchedEffect(itemId) { viewModel.open(itemId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by viewModel.listeningSettings.collectAsStateWithLifecycle()
    val bookmarks by viewModel.bookmarks.collectAsStateWithLifecycle()
    var showChapters by remember { mutableStateOf(false) }
    var showBookmarks by remember { mutableStateOf(false) }
    // Locked: the controls ignore taps (in a pocket, or a child holding the phone). The lock stays tappable.
    var locked by rememberSaveable { mutableStateOf(false) }
    val ready = state.active && !state.loading && state.itemId == itemId && state.duration > 0

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconToggleButton(checked = locked, onCheckedChange = { locked = it }) {
                        Icon(
                            if (locked) Icons.Filled.Lock else Icons.Filled.LockOpen,
                            if (locked) "Unlock the controls" else "Lock the controls",
                        )
                    }
                    if (ready) {
                        IconButton(onClick = { showBookmarks = true }, enabled = !locked) { Icon(Icons.Outlined.BookmarkBorder, "Bookmarks") }
                    }
                    if (state.chapters.isNotEmpty()) {
                        IconButton(onClick = { showChapters = true }, enabled = !locked) { Icon(Icons.AutoMirrored.Filled.List, "Chapters") }
                    }
                    if (state.active && !state.loading) {
                        TextButton(onClick = { viewModel.stop(); onBack() }, enabled = !locked) { Text("Stop") }
                    }
                },
            )
        },
    ) { padding ->
        val details: @Composable () -> Unit = {
            Text(
                state.title ?: "",
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            state.author?.let { Text(it, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
            if (state.local) {
                Text("Playing the download", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            when {
                state.loading -> LoadingIndicator()
                state.error != null && state.duration <= 0 -> {
                    Text(state.error!!, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                    TextButton(onClick = { viewModel.retry(itemId) }) { Text("Try again") }
                }
                else -> PlayerControls(state, settings, enabled = !locked, viewModel)
            }
            if (locked) {
                Text(
                    "Controls locked. Tap the lock to use them.",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            // A phone or small tablet on its side is too short for the cover above the controls.
            if (maxHeight < 600.dp && maxWidth >= 600.dp) {
                Row(
                    Modifier.fillMaxSize().padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(2f).fillMaxHeight().padding(bottom = 8.dp), contentAlignment = Alignment.Center) {
                        BookCover(
                            state.coverUrl, state.title ?: "", Modifier.sizeIn(maxWidth = 300.dp, maxHeight = 300.dp), square = true,
                        )
                    }
                    Column(
                        Modifier.weight(3f).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) { details() }
                }
            } else {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).readableWidth(640.dp).padding(horizontal = 24.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BookCover(state.coverUrl, state.title ?: "", Modifier.width(300.dp), square = true)
                    details()
                }
            }
        }
    }

    if (showBookmarks && !locked) {
        BookmarksSheet(
            bookmarks = bookmarks,
            state = state,
            onDismiss = { showBookmarks = false },
            onJump = { viewModel.seekTo(it.time); showBookmarks = false },
            onAdd = viewModel::addBookmark,
            onRename = { b, title -> viewModel.renameBookmark(b, title) },
            onDelete = { viewModel.deleteBookmark(it) },
        )
    }

    if (showChapters) {
        ModalBottomSheet(onDismissRequest = { showChapters = false }) {
            val list = rememberLazyListState(initialFirstVisibleItemIndex = state.chapterIndex.coerceAtLeast(0))
            LazyColumn(state = list) {
                itemsIndexed(state.chapters) { index, chapter ->
                    ListItem(
                        headlineContent = {
                            Text(
                                chapter.title.ifBlank { "Chapter ${index + 1}" },
                                fontWeight = if (index == state.chapterIndex) FontWeight.Bold else null,
                            )
                        },
                        trailingContent = { Text(formatClock(chapter.end - chapter.start)) },
                        modifier = Modifier.clickable {
                            viewModel.seekTo(chapter.start)
                            showChapters = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerControls(state: AudioState, settings: ListeningSettings, enabled: Boolean, viewModel: PlayerViewModel) {
    // The slider covers the chapter (or the whole book without chapters), like the ABS app.
    val chapter = state.chapter
    val start = chapter?.start ?: 0.0
    val end = chapter?.end ?: state.duration
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    val shown = if (dragging) start + dragValue else state.position

    chapter?.let { Text(it.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    Column(Modifier.fillMaxWidth()) {
        Slider(
            enabled = enabled,
            value = if (dragging) dragValue else (state.position - start).toFloat().coerceIn(0f, (end - start).toFloat().coerceAtLeast(0f)),
            onValueChange = { dragging = true; dragValue = it },
            onValueChangeFinished = { viewModel.seekTo(start + dragValue); dragging = false },
            valueRange = 0f..(end - start).toFloat().coerceAtLeast(1f),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatClock(shown - start), style = MaterialTheme.typography.bodySmall)
            Text("-" + formatClock((end - shown) / state.speed), style = MaterialTheme.typography.bodySmall)
        }
        Text(
            formatLength((state.duration - shown) / state.speed) + " left in the book",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IconButton(onClick = viewModel::previousChapter, enabled = enabled && state.chapters.isNotEmpty()) {
            Icon(Icons.Filled.SkipPrevious, "Previous chapter")
        }
        IconButton(onClick = viewModel::jumpBack, enabled = enabled) {
            JumpIcon(settings.jumpBackSeconds, forward = false)
        }
        FilledIconButton(
            onClick = viewModel::togglePlay,
            enabled = enabled,
            modifier = Modifier.size(72.dp),
            colors = IconButtonDefaults.filledIconButtonColors(),
        ) {
            if (state.buffering && state.playing) LoadingIndicator(small = 28.dp)
            else Icon(if (state.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (state.playing) "Pause" else "Play", Modifier.size(40.dp))
        }
        IconButton(onClick = viewModel::jumpForward, enabled = enabled) {
            JumpIcon(settings.jumpForwardSeconds, forward = true)
        }
        IconButton(onClick = viewModel::nextChapter, enabled = enabled && state.chapters.size > 1 && state.chapterIndex < state.chapters.lastIndex) {
            Icon(Icons.Filled.SkipNext, "Next chapter")
        }
    }

    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }

    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SpeedMenu(state.speed, enabled, viewModel::setSpeed)
        SleepMenu(state.sleepTimer, state.chapters.isNotEmpty(), enabled, viewModel)
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun SpeedMenu(speed: Float, enabled: Boolean, onSpeed: (Float) -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = enabled) { Text(speedLabel(speed)) }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        SPEEDS.forEach { s ->
            DropdownMenuItem(
                text = { Text(speedLabel(s), fontWeight = if (s == speed) FontWeight.Bold else null) },
                onClick = { onSpeed(s); open = false },
            )
        }
    }
}

@Composable
private fun SleepMenu(timer: AudioSleepTimer, hasChapters: Boolean, enabled: Boolean, viewModel: PlayerViewModel) {
    var open by remember { mutableStateOf(false) }
    val eink = LocalEInk.current
    TextButton(onClick = { open = true }, enabled = enabled) {
        Icon(Icons.Filled.Bedtime, null)
        Text(
            when (timer) {
                AudioSleepTimer.Off -> "  Sleep timer"
                is AudioSleepTimer.EndOfChapter -> "  End of chapter"
                is AudioSleepTimer.At -> {
                    val left = ((timer.endsAtMs - System.currentTimeMillis()) / 1000.0).coerceAtLeast(0.0)
                    // E-ink redraws slowly: whole minutes there rather than a ticking clock.
                    "  " + if (eink) formatLength(left + 59) else formatClock(left)
                }
            },
        )
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        SLEEP_MINUTES.forEach { m ->
            DropdownMenuItem(text = { Text("$m minutes") }, onClick = { viewModel.sleepIn(m); open = false })
        }
        if (hasChapters) {
            DropdownMenuItem(text = { Text("End of chapter") }, onClick = { viewModel.sleepAtChapterEnd(); open = false })
        }
        if (timer != AudioSleepTimer.Off) {
            DropdownMenuItem(text = { Text("Turn off") }, onClick = { viewModel.sleepIn(null); open = false })
        }
    }
}

private fun speedLabel(speed: Float): String =
    (if (speed % 1f == 0f) "%.0f" else if ((speed * 10) % 1f == 0f) "%.1f" else "%.2f").format(speed) + "×"

/** The jump button's icon: the standard ones for 5, 10 and 30 seconds, a circle arrow with the number otherwise. */
@Composable
private fun JumpIcon(seconds: Int, forward: Boolean) {
    val label = if (forward) "Forward $seconds seconds" else "Back $seconds seconds"
    val standard = when {
        !forward && seconds == 5 -> Icons.Filled.Replay5
        !forward && seconds == 10 -> Icons.Filled.Replay10
        !forward && seconds == 30 -> Icons.Filled.Replay30
        forward && seconds == 5 -> Icons.Filled.Forward5
        forward && seconds == 10 -> Icons.Filled.Forward10
        forward && seconds == 30 -> Icons.Filled.Forward30
        else -> null
    }
    if (standard != null) {
        Icon(standard, label, Modifier.size(32.dp))
        return
    }
    Box(Modifier.size(32.dp).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Icon(
            Icons.Filled.Replay,
            null,
            // The replay arrow turned round for forward.
            Modifier.size(32.dp).graphicsLayer { if (forward) scaleX = -1f },
        )
        Text("$seconds", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 3.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BookmarksSheet(
    bookmarks: List<BookmarkEntity>,
    state: AudioState,
    onDismiss: () -> Unit,
    onJump: (BookmarkEntity) -> Unit,
    onAdd: (positionSeconds: Double, title: String) -> Unit,
    onRename: (BookmarkEntity, String) -> Unit,
    onDelete: (BookmarkEntity) -> Unit,
) {
    // Where the new bookmark goes is taken when "Add" is pressed, not when the title is done.
    var adding by remember { mutableStateOf<Double?>(null) }
    var renaming by remember { mutableStateOf<BookmarkEntity?>(null) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Bookmarks", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { adding = state.position }) {
                Icon(Icons.Filled.BookmarkAdd, null)
                Text("  Add at " + formatClock(state.position))
            }
        }
        if (bookmarks.isEmpty()) {
            Text(
                "No bookmarks yet. Add one to come back to this place later; they sync with Audiobookshelf.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            LazyColumn {
                items(bookmarks, key = { it.itemId + "@" + it.time }) { bookmark ->
                    ListItem(
                        headlineContent = { Text(bookmark.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            val chapter = state.chapters.lastOrNull { it.start <= bookmark.time + 0.001 }?.title?.takeIf { it.isNotBlank() }
                            Text(formatClock(bookmark.time) + (chapter?.let { " · $it" } ?: ""), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        trailingContent = {
                            Row {
                                IconButton(onClick = { renaming = bookmark }) { Icon(Icons.Outlined.Edit, "Rename") }
                                IconButton(onClick = { onDelete(bookmark) }) { Icon(Icons.Outlined.Delete, "Delete") }
                            }
                        },
                        modifier = Modifier.clickable(onClickLabel = "Go to the bookmark") { onJump(bookmark) },
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }

    adding?.let { position ->
        val chapter = state.chapters.lastOrNull { it.start <= position + 0.001 }?.title?.takeIf { it.isNotBlank() }
        BookmarkTitleDialog(
            title = "Add a bookmark at " + formatClock(position),
            initial = chapter ?: BookmarkRepository.DEFAULT_TITLE,
            confirm = "Add",
            onConfirm = { onAdd(position, it); adding = null },
            onDismiss = { adding = null },
        )
    }
    renaming?.let { bookmark ->
        BookmarkTitleDialog(
            title = "Rename the bookmark",
            initial = bookmark.title,
            confirm = "Save",
            onConfirm = { onRename(bookmark, it); renaming = null },
            onDismiss = { renaming = null },
        )
    }
}

@Composable
private fun BookmarkTitleDialog(title: String, initial: String, confirm: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("Title") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(text.trim()) }, enabled = text.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
