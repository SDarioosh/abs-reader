package com.absreader.reader

import androidx.compose.ui.graphics.compositeOver
import com.absreader.ui.theme.LocalEInk
import com.absreader.ui.components.IndeterminateProgressBar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.absreader.data.db.AnnotationEntity
import com.absreader.data.db.AnnotationType
import com.absreader.lookup.LookupResult
import com.absreader.tts.SleepTimer
import com.absreader.tts.TtsController
import com.absreader.tts.TtsState
import org.json.JSONObject
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.roundToInt

private data class TocEntry(val link: Link, val depth: Int)

private fun flatten(links: List<Link>, depth: Int = 0): List<TocEntry> =
    links.flatMap { listOf(TocEntry(it, depth)) + flatten(it.children, depth + 1) }

private fun AnnotationEntity.locator(): Locator? = runCatching { Locator.fromJSON(JSONObject(locatorJson)) }.getOrNull()

// --- contents, bookmarks, highlights ---------------------------------------------------------

@Composable
fun ContentsSheet(
    session: ReaderSession,
    locator: Locator?,
    annotations: List<AnnotationEntity>,
    onLink: (Link) -> Unit,
    onLocator: (Locator) -> Unit,
    onEdit: (AnnotationEntity) -> Unit,
    onDelete: (AnnotationEntity) -> Unit,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val bookmarks = annotations.filter { it.type == AnnotationType.Bookmark }
    val highlights = annotations.filter { it.type == AnnotationType.Highlight }
    Column(Modifier.fillMaxHeight(0.85f)) {
        PrimaryTabRow(selectedTabIndex = tab) {
            listOf("Contents", "Bookmarks (${bookmarks.size})", "Highlights (${highlights.size})").forEachIndexed { i, label ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label, maxLines = 1) })
            }
        }
        when (tab) {
            0 -> TableOfContents(session, locator, onLink)
            1 -> AnnotationList(bookmarks, "No bookmarks yet. Tap the bookmark icon to mark a page.", onLocator, onEdit, onDelete)
            else -> AnnotationList(highlights, "No highlights yet. Select text and choose Highlight.", onLocator, onEdit, onDelete)
        }
    }
}

@Composable
private fun TableOfContents(session: ReaderSession, locator: Locator?, onSelect: (Link) -> Unit) {
    val entries = remember(session) {
        flatten(session.publication.tableOfContents).ifEmpty { session.publication.readingOrder.map { TocEntry(it, 0) } }
    }
    val currentHref = locator?.href?.removeFragment()
    val currentIndex = entries.indexOfLast { e -> currentHref != null && e.link.url().removeFragment().isEquivalent(currentHref) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (currentIndex - 3).coerceAtLeast(0))
    LazyColumn(state = listState, modifier = Modifier.fillMaxWidth()) {
        itemsIndexed(entries) { index, entry ->
            Text(
                entry.link.title ?: entry.link.href.toString(),
                fontWeight = if (index == currentIndex) FontWeight.Bold else FontWeight.Normal,
                color = if (index == currentIndex) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelect(entry.link) }
                    .padding(start = (24 + entry.depth * 16).dp, end = 24.dp, top = 12.dp, bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun AnnotationList(
    items: List<AnnotationEntity>,
    empty: String,
    onLocator: (Locator) -> Unit,
    onEdit: (AnnotationEntity) -> Unit,
    onDelete: (AnnotationEntity) -> Unit,
) {
    if (items.isEmpty()) {
        Text(empty, modifier = Modifier.padding(24.dp), style = MaterialTheme.typography.bodyMedium)
        return
    }
    val date = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault()) }
    LazyColumn(Modifier.fillMaxWidth()) {
        items(items, key = { it.id }) { a ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { a.locator()?.let(onLocator) }
                    .padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                if (a.type == AnnotationType.Highlight) {
                    HighlightMark(a.color, Modifier.padding(top = 4.dp).width(4.dp).height(40.dp))
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        listOfNotNull(a.chapter, "${(a.progression * 100).toInt()}%", date.format(Instant.ofEpochMilli(a.createdAt)))
                            .joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    a.text?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis,
                            fontStyle = if (a.type == AnnotationType.Bookmark) FontStyle.Italic else FontStyle.Normal)
                    }
                    a.note?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
                IconButton(onClick = { onEdit(a) }) { Icon(Icons.Outlined.Edit, "Edit") }
                IconButton(onClick = { onDelete(a) }) { Icon(Icons.Outlined.Delete, "Delete") }
            }
            HorizontalDivider()
        }
    }
}

// --- annotation editor -----------------------------------------------------------------------

