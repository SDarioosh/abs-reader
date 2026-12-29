package com.absreader.feature.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.absreader.audio.AudioPlayerController
import com.absreader.audio.AudioSleepTimer
import com.absreader.audio.AudioState
import com.absreader.audio.formatClock
import com.absreader.audio.formatLength
import com.absreader.ui.components.BookCover
import com.absreader.ui.components.LoadingIndicator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

@HiltViewModel
class PlayerViewModel @Inject constructor(private val player: AudioPlayerController) : ViewModel() {
    val state: StateFlow<AudioState> = player.state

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
    var showChapters by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    if (state.chapters.isNotEmpty()) {
                        IconButton(onClick = { showChapters = true }) { Icon(Icons.AutoMirrored.Filled.List, "Chapters") }
                    }
                    if (state.active && !state.loading) {
                        TextButton(onClick = { viewModel.stop(); onBack() }) { Text("Stop") }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 24.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BookCover(state.coverUrl, state.title ?: "", Modifier.width(240.dp))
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
                else -> PlayerControls(state, viewModel)
            }
        }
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
private fun PlayerControls(state: AudioState, viewModel: PlayerViewModel) {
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
        IconButton(onClick = viewModel::previousChapter, enabled = state.chapters.isNotEmpty()) {
            Icon(Icons.Filled.SkipPrevious, "Previous chapter")
        }
        IconButton(onClick = { viewModel.jump(-AudioPlayerController.JUMP_BACK_MS / 1000.0) }) {
            Icon(Icons.Filled.Replay10, "Back 10 seconds", Modifier.size(32.dp))
        }
        FilledIconButton(onClick = viewModel::togglePlay, modifier = Modifier.size(72.dp), colors = IconButtonDefaults.filledIconButtonColors()) {
            if (state.buffering && state.playing) LoadingIndicator(small = 28.dp)
            else Icon(if (state.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (state.playing) "Pause" else "Play", Modifier.size(40.dp))
        }
        IconButton(onClick = { viewModel.jump(AudioPlayerController.JUMP_FORWARD_MS / 1000.0) }) {
            Icon(Icons.Filled.Forward30, "Forward 30 seconds", Modifier.size(32.dp))
        }
        IconButton(onClick = viewModel::nextChapter, enabled = state.chapters.size > 1 && state.chapterIndex < state.chapters.lastIndex) {
            Icon(Icons.Filled.SkipNext, "Next chapter")
        }
    }

    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }

    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SpeedMenu(state.speed, viewModel::setSpeed)
        SleepMenu(state.sleepTimer, state.chapters.isNotEmpty(), viewModel)
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun SpeedMenu(speed: Float, onSpeed: (Float) -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text(speedLabel(speed)) }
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
private fun SleepMenu(timer: AudioSleepTimer, hasChapters: Boolean, viewModel: PlayerViewModel) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) {
        Icon(Icons.Filled.Bedtime, null)
        Text(
            when (timer) {
                AudioSleepTimer.Off -> "  Sleep timer"
                is AudioSleepTimer.EndOfChapter -> "  End of chapter"
                is AudioSleepTimer.At -> "  " + formatClock(((timer.endsAtMs - System.currentTimeMillis()) / 1000.0).coerceAtLeast(0.0))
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
