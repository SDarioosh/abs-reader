package com.absreader.feature.detail

import com.absreader.ui.theme.einkCardBorder
import com.absreader.ui.components.IndeterminateProgressBar
import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.absreader.data.db.TrackerLinkEntity
import com.absreader.trackers.TrackerBook
import com.absreader.trackers.TrackerId
import com.absreader.ui.components.BookCover
import kotlinx.coroutines.launch

data class TrackerUi(val id: TrackerId, val link: TrackerLinkEntity?)

@Composable
fun TrackerSection(
    trackers: List<TrackerUi>,
    defaultQuery: String,
    search: suspend (TrackerId, String) -> Result<List<TrackerBook>>,
    onLink: (TrackerId, TrackerBook) -> Unit,
    onUnlink: (TrackerId) -> Unit,
    onToggle: (TrackerLinkEntity, Boolean) -> Unit,
    onSync: () -> Unit,
) {
    if (trackers.isEmpty()) return
    var matching by remember { mutableStateOf<TrackerId?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text("Reading trackers", style = MaterialTheme.typography.titleMedium)
    trackers.forEach { t ->
        Card(Modifier.fillMaxWidth(), border = einkCardBorder()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(t.id.displayName, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    t.link?.let { link -> Switch(checked = link.enabled, onCheckedChange = { onToggle(link, it) }) }
                }
                val link = t.link
                if (link == null) {
                    Text("Not matched yet.", style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { matching = t.id }) { Text("Find on ${t.id.displayName}") }
                } else {
                    Text(
                        listOfNotNull(link.title, link.author, link.pages?.let { "$it pages" }).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        when {
                            !link.enabled -> "Not syncing this book."
                            link.lastError != null -> link.lastError
                            link.lastSyncedAt != null -> "Updated " + DateUtils.getRelativeTimeSpanString(
                                link.lastSyncedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS,
                            ).toString().replaceFirstChar { it.lowercase() } +
                                (link.lastPushedProgress?.let { " · ${(it * 100).toInt()}%" } ?: "")
                            else -> "Will update the next time your progress changes."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (link.lastError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row {
                        TextButton(onClick = { matching = t.id }) { Text("Change match") }
                        TextButton(onClick = { onUnlink(t.id) }) { Text("Unlink") }
                        if (link.enabled) TextButton(onClick = onSync) { Text("Update now") }
                    }
                }
            }
        }
    }
    }
    matching?.let { id ->
        MatchDialog(id, defaultQuery, search, onDismiss = { matching = null }, onPick = { onLink(id, it); matching = null })
    }
}

@Composable
private fun MatchDialog(
    tracker: TrackerId,
    defaultQuery: String,
    search: suspend (TrackerId, String) -> Result<List<TrackerBook>>,
    onDismiss: () -> Unit,
    onPick: (TrackerBook) -> Unit,
) {
    var query by remember { mutableStateOf(defaultQuery) }
    var loading by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<TrackerBook>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val run: () -> Unit = {
        scope.launch {
            loading = true
            error = null
            search(tracker, query).fold({ results = it; if (it.isEmpty()) error = "No books found." }, { error = it.message })
            loading = false
        }
    }
    LaunchedEffect(Unit) { run() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Find on ${tracker.displayName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("Title, author or ISBN") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { run() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (loading) IndeterminateProgressBar(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(results, key = { it.remoteId }) { book ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onPick(book) }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            BookCover(book.coverUrl, book.title, Modifier.width(40.dp))
                            Column {
                                Text(book.title, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    listOfNotNull(book.author, book.year?.toString(), book.pages?.let { "$it pages" }).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = run) { Text("Search") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
