package com.absreader.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.readium.r2.navigator.VisualNavigator
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator

private data class TocEntry(val link: Link, val depth: Int)

private fun flatten(links: List<Link>, depth: Int = 0): List<TocEntry> =
    links.flatMap { listOf(TocEntry(it, depth)) + flatten(it.children, depth + 1) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderOverlay(
    viewModel: ReaderViewModel,
    chromeVisible: Boolean,
    navigator: VisualNavigator?,
    onBack: () -> Unit,
    onHideChrome: () -> Unit,
    onGo: (Locator) -> Unit,
    onGoLink: (Link) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by viewModel.readerSettings.collectAsStateWithLifecycle()

    when (val s = state) {
        ReaderState.Loading -> Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.Center,
        ) { CircularProgressIndicator() }
        is ReaderState.Error -> Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(s.message, style = MaterialTheme.typography.bodyLarge)
                Button(onClick = onBack, modifier = Modifier.padding(top = 16.dp)) { Text("Back") }
            }
        }
        is ReaderState.Ready -> {
            val session = s.session
            val locator by (navigator?.currentLocator ?: remember { kotlinx.coroutines.flow.MutableStateFlow(session.lastLocator) })
                .collectAsState()
            var showToc by remember { mutableStateOf(false) }
            var showSettings by remember { mutableStateOf(false) }
            val chromeColor = MaterialTheme.colorScheme.surfaceContainer

            Box(Modifier.fillMaxSize()) {
                AnimatedVisibility(
                    visible = chromeVisible,
                    enter = slideInVertically { -it } + fadeIn(),
                    exit = slideOutVertically { -it } + fadeOut(),
                    modifier = Modifier.align(Alignment.TopCenter),
                ) {
                    TopAppBar(
                        title = {
                            Column {
                                Text(session.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                locator?.title?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        },
                        navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close book") } },
                        actions = {
                            IconButton(onClick = { showToc = true }) { Icon(Icons.AutoMirrored.Filled.List, "Contents") }
                            if (session.format == com.absreader.data.BookFormat.Epub) {
                                IconButton(onClick = { showSettings = true }) { Icon(Icons.Filled.TextFields, "Reading settings") }
                            }
                            IconButton(onClick = { viewModel.setFinished(true); onHideChrome() }) {
                                Icon(Icons.Filled.CheckCircleOutline, "Mark as finished")
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = chromeColor),
                    )
                }

                AnimatedVisibility(
                    visible = chromeVisible,
                    enter = slideInVertically { it } + fadeIn(),
                    exit = slideOutVertically { it } + fadeOut(),
                    modifier = Modifier.align(Alignment.BottomCenter),
                ) {
                    BottomBar(session, locator, onGo, Modifier.background(chromeColor))
                }

                if (!chromeVisible) {
                    ProgressFooter(session, locator, settings.theme, Modifier.align(Alignment.BottomCenter))
                }
            }

            if (showToc) {
                ModalBottomSheet(onDismissRequest = { showToc = false }) {
                    TableOfContents(session, locator) { link ->
                        showToc = false
                        onGoLink(link)
                    }
                }
            }
            if (showSettings) {
                ModalBottomSheet(onDismissRequest = { showSettings = false }) {
                    ReaderSettingsSheet(settings, viewModel::updateSettings)
                }
            }
        }
    }
}

@Composable
private fun BottomBar(session: ReaderSession, locator: Locator?, onGo: (Locator) -> Unit, modifier: Modifier) {
    val positions = session.positions
    val current = locator?.locations?.position?.minus(1)?.coerceIn(0, (positions.size - 1).coerceAtLeast(0)) ?: 0
    var dragging by remember { mutableStateOf(false) }
    var sliderValue by remember { mutableFloatStateOf(current.toFloat()) }
    LaunchedEffect(current) { if (!dragging) sliderValue = current.toFloat() }

    Column(
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        if (positions.size > 1) {
            Slider(
                value = sliderValue,
                onValueChange = { dragging = true; sliderValue = it },
                onValueChangeFinished = {
                    dragging = false
                    positions.getOrNull(sliderValue.toInt())?.let(onGo)
                },
                valueRange = 0f..(positions.size - 1).toFloat(),
            )
        }
        val shown = if (dragging) sliderValue.toInt() else current
        val percent = ((positions.getOrNull(shown)?.locations?.totalProgression ?: locator?.locations?.totalProgression ?: 0.0) * 100).toInt()
        Text(
            if (positions.isNotEmpty()) "Page ${shown + 1} of ${positions.size} · $percent%" else "$percent%",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }
}

/** Small always-on footer while reading: chapter progress and overall percentage. */
@Composable
private fun ProgressFooter(session: ReaderSession, locator: Locator?, theme: com.absreader.data.prefs.ReaderTheme, modifier: Modifier) {
    val total = locator?.locations?.totalProgression ?: return
    val position = locator.locations.position
    val inChapter = session.positions.filter { it.href == locator.href }
    val left = if (position != null && inChapter.isNotEmpty()) {
        (inChapter.last().locations.position ?: position) - position
    } else null
    val dark = theme == com.absreader.data.prefs.ReaderTheme.Dark || theme == com.absreader.data.prefs.ReaderTheme.Black
    Row(
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        val color = if (dark) Color(0xFF8A8A8A) else Color(0xFF707070)
        Text(
            when (left) {
                null -> ""
                0 -> "Last page in chapter"
                1 -> "1 page left in chapter"
                else -> "$left pages left in chapter"
            },
            style = MaterialTheme.typography.labelSmall,
            color = color,
        )
        Text("${(total * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = color)
    }
}

@Composable
private fun TableOfContents(session: ReaderSession, locator: Locator?, onSelect: (Link) -> Unit) {
    val entries = remember(session) {
        flatten(session.publication.tableOfContents).ifEmpty { session.publication.readingOrder.map { TocEntry(it, 0) } }
    }
    val currentHref = locator?.href
    val currentIndex = entries.indexOfLast { e -> currentHref != null && e.link.url().removeFragment() == currentHref.removeFragment() }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (currentIndex - 3).coerceAtLeast(0))
    Text("Contents", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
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