@Composable
fun AnnotationEditor(
    annotation: AnnotationEntity,
    onSave: (AnnotationEntity) -> Unit,
    onDelete: () -> Unit,
    onDefine: () -> Unit,
) {
    var note by remember(annotation.id) { mutableStateOf(annotation.note.orEmpty()) }
    var color by remember(annotation.id) { mutableStateOf(annotation.color) }
    Column(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(if (annotation.type == AnnotationType.Bookmark) "Bookmark" else "Highlight", style = MaterialTheme.typography.titleLarge)
        annotation.text?.let { Text("“$it”", style = MaterialTheme.typography.bodyMedium, maxLines = 6, overflow = TextOverflow.Ellipsis) }
        if (annotation.type == AnnotationType.Highlight) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Annotations.highlightColors.forEachIndexed { i, c ->
                    HighlightSwatch(
                        c,
                        selected = c == color,
                        modifier = Modifier
                            .size(40.dp)
                            .selectable(selected = c == color, role = androidx.compose.ui.semantics.Role.RadioButton) { color = c }
                            .semantics { contentDescription = "${Annotations.highlightColorNames[i]} highlight" },
                    )
                }
            }
        }
        OutlinedTextField(
            value = note,
            onValueChange = { note = it },
            label = { Text("Note") },
            minLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            if (annotation.type == AnnotationType.Highlight) TextButton(onClick = onDefine) { Text("Define") }
            Spacer(Modifier.weight(1f))
            androidx.compose.material3.Button(onClick = { onSave(annotation.copy(note = note.ifBlank { null }, color = color)) }) {
                Text("Save")
            }
        }
    }
}

// --- search ----------------------------------------------------------------------------------

@Composable
fun SearchSheet(
    state: SearchState,
    session: ReaderSession,
    onSearch: (String) -> Unit,
    onClear: () -> Unit,
    onResult: (Locator) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf(state.query) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { if (state.query.isEmpty()) focus.requestFocus() }
    Column(Modifier.fillMaxHeight(0.92f)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search this book") },
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = {
                if (query.isNotEmpty()) IconButton(onClick = { query = ""; onClear() }) { Icon(Icons.Filled.Clear, "Clear") }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide(); onSearch(query) }),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .focusRequester(focus),
        )
        if (state.running) IndeterminateProgressBar(Modifier.fillMaxWidth().padding(top = 8.dp))
        val summary = when {
            state.error != null -> state.error
            state.query.isBlank() -> null
            state.running -> "${state.results.size} found so far…"
            state.results.isEmpty() -> "No matches for “${state.query}”."
            state.truncated -> "Showing the first ${state.results.size} matches."
            else -> "${state.results.size} matches"
        }
        summary?.let { Text(it, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(16.dp)) }
        LazyColumn(Modifier.fillMaxWidth()) {
            itemsIndexed(state.results) { _, result ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onResult(result) }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    session.chapterTitle(result)?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        buildAnnotatedString {
                            append("…" + result.text.before.orEmpty().takeLast(60).trimStart())
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold, background = MaterialTheme.colorScheme.primaryContainer)) {
                                append(result.text.highlight.orEmpty())
                            }
                            append(result.text.after.orEmpty().take(80).trimEnd() + "…")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 3,
                    )
                }
                HorizontalDivider()
            }
        }
    }
}

// --- dictionary ------------------------------------------------------------------------------

