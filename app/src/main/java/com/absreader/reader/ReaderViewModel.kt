package com.absreader.reader

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.absreader.data.AccountRepository
import com.absreader.data.BookFormat
import com.absreader.data.BookRepository
import com.absreader.data.prefs.ReaderSettings
import com.absreader.data.prefs.SettingsRepository
import com.absreader.sync.ProgressRepository
import com.absreader.sync.ProgressSyncScheduler
import com.absreader.sync.abs.EbookLocationCodec
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import com.absreader.data.db.AnnotationEntity
import com.absreader.data.db.AnnotationType
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import org.readium.r2.shared.publication.services.search.search
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.readium.adapter.pdfium.document.PdfiumDocumentFactory
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.services.cover
import org.readium.r2.shared.publication.services.positions
import org.readium.r2.shared.util.asset.AssetRetriever
import org.readium.r2.shared.util.getOrElse
import org.readium.r2.shared.util.http.DefaultHttpClient
import org.readium.r2.streamer.PublicationOpener
import org.readium.r2.streamer.parser.DefaultPublicationParser
import java.io.File
import javax.inject.Inject

sealed interface ReaderState {
    data object Loading : ReaderState
    data class Ready(val session: ReaderSession) : ReaderState
    data class Error(val message: String) : ReaderState
}

