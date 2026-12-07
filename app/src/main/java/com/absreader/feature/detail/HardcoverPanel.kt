package com.absreader.feature.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.absreader.feature.hardcover.StarRow
import com.absreader.feature.hardcover.formatRating
import com.absreader.trackers.hardcover.HardcoverBookDetails
import com.absreader.trackers.hardcover.HardcoverEntry
import com.absreader.trackers.hardcover.HardcoverList
import com.absreader.trackers.hardcover.HardcoverListsForBook
import com.absreader.trackers.hardcover.HardcoverStatus
import com.absreader.ui.components.IndeterminateProgressBar
import com.absreader.ui.theme.einkCardBorder
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

data class HardcoverPanelState(
    val loading: Boolean = false,
    val details: HardcoverBookDetails? = null,
    val entry: HardcoverEntry? = null,
    /** True once Hardcover answered about your entry (null [entry] then means "not on a shelf"). */
    val entryLoaded: Boolean = false,
    val lists: HardcoverListsForBook? = null,
    val error: String? = null,
    val listsError: String? = null,
)

internal fun statusLabel(statusId: Int): String? = when (statusId) {
    HardcoverStatus.WANT_TO_READ -> "Want to Read"
    HardcoverStatus.CURRENTLY_READING -> "Currently Reading"
    HardcoverStatus.READ -> "Read"
    4 -> "Paused"
    5 -> "Did Not Finish"
    else -> null
}

/**
 * What Hardcover knows about the matched book: community rating, genres and series, your shelf,
 * rating, review and reads, your lists, and the reading journal.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HardcoverPanel(
    state: HardcoverPanelState,
    localFinished: Boolean,
    hasAbsDescription: Boolean,
    journalPosted: Int,
    journalPending: Int,
    onWantToRead: () -> Unit,
    onRate: () -> Unit,
    onMarkFinishedHere: () -> Unit,
    onSetList: (HardcoverList, Boolean) -> Unit,
    onPostHighlights: () -> Unit,
    onRetry: () -> Unit,
) {
    var listsOpen by remember { mutableStateOf(false) }
    var descriptionOpen by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth(), border = einkCardBorder()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("On Hardcover", style = MaterialTheme.typography.titleSmall)
            if (state.loading) IndeterminateProgressBar(Modifier.fillMaxWidth())

            state.details?.let { d ->
                if (d.rating != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StarRow(d.rating, size = 16.dp)
                        Text(
                            "${formatRating(Math.round(d.rating * 10) / 10.0)} · ${"%,d".format(d.ratingsCount)} ratings",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                d.series.firstOrNull()?.let { s ->
                    val position = s.position?.let { p -> if (p % 1.0 == 0.0) "#${p.toInt()}" else "#$p" }
                    Text(
                        listOfNotNull(s.name, position, s.booksCount?.let { "of $it" }).joinToString(" "),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (d.genres.isNotEmpty() || d.moods.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        (d.genres + d.moods.take(3)).forEach { SuggestionChip(onClick = {}, label = { Text(it) }) }
                    }
                }
                // Audiobookshelf's own description comes first; Hardcover's fills in when it's missing.
                if (!hasAbsDescription && d.description != null) {
                    Text(
                        d.description,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = if (descriptionOpen) Int.MAX_VALUE else 6,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { descriptionOpen = !descriptionOpen },
                    )
                }
            }

            // Your entry.
            val entry = state.entry
            if (state.entryLoaded) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        entry?.let { statusLabel(it.statusId) } ?: "Not on your shelves",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    if (entry == null || entry.statusId == 0) {
                        TextButton(onClick = onWantToRead) { Text("Want to Read") }
                    }
                }
                if (entry?.statusId == HardcoverStatus.READ && !localFinished) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Marked read on Hardcover.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onMarkFinishedHere) { Text("Mark finished here") }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (entry?.rating != null) StarRow(entry.rating) else Text("Not rated", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = onRate) { Text(if (entry?.rating != null || entry?.review != null) "Edit rating" else "Rate & review") }
                }
                entry?.review?.let {
                    Text(
                        (if (entry.reviewHasSpoilers) "(spoilers) " else "") + it,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                entry?.takeIf { it.reads.isNotEmpty() }?.let { e ->
                    val fmt = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
                    val times = e.timesRead
                    Text(
                        listOfNotNull(
                            when (times) { 0 -> null; 1 -> "Read once"; else -> "Read $times times" },
                            e.lastFinished?.let { "last finished ${it.format(fmt)}" },
                            e.reads.firstOrNull { it.finishedAt == null }?.startedAt?.let { "reading since ${it.format(fmt)}" },
                        ).joinToString(" · ").replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Lists.
            state.lists?.let { lists ->
                val names = lists.lists.filter { it.id in lists.listBookIds }.map { it.name }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (names.isEmpty()) "Not on any of your lists" else "Lists: " + names.joinToString(", "),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    if (lists.lists.isNotEmpty()) TextButton(onClick = { listsOpen = true }) { Text("Lists…") }
                }
            }

            // Reading journal.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        journalPending > 0 -> "$journalPending highlights waiting to post to your journal"
                        journalPosted > 0 -> "$journalPosted highlights in your reading journal"
                        else -> "Reading journal"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onPostHighlights) { Text("Post highlights") }
            }

            (state.error ?: state.listsError)?.let { message ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                    TextButton(onClick = onRetry) { Text("Retry") }
                }
            }
        }
    }
    if (listsOpen) {
        state.lists?.let { lists -> ListsDialog(lists, onSetList, onDismiss = { listsOpen = false }) }
    }
}

@Composable
private fun ListsDialog(lists: HardcoverListsForBook, onSetList: (HardcoverList, Boolean) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Your Hardcover lists") },
        text = {
            LazyColumn(Modifier.heightIn(max = 400.dp)) {
                items(lists.lists, key = { it.id }) { list ->
                    val on = list.id in lists.listBookIds
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onSetList(list, !on) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = on, onCheckedChange = { onSetList(list, it) })
                        Column {
                            Text(list.name, style = MaterialTheme.typography.bodyMedium)
                            Text("${list.booksCount} books", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}
