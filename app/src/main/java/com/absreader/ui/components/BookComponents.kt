package com.absreader.ui.components

import coil3.request.crossfade
import coil3.request.ImageRequest
import coil3.compose.LocalPlatformContext
import com.absreader.ui.theme.LocalEInk
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage

/** A book as shown in lists and grids. */
data class UiBook(
    val itemId: String,
    val title: String,
    val author: String?,
    val coverUrl: String?,
    val format: String?,
    val supported: Boolean,
    /** Has audio files: listenable even when there's no ebook to read. */
    val audio: Boolean = false,
    val progress: Double? = null,
    val finished: Boolean = false,
    val downloaded: Boolean = false,
    /** Its cover is square (audiobooks) rather than the shape of a book. */
    val squareCover: Boolean = false,
)

@Composable
fun BookCover(
    url: String?,
    title: String,
    modifier: Modifier = Modifier,
    square: Boolean = false,
    /** Show the whole cover, with space beside it, instead of cropping it to fill. */
    fit: Boolean = false,
) {
    var loaded by remember(url) { mutableStateOf(false) }
    Box(
        modifier
            .aspectRatio(if (square) 1f else 2f / 3f)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        // A fitted cover leaves the sides open, where this would show from behind it.
        if (!fit || !loaded) Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(8.dp)) {
            Icon(Icons.Outlined.MenuBook, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                title,
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (url != null) {
            // Covers fade in normally; on e-ink a fade is a series of slow, ghosting redraws.
            val eink = LocalEInk.current
            val context = LocalPlatformContext.current
            val request = remember(url, eink) { ImageRequest.Builder(context).data(url).crossfade(!eink).build() }
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = if (fit) ContentScale.Fit else ContentScale.Crop,
                onSuccess = { loaded = true },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
fun BookTile(
    book: UiBook,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Long press (or TalkBack's long-press action), e.g. to open a menu. */
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
) {
    val description = buildString {
        append(book.title)
        book.author?.takeIf { it.isNotBlank() }?.let { append(", by $it") }
        when {
            book.finished -> append(", finished")
            (book.progress ?: 0.0) > 0 -> append(", ${((book.progress ?: 0.0) * 100).toInt()} percent read")
        }
        if (book.downloaded) append(", downloaded")
        when {
            !book.supported && book.audio -> append(", audiobook")
            !book.supported -> append(", ${book.format?.uppercase() ?: "audiobook"}, can't be read here")
            book.audio -> append(", also an audiobook")
        }
    }
    Column(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .then(
                if (onLongClick == null) {
                    Modifier.clickable(onClick = onClick, onClickLabel = "Open details")
                } else {
                    Modifier.combinedClickable(
                        onClick = onClick,
                        onClickLabel = "Open details",
                        onLongClick = onLongClick,
                        onLongClickLabel = onLongClickLabel,
                    )
                }
            )
            // One announcement per tile instead of cover, badge, title and author separately.
            .clearAndSetSemantics { contentDescription = description; role = Role.Button }
            .padding(4.dp),
    ) {
        Box {
            BookCover(book.coverUrl, book.title, Modifier.fillMaxWidth(), square = book.squareCover, fit = book.squareCover && !book.audio)
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp),
            ) {
                when {
                    book.finished -> Badge(Icons.Filled.CheckCircle, "Finished")
                    book.downloaded -> Badge(Icons.Filled.Download, "Downloaded")
                }
            }
            if (!book.supported || book.audio) {
                Text(
                    if (book.audio) "AUDIO" else book.format?.uppercase() ?: "AUDIO",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(4.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp),
                )
            }
        }
        val progress = book.progress
        if (progress != null && progress > 0 && !book.finished) {
            LinearProgressIndicator(
                progress = { progress.toFloat() },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .height(3.dp),
                drawStopIndicator = {},
            )
        }
        Text(
            book.title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
        book.author?.takeIf { it.isNotBlank() }?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Asks before forgetting a book's reading position on every device. */
@Composable
fun MarkUnreadDialog(title: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Mark as unread?") },
        text = {
            Text(
                "Your reading and listening positions in \"$title\" will be cleared on this device and on your " +
                    "Audiobookshelf server. Highlights and bookmarks are kept."
            )
        },
        confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text("Mark as unread") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Badge(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String) {
    Icon(
        icon,
        contentDescription = description,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .size(22.dp)
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(50))
            .padding(2.dp),
    )
}

/** Grid of books that asks for more when the user scrolls near the end. */
@Composable
fun BookGrid(
    books: List<UiBook>,
    onClick: (UiBook) -> Unit,
    modifier: Modifier = Modifier,
    loadingMore: Boolean = false,
    canLoadMore: Boolean = false,
    onLoadMore: () -> Unit = {},
    header: (LazyGridScope.() -> Unit)? = null,
) {
    val state = rememberLazyGridState()
    val nearEnd by remember {
        derivedStateOf {
            val last = state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= state.layoutInfo.totalItemsCount - 12
        }
    }
    LaunchedEffect(nearEnd, canLoadMore, loadingMore) {
        if (nearEnd && canLoadMore && !loadingMore) onLoadMore()
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(112.dp),
        state = state,
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier,
    ) {
        header?.invoke(this)
        items(books, key = { it.itemId }) { BookTile(it, onClick = { onClick(it) }) }
        if (loadingMore) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    LoadingIndicator()
                }
            }
        }
    }
}

@Composable
fun MessageState(message: String, modifier: Modifier = Modifier, actionLabel: String? = null, onAction: () -> Unit = {}) {
    Column(
        // Scrolls, so a short window doesn't squash the button.
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 32.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
        if (actionLabel != null) {
            Button(onClick = onAction, modifier = Modifier.padding(top = 16.dp)) { Text(actionLabel) }
        }
    }
}

@Composable
fun LoadingState(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator() }
}