@HiltViewModel
class ReaderViewModel @Inject constructor(
    private val app: Application,
    savedState: SavedStateHandle,
    private val accounts: AccountRepository,
    private val books: BookRepository,
    private val progress: ProgressRepository,
    private val sessions: ReaderSessions,
    private val syncScheduler: ProgressSyncScheduler,
    private val settings: SettingsRepository,
    private val annotationRepo: com.absreader.annotations.AnnotationRepository,
    private val sessionDao: com.absreader.data.db.ReadingSessionDao,
    val tts: com.absreader.tts.TtsController,
    private val dictionary: com.absreader.lookup.DictionaryClient,
    private val liveSync: com.absreader.sync.LiveSyncManager,
    private val trackers: com.absreader.trackers.TrackerRepository,
    private val trackerCredentials: com.absreader.trackers.TrackerCredentials,
    private val hardcover: com.absreader.trackers.hardcover.HardcoverService,
    private val sleepCover: com.absreader.sleep.SleepCover,
    @com.absreader.di.ApplicationScope private val appScope: kotlinx.coroutines.CoroutineScope,
) : ViewModel() {
    private val itemId: String = checkNotNull(savedState[ReaderActivity.EXTRA_ITEM_ID])

    /** The session this screen holds; released when the screen goes away for good. Declared before init, which opens it. */
    private var acquired: ReaderSession? = null

    private val _state = MutableStateFlow<ReaderState>(ReaderState.Loading)
    val state: StateFlow<ReaderState> = _state.asStateFlow()

    val readerSettings: StateFlow<ReaderSettings> =
        settings.readerSettings.stateIn(viewModelScope, SharingStarted.Eagerly, ReaderSettings())

    val appTheme: StateFlow<com.absreader.data.prefs.AppTheme> =
        settings.appTheme.stateIn(viewModelScope, SharingStarted.Eagerly, com.absreader.data.prefs.AppTheme.System)
    val dynamicColor: StateFlow<Boolean> = settings.dynamicColor.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val einkMode: StateFlow<Boolean> =
        settings.einkMode.stateIn(viewModelScope, SharingStarted.Eagerly, com.absreader.ui.theme.EInk.isEInkDevice)

    init {
        viewModelScope.launch { open() }
        viewModelScope.launch {
            liveSync.changes.collect { change ->
                val session = ready ?: return@collect
                if (change.accountId != session.accountId || change.itemId != session.itemId) return@collect
                val target = LocatorResolver.initialLocator(
                    session.publication, session.format, session.positions, progress.get(session.accountId, session.itemId),
                    session.spine,
                ) ?: return@collect
                _remoteJump.value = RemoteJump(target, change.progress)
            }
        }
    }

    /** A newer position from another device, offered to the reader. */
    private val _remoteJump = MutableStateFlow<RemoteJump?>(null)
    val remoteJump: StateFlow<RemoteJump?> = _remoteJump.asStateFlow()

    fun dismissRemoteJump() {
        _remoteJump.value = null
    }

    // --- annotations ---------------------------------------------------------------------

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val annotations: StateFlow<List<AnnotationEntity>> = _state.flatMapLatest { s ->
        if (s is ReaderState.Ready) annotationRepo.observe(s.session.accountId, s.session.itemId) else flowOf(emptyList())
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Annotation whose editor sheet is open. */
    private val _editing = MutableStateFlow<Long?>(null)
    val editing: StateFlow<Long?> = _editing.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    private val ready get() = (state.value as? ReaderState.Ready)?.session

    fun bookmarkAt(locator: Locator?): AnnotationEntity? {
        locator ?: return null
        return annotations.value.firstOrNull { it.type == AnnotationType.Bookmark && Annotations.samePage(it, locator) }
    }

    fun toggleBookmark(locator: Locator) {
        val session = ready ?: return
        viewModelScope.launch {
            val existing = bookmarkAt(locator)
            if (existing != null) {
                annotationRepo.delete(existing.id)
                _messages.tryEmit("Bookmark removed")
            } else {
                annotationRepo.add(
                    session.accountId, session.itemId, AnnotationType.Bookmark,
                    locatorJson = locator.toJSON().toString(),
                    progression = locator.locations.totalProgression ?: 0.0,
                    text = Annotations.snippet(locator),
                    chapter = session.chapterTitle(locator),
                )
                _messages.tryEmit("Page bookmarked")
            }
        }
    }

    fun addHighlight(locator: Locator, color: Int, openEditor: Boolean) {
        val session = ready ?: return
        viewModelScope.launch {
            val id = annotationRepo.add(
                session.accountId, session.itemId, AnnotationType.Highlight,
                locatorJson = locator.toJSON().toString(),
                progression = locator.locations.totalProgression ?: 0.0,
                text = locator.text.highlight,
                chapter = session.chapterTitle(locator),
                color = color,
            )
            if (openEditor) _editing.value = id
            // "Ask each time": offer to post it to the Hardcover journal.
            if (trackerCredentials.journalMode.first() == com.absreader.trackers.hardcover.JournalMode.Ask &&
                hardcoverLink(session) != null
            ) {
                journalOffers.update { it + id }
            }
        }
    }

    // --- Hardcover ------------------------------------------------------------------------

    /** Highlights just made, offered for the Hardcover journal one at a time, oldest first. */
    private val journalOffers = MutableStateFlow<List<Long>>(emptyList())
    val journalOffer: StateFlow<Long?> = journalOffers.map { it.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Answers the offer for highlight [id]; later ones are offered next. */
    fun answerJournalOffer(id: Long?, post: Boolean) {
        id ?: return
        journalOffers.update { it - id }
        if (post) viewModelScope.launch { annotationRepo.postToJournal(id) }
    }

    /** The rating sheet shown on finishing a book, prefilled from Hardcover when online. */
    private val _finishPrompt = MutableStateFlow<FinishPrompt?>(null)
    val finishPrompt: StateFlow<FinishPrompt?> = _finishPrompt.asStateFlow()
    private var promptedAtEnd = false

    private suspend fun hardcoverLink(session: ReaderSession) =
        trackers.link(session.accountId, session.itemId, com.absreader.trackers.TrackerId.Hardcover)
            ?.takeIf { hardcover.isConnected() }

    /** Shows the rating sheet if the book is on Hardcover and the user wants to be asked. */
    private fun offerRating(markFinished: Boolean) {
        val session = ready ?: return
        viewModelScope.launch {
            if (!trackerCredentials.askRatingOnFinish.first()) return@launch
            val link = hardcoverLink(session) ?: return@launch
            _finishPrompt.value = FinishPrompt(markFinished)
            // Prefill what's already on Hardcover; offline the sheet just starts empty.
            val entry = link.remoteBookId.toIntOrNull()?.let { id ->
                withTimeoutOrNull(5_000) { runCatching { hardcover.entry(id) }.getOrNull() }
            } ?: return@launch
            _finishPrompt.value = _finishPrompt.value?.copy(
                rating = entry.rating, review = entry.review, spoilers = entry.reviewHasSpoilers,
            )
        }
    }

    /** [update] is what the sheet changed; null when the stars and review were left as they were. */
    fun answerFinishPrompt(confirmed: Boolean, update: com.absreader.trackers.hardcover.RatingUpdate?) {
        val prompt = _finishPrompt.value ?: return
        _finishPrompt.value = null
        val session = ready ?: return
        if (!confirmed) return
        viewModelScope.launch {
            if (prompt.markFinished) progress.setFinished(session.accountId, session.itemId, true)
            if (update != null) trackers.rate(session.accountId, session.itemId, update)
        }
    }

    fun editAnnotation(id: Long?) {
        _editing.value = id
    }

    fun updateAnnotation(annotation: AnnotationEntity) {
        viewModelScope.launch { annotationRepo.update(annotation) }
    }

    fun deleteAnnotation(id: Long) {
        _editing.value = null
        viewModelScope.launch { annotationRepo.delete(id) }
    }

    suspend fun exportMarkdown(): String {
        val session = ready ?: return ""
        return com.absreader.annotations.AnnotationExport.toMarkdown(exportBook(session), annotationRepo.getAll(session.accountId, session.itemId))
    }

    suspend fun exportJson(): String {
        val session = ready ?: return ""
        return com.absreader.annotations.AnnotationExport.toJson(exportBook(session), annotationRepo.getAll(session.accountId, session.itemId))
    }

    private suspend fun exportBook(session: ReaderSession) = com.absreader.annotations.ExportedBook(
        session.itemId, session.title, books.get(session.accountId, session.itemId)?.author,
    )

    fun importJson(content: String) {
        val session = ready ?: return
        viewModelScope.launch {
            val message = try {
                val added = annotationRepo.import(session.accountId, session.itemId, content)
                if (added == 0) "Nothing new to import" else "Imported $added notes and bookmarks"
            } catch (e: IllegalArgumentException) {
                e.message ?: "Couldn't import that file."
            }
            _messages.tryEmit(message)
        }
    }

    // --- search ----------------------------------------------------------------------------

    private val _search = MutableStateFlow(SearchState())
    val search: StateFlow<SearchState> = _search.asStateFlow()
    private var searchJob: kotlinx.coroutines.Job? = null

    @OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)
    fun search(query: String) {
        val session = ready ?: return
        searchJob?.cancel()
        if (query.isBlank()) {
            _search.value = SearchState()
            return
        }
        _search.value = SearchState(query = query, running = true)
        searchJob = viewModelScope.launch(Dispatchers.Default) {
            val iterator = session.publication.search(query)
            if (iterator == null) {
                _search.value = SearchState(query, error = "This book can't be searched.")
                return@launch
            }
            try {
                val results = mutableListOf<Locator>()
                while (results.size < MAX_SEARCH_RESULTS) {
                    val page = iterator.next().getOrElse {
                        _search.value = _search.value.copy(running = false, error = "Search failed.")
                        return@launch
                    } ?: break
                    results += page.locators
                    _search.value = SearchState(query, running = true, results = results.toList())
                }
                _search.value = SearchState(query, running = false, results = results.take(MAX_SEARCH_RESULTS),
                    truncated = results.size >= MAX_SEARCH_RESULTS)
            } finally {
                iterator.close()
            }
        }
    }

    private val _searchOpen = MutableStateFlow(false)
    val searchOpen: StateFlow<Boolean> = _searchOpen.asStateFlow()

    fun openSearch(query: String = "") {
        _searchOpen.value = true
        if (query.isNotBlank()) search(query)
    }

    /** Closes the search sheet but keeps results, so reopening shows them again. */
    fun closeSearch() {
        _searchOpen.value = false
    }

    fun clearSearch() {
        searchJob?.cancel()
        _search.value = SearchState()
    }

    // --- dictionary --------------------------------------------------------------------------

    private val _lookup = MutableStateFlow<LookupState?>(null)
    val lookup: StateFlow<LookupState?> = _lookup.asStateFlow()

    fun lookup(text: String) {
        val session = ready ?: return
        val language = session.publication.metadata.languages.firstOrNull()
        _lookup.value = LookupState(text.trim(), null)
        viewModelScope.launch {
            val result = dictionary.lookup(text, language)
            if (_lookup.value?.text == text.trim()) _lookup.value = LookupState(text.trim(), result)
        }
    }

    fun dismissLookup() {
        _lookup.value = null
    }

    // --- text to speech ----------------------------------------------------------------------

    fun startTts(from: Locator?) {
        val session = ready ?: return
        viewModelScope.launch {
            val current = readerSettings.value
            // Read-aloud keeps the publication open until speech stops, even if the reader closes.
            val held = sessions.acquire(session)
            tts.start(session.itemId, held.publication, from, current.ttsSpeed, current.ttsPitch) { sessions.release(held) }
        }
    }

    fun setTtsSpeed(speed: Double) {
        tts.setSpeed(speed)
        updateSettings { it.copy(ttsSpeed = speed) }
    }

    fun setTtsPitch(pitch: Double) {
        tts.setPitch(pitch)
        updateSettings { it.copy(ttsPitch = pitch) }
    }

    // --- reading stats -----------------------------------------------------------------------

    private var tracker: com.absreader.stats.ReadingSessionTracker? = null

    fun onReaderVisible() {
        val session = ready ?: return
        val t = tracker ?: com.absreader.stats.ReadingSessionTracker(session.accountId, session.itemId).also { tracker = it }
        t.start(System.currentTimeMillis(), session.lastLocator?.locations?.totalProgression ?: 0.0)
    }

    fun onReaderHidden() {
        tracker?.stop(System.currentTimeMillis())?.let(::saveReadingSession)
        // Keep the home-screen widget's progress current.
        viewModelScope.launch { com.absreader.widget.ContinueReadingWidget.refresh(app) }
    }

    /** Last place counted as a page turn. Starts at where the book opened, so opening isn't a turn. */
    private var lastTurn: Locator? = null
    private var lastTurnSet = false

    fun onPageTurn(locator: Locator) {
        if (!lastTurnSet) {
            lastTurnSet = true
            lastTurn = ready?.lastLocator
        }
        // The navigator re-reports its location when it opens and after every rotation or return
        // to the foreground; only real moves count.
        if (LocatorResolver.samePlace(lastTurn, locator)) return
        lastTurn = locator
        tracker?.onPageTurn(System.currentTimeMillis(), locator.locations.totalProgression ?: 0.0)
            ?.let(::saveReadingSession)
    }

    private fun saveReadingSession(entity: com.absreader.data.db.ReadingSessionEntity) {
        viewModelScope.launch { sessionDao.insert(entity) }
    }

    private suspend fun open() {
        try {
            val (account, client) = accounts.activeClient() ?: error("You're signed out.")
            sessions.get(account.id, itemId)?.let {
                acquired = sessions.acquire(it)
                _state.value = ReaderState.Ready(acquired!!)
                showSleepCover(acquired!!, client)
                return
            }
            val book = books.get(account.id, itemId) ?: error("This book isn't on the device.")
            val path = book.filePath ?: error("Download the book before reading.")
            if (!books.verifyDownload(account.id, itemId)) error("The downloaded file is missing. Download the book again.")
            val format = BookFormat.from(book.ebookFormat) ?: error("This format isn't supported yet.")

            // Get the freshest position from the server, but never block reading for long.
            withTimeoutOrNull(4_000) { progress.pull(account.id, client, itemId) }

            val session = withContext(Dispatchers.IO) {
                val http = DefaultHttpClient()
                val assetRetriever = AssetRetriever(app.contentResolver, http)
                val opener = PublicationOpener(
                    DefaultPublicationParser(app, http, assetRetriever, PdfiumDocumentFactory(app)),
                )
                val asset = assetRetriever.retrieve(File(path))
                    .getOrElse { throw IllegalStateException("Couldn't read the file. Try downloading it again.") }
                val publication = opener.open(asset, allowUserInteraction = false)
                    .getOrElse { throw IllegalStateException("Couldn't open this book: ${it.message}") }
                val positions = publication.positions()
                val spine = if (format == BookFormat.Epub) EpubSpine.read(publication) else EpubSpine.fromReadingOrder(publication)
                val initial = LocatorResolver.initialLocator(
                    publication, format, positions, progress.get(account.id, itemId), spine,
                )
                ReaderSession(account.id, itemId, book.title, format, publication, positions, initial, spine)
            }
            val shared = sessions.acquire(session)
            acquired = shared
            books.markOpened(account.id, itemId)
            viewModelScope.launch { runCatching { trackers.autoMatch(account.id, itemId) } }
            _state.value = ReaderState.Ready(shared)
            showSleepCover(shared, client)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.value = ReaderState.Error(e.message ?: "Couldn't open this book.")
        }
    }

    /** Puts this book's cover on the device's sleep screen, if that's turned on. */
    private fun showSleepCover(session: ReaderSession, client: com.absreader.sync.abs.AbsClient) {
        // Outlives this screen, so closing the book right away doesn't cancel it. Holds the session
        // meanwhile so the publication stays open for the fallback cover.
        val held = sessions.acquire(session)
        appScope.launch {
            try {
                val author = books.get(session.accountId, session.itemId)?.author
                sleepCover.show(session.itemId, session.title, author, client.coverUrl(session.itemId, com.absreader.sleep.SleepCover.COVER_WIDTH)) {
                    held.publication.cover()
                }
            } finally {
                sessions.release(held)
            }
        }
    }

    /**
     * Saves a reading position. [elementPath] is the CFI path of the first visible element
     * (EPUB only); it makes the ABS web reader land closer to the same spot.
     */
    fun savePosition(locator: Locator, elementPath: String?) {
        val session = (state.value as? ReaderState.Ready)?.session ?: return
        // Where the book opened (or the page we last saved) isn't a new position. Saving it would
        // stamp a possibly stale position as a fresh local edit, and that would beat a newer one
        // from another device that the open-time pull didn't fetch in time.
        if (LocatorResolver.samePlace(session.lastLocator, locator)) return
        session.lastLocator = locator
        val location = when (session.format) {
            BookFormat.Epub -> LocatorResolver.cfiFor(session.publication, session.spine, locator, elementPath)
            BookFormat.Pdf, BookFormat.Cbz -> LocatorResolver.pageLocation(locator)
        }
        val total = locator.locations.totalProgression ?: 0.0
        val atEnd = session.positions.lastOrNull()?.let { last ->
            locator.locations.position != null && locator.locations.position == last.locations.position
        } == true
        if (atEnd && !promptedAtEnd) {
            promptedAtEnd = true
            viewModelScope.launch {
                if (progress.get(session.accountId, session.itemId)?.isFinished != true) offerRating(markFinished = true)
            }
        }
        viewModelScope.launch {
            progress.saveLocal(
                session.accountId, session.itemId,
                locatorJson = locator.toJSON().toString(),
                progress = if (atEnd) 1.0 else total,
                ebookLocation = location,
            )
        }
    }

    fun setFinished(finished: Boolean) {
        val session = (state.value as? ReaderState.Ready)?.session ?: return
        viewModelScope.launch { progress.setFinished(session.accountId, session.itemId, finished) }
        if (finished) offerRating(markFinished = false)
    }

    fun updateSettings(transform: (ReaderSettings) -> ReaderSettings) {
        viewModelScope.launch { settings.updateReaderSettings(transform) }
    }

    /** Push right away when the reader goes to the background. */
    fun flush() = syncScheduler.schedulePush(delaySeconds = 0)

    override fun onCleared() {
        // Read-aloud holds its own reference, so speech continues after the reader closes.
        acquired?.let(sessions::release)
        acquired = null
    }

    companion object {
        const val MAX_SEARCH_RESULTS = 500
    }
}

data class RemoteJump(val locator: Locator, val progress: Double)

/** The "finished?" sheet, prefilled with Hardcover's current rating once it arrives. */
data class FinishPrompt(
    val markFinished: Boolean,
    val rating: Double? = null,
    val review: String? = null,
    val spoilers: Boolean = false,
)

data class SearchState(
    val query: String = "",
    val running: Boolean = false,
    val results: List<Locator> = emptyList(),
    val truncated: Boolean = false,
    val error: String? = null,
)

/** [result] is null while loading. */
data class LookupState(val text: String, val result: com.absreader.lookup.LookupResult?)

object Annotations {
    val highlightColorNames = listOf("Yellow", "Green", "Blue", "Pink", "Purple")
    val highlightColors = listOf(0xFFFFE066.toInt(), 0xFF9BE08A.toInt(), 0xFF8EC5FF.toInt(), 0xFFFF9EC4.toInt(), 0xFFC7A3FF.toInt())

    /** How a highlight is drawn in e-ink mode: a shade behind the text, an underline, or both. Null means none. */
    data class EInkStyle(val shade: Int?, val underline: Int?)

    /**
     * The e-ink style for a highlight color. The five colors turn into similar grays on e-ink, so each
     * gets a style that tells it apart instead; the saved color doesn't change.
     */
    fun einkStyle(color: Int?): EInkStyle = when (highlightColors.indexOf(color ?: highlightColors.first())) {
        1 -> EInkStyle(shade = null, underline = EINK_BLACK)
        2 -> EInkStyle(shade = EINK_BLACK, underline = EINK_BLACK)
        3 -> EInkStyle(shade = null, underline = EINK_GRAY)
        4 -> EInkStyle(shade = EINK_GRAY, underline = null)
        else -> EInkStyle(shade = EINK_BLACK, underline = null)
    }

    const val EINK_BLACK = 0xFF000000.toInt()
    const val EINK_GRAY = 0xFF808080.toInt()

    /** Same page: same resource and position, or very close progression when positions are missing. */
    fun samePage(annotation: AnnotationEntity, locator: Locator): Boolean {
        val saved = runCatching { Locator.fromJSON(org.json.JSONObject(annotation.locatorJson)) }.getOrNull() ?: return false
        if (!saved.href.removeFragment().isEquivalent(locator.href.removeFragment())) return false
        val a = saved.locations.position
        val b = locator.locations.position
        if (a != null && b != null) return a == b
        val pa = saved.locations.progression ?: return false
        val pb = locator.locations.progression ?: return false
        return kotlin.math.abs(pa - pb) < 0.01
    }

    fun snippet(locator: Locator): String? =
        (locator.text.highlight ?: locator.text.after)?.trim()?.replace(Regex("\\s+"), " ")?.take(160)?.ifBlank { null }
}
