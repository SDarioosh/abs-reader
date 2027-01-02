package com.absreader.reader

import com.absreader.ui.theme.LocalEInk
import androidx.compose.material3.HorizontalDivider
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.EnterTransition
import com.absreader.ui.components.LoadingIndicator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.absreader.data.BookFormat
import com.absreader.data.prefs.ReaderTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.readium.r2.navigator.VisualNavigator
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator

/** Things the overlay asks the activity to do (they need the navigator or Android intents). */
interface ReaderOverlayActions {
    fun turnPage(forward: Boolean)
    fun showSearchResult(locator: Locator)
    fun clearSearchHighlight()
    fun shareMarkdown()
    fun backupJson()
    fun restoreJson()
    fun openExternal(url: String)
    fun processText(text: String)
    fun startTts()
}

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
    actions: ReaderOverlayActions,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by viewModel.readerSettings.collectAsStateWithLifecycle()
    // On e-ink, the toolbars appear and page buttons turn at once: each animation frame is a slow, ghosting redraw.
    val eink = LocalEInk.current

    when (val s = state) {
        ReaderState.Loading -> Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.Center,
        ) { LoadingIndicator() }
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
            val locator by (navigator?.currentLocator ?: remember { MutableStateFlow(session.lastLocator) }).collectAsState()
            val annotations by viewModel.annotations.collectAsStateWithLifecycle()
            val editing by viewModel.editing.collectAsStateWithLifecycle()
            val lookup by viewModel.lookup.collectAsStateWithLifecycle()
            val searchOpen by viewModel.searchOpen.collectAsStateWithLifecycle()
            val ttsState by viewModel.tts.state.collectAsStateWithLifecycle()
            val ttsHere = ttsState.active && ttsState.itemId == session.itemId

            var showContents by rememberSaveable { mutableStateOf(false) }
            var showSettings by rememberSaveable { mutableStateOf(false) }
            var showTtsSettings by rememberSaveable { mutableStateOf(false) }
            var menu by remember { mutableStateOf(false) }
            val snackbar = remember { SnackbarHostState() }
            LaunchedEffect(Unit) { viewModel.messages.collect { snackbar.showSnackbar(it) } }
            LaunchedEffect(ttsState.error) { ttsState.error?.let { snackbar.showSnackbar(it) } }
            val remoteJump by viewModel.remoteJump.collectAsStateWithLifecycle()
            LaunchedEffect(remoteJump) {
                val jump = remoteJump ?: return@LaunchedEffect
                val result = snackbar.showSnackbar(
                    message = "Read to ${(jump.progress * 100).toInt()}% on another device",
                    actionLabel = "Go there",
                    withDismissAction = true,
                    duration = androidx.compose.material3.SnackbarDuration.Long,
                )
                if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) onGo(jump.locator)
                viewModel.dismissRemoteJump()
            }
            val journalOffer by viewModel.journalOffer.collectAsStateWithLifecycle()
            LaunchedEffect(journalOffer) {
                journalOffer ?: return@LaunchedEffect
                val result = snackbar.showSnackbar(
                    message = "Post this highlight to your Hardcover journal?",
                    actionLabel = "Post",
                    withDismissAction = true,
                    duration = androidx.compose.material3.SnackbarDuration.Long,
                )
                viewModel.answerJournalOffer(journalOffer, result == androidx.compose.material3.SnackbarResult.ActionPerformed)
            }
            val finishPrompt by viewModel.finishPrompt.collectAsStateWithLifecycle()
            finishPrompt?.let { prompt ->
                // Hardcover's current rating may arrive after the sheet opens; it fills in until the user edits.
                com.absreader.feature.hardcover.RateBookDialog(
                    title = session.title,
                    initialRating = prompt.rating,
                    initialReview = prompt.review,
                    initialSpoilers = prompt.spoilers,
                    markFinished = prompt.markFinished,
                    onConfirm = { update -> viewModel.answerFinishPrompt(true, update) },
                    onDismiss = { viewModel.answerFinishPrompt(false, null) },
                )
            }

            val chromeColor = MaterialTheme.colorScheme.surfaceContainer
            val bookmarked = viewModel.bookmarkAt(locator) != null
            val isEpub = session.format == BookFormat.Epub
            // Search moves into the menu on phones, to leave room for the title.
            val narrow = LocalConfiguration.current.screenWidthDp < 600

            Box(Modifier.fillMaxSize()) {
                AnimatedVisibility(
                    visible = chromeVisible,
                    enter = if (eink) EnterTransition.None else slideInVertically { -it } + fadeIn(),
                    exit = if (eink) ExitTransition.None else slideOutVertically { -it } + fadeOut(),
                    modifier = Modifier.align(Alignment.TopCenter),
                ) {
                    Column {
                        TopAppBar(
                            title = {
                                Column {
                                    Text(session.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    locator?.let(session::chapterTitle)?.let {
                                        Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            },
                            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close book") } },
                            actions = {
                                if (isEpub && !narrow) IconButton(onClick = { viewModel.openSearch() }) { Icon(Icons.Filled.Search, "Search in book") }
                                IconButton(onClick = { locator?.let(viewModel::toggleBookmark) }) {
                                    Icon(
                                        if (bookmarked) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                                        if (bookmarked) "Remove bookmark" else "Bookmark this page",
                                    )
                                }
                                IconButton(onClick = { showContents = true }) { Icon(Icons.AutoMirrored.Filled.List, "Contents and notes") }
                                if (isEpub) IconButton(onClick = { showSettings = true }) { Icon(Icons.Filled.TextFields, "Reading settings") }
                                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    if (isEpub && narrow) {
                                        DropdownMenuItem(text = { Text("Search in book") }, onClick = { menu = false; viewModel.openSearch() })
                                    }
                                    DropdownMenuItem(text = { Text("Mark as finished") }, onClick = {
                                        menu = false; viewModel.setFinished(true); onHideChrome()
                                    })
                                    DropdownMenuItem(text = { Text("Share notes (Markdown)") }, onClick = { menu = false; actions.shareMarkdown() })
                                    DropdownMenuItem(text = { Text("Back up notes (JSON)") }, onClick = { menu = false; actions.backupJson() })
                                    DropdownMenuItem(text = { Text("Restore notes from backup") }, onClick = { menu = false; actions.restoreJson() })
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(containerColor = chromeColor),
                        )
                        // On e-ink the bar is the page's white, so a line marks where it ends.
                        if (eink) HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    }
                }

                // Without a Surface around them, the bars' text and icons would stay black in the dark theme.
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                    Column(Modifier.align(Alignment.BottomCenter)) {
                        if (ttsHere) {
                            TtsBar(ttsState, viewModel.tts, onSettings = { showTtsSettings = true }, Modifier.background(chromeColor))
                        }
                        AnimatedVisibility(
                            visible = chromeVisible,
                            enter = if (eink) EnterTransition.None else slideInVertically { it } + fadeIn(),
                            exit = if (eink) ExitTransition.None else slideOutVertically { it } + fadeOut(),
                        ) {
                            Column {
                                if (eink) HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                                BottomBar(
                                    session, locator, onGo,
                                    onPrevious = { actions.turnPage(forward = false) },
                                    onNext = { actions.turnPage(forward = true) },
                                    showListen = isEpub && !ttsHere,
                                    onListen = { actions.startTts(); onHideChrome() },
                                    modifier = Modifier.background(chromeColor),
                                )
                            }
                        }
                        if (!chromeVisible && !ttsHere) {
                            // EPUB screens are counted in the page itself, after it lays out again.
                            var pages by remember { mutableStateOf<ChapterPages?>(null) }
                            if (isEpub && !settings.scroll) {
                                LaunchedEffect(locator, settings) {
                                    delay(150)
                                    pages = ChapterPages.of(navigator)
                                }
                            }
                            val left = if (isEpub) pages?.left.takeIf { !settings.scroll } else positionsLeft(session, locator)
                            ProgressFooter(locator, left, settings.theme, eink)
                        }
                    }
                }

                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp))
            }

            if (showContents) {
                ModalBottomSheet(
                    onDismissRequest = { showContents = false },
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                ) {
                    ContentsSheet(
                        session = session,
                        locator = locator,
                        annotations = annotations,
                        onLink = { showContents = false; onGoLink(it) },
                        onLocator = { showContents = false; onGo(it); onHideChrome() },
                        onEdit = { viewModel.editAnnotation(it.id) },
                        onDelete = { viewModel.deleteAnnotation(it.id) },
                    )
                }
            }
            if (showSettings) {
                ModalBottomSheet(
                    onDismissRequest = { showSettings = false },
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                ) {
                    ReaderSettingsSheet(settings, viewModel::updateSettings)
                }
            }
            if (searchOpen) {
                val search by viewModel.search.collectAsStateWithLifecycle()
                ModalBottomSheet(
                    onDismissRequest = { viewModel.closeSearch() },
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                ) {
                    SearchSheet(
                        state = search,
                        session = session,
                        onSearch = viewModel::search,
                        onClear = { viewModel.clearSearch(); actions.clearSearchHighlight() },
                        onResult = { viewModel.closeSearch(); actions.showSearchResult(it) },
                    )
                }
            }
            editing?.let { id ->
                annotations.firstOrNull { it.id == id }?.let { annotation ->
                    ModalBottomSheet(onDismissRequest = { viewModel.editAnnotation(null) }) {
                        AnnotationEditor(
                            annotation = annotation,
                            onSave = { viewModel.updateAnnotation(it); viewModel.editAnnotation(null) },
                            onDelete = { viewModel.deleteAnnotation(annotation.id) },
                            onDefine = { annotation.text?.let(viewModel::lookup) },
                        )
                    }
                }
            }
            lookup?.let { l ->
                ModalBottomSheet(onDismissRequest = viewModel::dismissLookup) {
                    LookupSheet(l, onWikipedia = actions::openExternal, onOtherApp = actions::processText)
                }
            }
            if (showTtsSettings) {
                ModalBottomSheet(onDismissRequest = { showTtsSettings = false }) {
                    TtsSettingsSheet(ttsState, onSpeed = viewModel::setTtsSpeed, onPitch = viewModel::setTtsPitch, onTimer = viewModel.tts::setSleepTimer)
                }
            }
        }
    }
}

