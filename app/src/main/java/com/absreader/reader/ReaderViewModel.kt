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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.readium.adapter.pdfium.document.PdfiumDocumentFactory
import org.readium.r2.shared.publication.Locator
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
) : ViewModel() {
    private val itemId: String = checkNotNull(savedState[ReaderActivity.EXTRA_ITEM_ID])

    private val _state = MutableStateFlow<ReaderState>(ReaderState.Loading)
    val state: StateFlow<ReaderState> = _state.asStateFlow()

    val readerSettings: StateFlow<ReaderSettings> =
        settings.readerSettings.stateIn(viewModelScope, SharingStarted.Eagerly, ReaderSettings())

    init {
        viewModelScope.launch { open() }
    }

    private suspend fun open() {
        try {
            val (account, client) = accounts.activeClient() ?: error("You're signed out.")
            sessions.get(account.id, itemId)?.let {
                _state.value = ReaderState.Ready(it)
                return
            }
            val book = books.get(account.id, itemId) ?: error("This book isn't on the device.")
            val path = book.filePath ?: error("Download the book before reading.")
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
                val initial = LocatorResolver.initialLocator(
                    publication, format, positions, progress.get(account.id, itemId),
                )
                ReaderSession(account.id, itemId, book.title, format, publication, positions, initial)
            }
            sessions.set(session)
            books.markOpened(account.id, itemId)
            _state.value = ReaderState.Ready(session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.value = ReaderState.Error(e.message ?: "Couldn't open this book.")
        }
    }

    /**
     * Saves a reading position. [elementPath] is the CFI path of the first visible element
     * (EPUB only); it makes the ABS web reader land closer to the same spot.
     */
    fun savePosition(locator: Locator, elementPath: String?) {
        val session = (state.value as? ReaderState.Ready)?.session ?: return
        session.lastLocator = locator
        val location = when (session.format) {
            BookFormat.Epub -> LocatorResolver.spineIndex(session.publication, locator)
                .takeIf { it >= 0 }?.let { EbookLocationCodec.buildCfi(it, elementPath) }
            BookFormat.Pdf, BookFormat.Cbz -> LocatorResolver.pageLocation(locator)
        }
        val total = locator.locations.totalProgression ?: 0.0
        val atEnd = session.positions.lastOrNull()?.let { last ->
            locator.locations.position != null && locator.locations.position == last.locations.position
        } == true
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
    }

    fun updateSettings(transform: (ReaderSettings) -> ReaderSettings) {
        viewModelScope.launch { settings.updateReaderSettings(transform) }
    }

    /** Push right away when the reader goes to the background. */
    fun flush() = syncScheduler.schedulePush(delaySeconds = 0)

    fun closeSession() {
        (state.value as? ReaderState.Ready)?.session?.let(sessions::close)
    }
}