@Composable
fun LookupSheet(state: LookupState, onWikipedia: (String) -> Unit, onOtherApp: (String) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(state.text, style = MaterialTheme.typography.headlineSmall)
        when (val r = state.result) {
            null -> IndeterminateProgressBar(Modifier.fillMaxWidth())
            is LookupResult.Found -> {
                r.entries.firstOrNull()?.phonetic?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                r.entries.flatMap { it.meanings }.take(4).forEach { meaning ->
                    meaning.partOfSpeech?.let {
                        Text(it, style = MaterialTheme.typography.labelLarge, fontStyle = FontStyle.Italic, modifier = Modifier.padding(top = 8.dp))
                    }
                    meaning.definitions.take(3).forEachIndexed { i, d ->
                        Text("${i + 1}. ${d.definition}", style = MaterialTheme.typography.bodyMedium)
                        d.example?.let {
                            Text("“$it”", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 16.dp))
                        }
                    }
                }
                Text("Definitions from dictionaryapi.dev", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
            LookupResult.NotFound -> Text("No definition found.")
            LookupResult.Unsupported -> Text("The built-in dictionary is English only. Try a dictionary app.")
            is LookupResult.Failed -> Text(r.message, color = MaterialTheme.colorScheme.error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
            OutlinedButton(onClick = {
                onWikipedia("https://en.wikipedia.org/wiki/Special:Search?search=" + URLEncoder.encode(state.text, "UTF-8"))
            }) { Text("Wikipedia") }
            OutlinedButton(onClick = { onOtherApp(state.text) }) { Text("Dictionary or translate app") }
        }
    }
}

// --- text to speech --------------------------------------------------------------------------

@Composable
fun TtsBar(state: TtsState, controller: TtsController, onSettings: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = controller::previous) { Icon(Icons.Filled.SkipPrevious, "Previous sentence") }
        IconButton(onClick = controller::togglePlay) {
            Icon(if (state.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (state.playing) "Pause" else "Play")
        }
        IconButton(onClick = controller::next) { Icon(Icons.Filled.SkipNext, "Next sentence") }
        Text(
            buildString {
                append("${"%.2g".format(state.speed).trimEnd('0').trimEnd('.')}×")
                when (val t = state.sleepTimer) {
                    is SleepTimer.At -> append(" · sleep ${((t.endsAtMs - System.currentTimeMillis()) / 60_000 + 1).coerceAtLeast(0)} min")
                    SleepTimer.EndOfChapter -> append(" · sleep at chapter end")
                    SleepTimer.Off -> Unit
                }
            },
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        IconButton(onClick = onSettings) { Icon(Icons.Outlined.Tune, "Voice and sleep timer") }
        IconButton(onClick = controller::stop) { Icon(Icons.Filled.Close, "Stop reading aloud") }
    }
}

@Composable
fun TtsSettingsSheet(
    state: TtsState,
    onSpeed: (Double) -> Unit,
    onPitch: (Double) -> Unit,
    onTimer: (SleepTimer) -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Speed ${"%.1f".format(state.speed)}×", style = MaterialTheme.typography.titleSmall)
        Slider(value = state.speed.toFloat(), onValueChange = { onSpeed((it * 10).roundToInt() / 10.0) }, valueRange = 0.5f..3f, steps = 24)
        Text("Pitch ${"%.1f".format(state.pitch)}", style = MaterialTheme.typography.titleSmall)
        Slider(value = state.pitch.toFloat(), onValueChange = { onPitch((it * 10).roundToInt() / 10.0) }, valueRange = 0.5f..2f, steps = 14)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Bedtime, null)
            Text("  Sleep timer", style = MaterialTheme.typography.titleSmall)
        }
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = state.sleepTimer == SleepTimer.Off, onClick = { onTimer(SleepTimer.Off) }, label = { Text("Off") })
            listOf(15, 30, 60).forEach { minutes ->
                FilterChip(
                    selected = false,
                    onClick = { onTimer(SleepTimer.At(System.currentTimeMillis() + minutes * 60_000L)) },
                    label = { Text("$minutes min") },
                )
            }
            FilterChip(
                selected = state.sleepTimer == SleepTimer.EndOfChapter,
                onClick = { onTimer(SleepTimer.EndOfChapter) },
                label = { Text("Chapter end") },
            )
        }
        Text(
            "Voices come from your device's text-to-speech engine (Settings › Accessibility › Text-to-speech).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }
}

/**
 * A highlight color to pick. In e-ink mode it shows how the highlight is drawn there instead:
 * a gray disc for a shade, a bar for an underline.
 */
@Composable
private fun HighlightSwatch(color: Int, selected: Boolean, modifier: Modifier) {
    val outline = MaterialTheme.colorScheme.primary
    if (!LocalEInk.current) {
        Box(modifier.background(Color(color), CircleShape).border(if (selected) 3.dp else 0.dp, outline, CircleShape))
        return
    }
    val style = Annotations.einkStyle(color)
    Box(
        modifier
            .background(style.shade?.let(::einkShadePreview) ?: Color.White, CircleShape)
            .border(if (selected) 3.dp else 1.dp, outline, CircleShape),
        contentAlignment = Alignment.BottomCenter,
    ) {
        style.underline?.let { Box(Modifier.padding(bottom = 10.dp).width(20.dp).height(3.dp).background(Color(it))) }
    }
}

/** The bar beside a highlight in the notes list: its color, or in e-ink mode its shade or underline color. */
@Composable
private fun HighlightMark(color: Int?, modifier: Modifier) {
    val fill = if (LocalEInk.current) {
        val style = Annotations.einkStyle(color)
        style.underline?.let { Color(it) } ?: einkShadePreview(style.shade ?: Annotations.EINK_BLACK)
    } else {
        Color(color ?: Annotations.highlightColors.first())
    }
    Box(modifier.background(fill))
}

/** Readium draws a shade at partial opacity behind the text, so show it lighter than its tint. */
private fun einkShadePreview(tint: Int): Color = Color(tint).copy(alpha = 0.35f).compositeOver(Color.White)