@Composable
private fun BottomBar(
    session: ReaderSession,
    locator: Locator?,
    onGo: (Locator) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    showListen: Boolean,
    onListen: () -> Unit,
    modifier: Modifier,
) {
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
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            val shown = if (dragging) sliderValue.toInt() else current
            val percent = ((positions.getOrNull(shown)?.locations?.totalProgression ?: locator?.locations?.totalProgression ?: 0.0) * 100).toInt()
            // Page buttons, so the book can be read without tap zones (e.g. with TalkBack).
            IconButton(onClick = onPrevious) {
                Icon(androidx.compose.material.icons.Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous page")
            }
            Text(
                if (positions.isNotEmpty()) "Page ${shown + 1} of ${positions.size} · $percent%" else "$percent%",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onNext) {
                Icon(androidx.compose.material.icons.Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next page")
            }
            if (showListen) {
                FilledTonalButton(onClick = onListen) {
                    Icon(Icons.Filled.Headphones, null)
                    Text("  Listen")
                }
            }
        }
    }
}

/** Small always-on footer while reading: chapter progress and overall percentage. */
/** Pages left in the chapter where a position is a page (PDF and comics). */
private fun positionsLeft(session: ReaderSession, locator: Locator?): Int? {
    val position = locator?.locations?.position ?: return null
    val inChapter = session.positions.filter { it.href == locator.href }
    return if (inChapter.isNotEmpty()) (inChapter.last().locations.position ?: position) - position else null
}

@Composable
private fun ProgressFooter(locator: Locator?, left: Int?, theme: ReaderTheme, eink: Boolean) {
    val total = locator?.locations?.totalProgression ?: return
    val dark = theme == ReaderTheme.Dark || theme == ReaderTheme.Black
    Row(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        // Soft grays fade to nothing on e-ink; use full contrast there.
        val color = when {
            eink -> if (dark) Color.White else Color.Black
            dark -> Color(0xFF8A8A8A)
            else -> Color(0xFF707070)
        }
        Text(
            chapterPagesLeftLabel(left),
            style = MaterialTheme.typography.labelSmall,
            color = color,
        )
        Text("${(total * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = color)
    }
}
