package com.absreader.feature.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.absreader.audio.AudioPlayerController
import com.absreader.audio.AudioState
import com.absreader.ui.components.BookCover
import com.absreader.ui.components.LoadingIndicator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

@HiltViewModel
class NowPlayingViewModel @Inject constructor(private val player: AudioPlayerController) : ViewModel() {
    val state: StateFlow<AudioState> = player.state
    fun togglePlay() = player.togglePlay()
}

/**
 * The book that is loaded in the audiobook player, shown above the bottom navigation. A tap opens
 * the player; the button plays and pauses. Shows nothing while no audiobook is loaded.
 */
@Composable
fun NowPlayingBar(onOpen: (itemId: String) -> Unit, modifier: Modifier = Modifier, viewModel: NowPlayingViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val itemId = state.itemId
    if (!state.active || itemId == null) return
    Surface(
        tonalElevation = 3.dp,
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Open the player") { onOpen(itemId) },
    ) {
        Column {
            val fraction = if (state.duration > 0) (state.position / state.duration).toFloat().coerceIn(0f, 1f) else 0f
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth().height(2.dp),
                drawStopIndicator = {},
            )
            Row(
                Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BookCover(state.coverUrl, state.title ?: "", Modifier.width(40.dp), square = true)
                Column(Modifier.weight(1f)) {
                    Text(
                        state.title ?: if (state.loading) "Loading…" else "",
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = state.error ?: state.chapter?.title?.takeIf { it.isNotBlank() } ?: state.author
                    subtitle?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                when {
                    state.loading || (state.buffering && state.playing) -> LoadingIndicator(small = 24.dp)
                    state.error != null && state.duration <= 0 -> Unit
                    else -> IconButton(
                        onClick = viewModel::togglePlay,
                        modifier = Modifier.semantics { contentDescription = if (state.playing) "Pause" else "Play" },
                    ) {
                        Icon(if (state.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null)
                    }
                }
            }
        }
    }
}
