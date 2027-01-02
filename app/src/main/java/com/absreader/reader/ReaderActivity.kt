package com.absreader.reader

import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.combine
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.commitNow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.absreader.R
import com.absreader.data.BookFormat
import com.absreader.data.prefs.AppTheme
import com.absreader.data.prefs.ReaderSettings
import com.absreader.sync.abs.EbookLocationCodec
import com.absreader.ui.theme.AbsReaderTheme
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import androidx.activity.result.contract.ActivityResultContracts
import com.absreader.data.db.AnnotationType
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.readium.r2.navigator.image.ImageNavigatorFragment
import org.readium.r2.navigator.preferences.Axis
import org.readium.r2.navigator.preferences.ReadingProgression
import org.json.JSONObject
import org.readium.r2.navigator.DecorableNavigator
import org.readium.r2.navigator.Decoration
import org.readium.r2.navigator.OverflowableNavigator
import org.readium.r2.navigator.SelectableNavigator
import org.readium.r2.navigator.VisualNavigator
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Layout
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator

@AndroidEntryPoint
class ReaderActivity : AppCompatActivity() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps {
        fun sessions(): ReaderSessions
        fun settings(): com.absreader.data.prefs.SettingsRepository
    }

    private val viewModel: ReaderViewModel by viewModels()
    private var chromeVisible by mutableStateOf(false)
    private var navigator by mutableStateOf<VisualNavigator?>(null)
    /** The navigator the input and observers below are attached to. */
    private var listenersAttachedTo: VisualNavigator? = null
    /** Runs the coroutines that observe [listenersAttachedTo]; cancelled when it's replaced. */
    private var navigatorScope: CoroutineScope? = null
    /** The layout the navigator was built with. A different one needs a new navigator. */
    private var navigatorLayout: PageLayout? = null
    private lateinit var pageCurl: PageCurlLayout
    /**
     * Whether the navigator has shown its first page. Until then Readium reports no positions, and a
     * page turn skips to the next chapter, so turns are ignored and a jump waits in [pendingJump].
     */
    private var navigatorReady = false
    private var pendingJump: Locator? = null
    private val selectionMenu = SelectionMenu { action -> lifecycleScope.launch { onSelectionAction(action) } }

    private val saveJson = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch {
            val json = viewModel.exportJson()
            runCatching { contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) } }
        }
    }

    private val openJson = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        val content = runCatching { contentResolver.openInputStream(uri)?.use { String(it.readBytes()) } }.getOrNull()
        if (content != null) viewModel.importJson(content)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The navigator fragment must be recreated with a factory, so set one before super.onCreate.
        // If the publication is gone (process death), drop the saved fragments and reopen.
        val deps = EntryPointAccessors.fromApplication(applicationContext, Deps::class.java)
        val itemId = intent.getStringExtra(EXTRA_ITEM_ID)
        val existing = itemId?.let { deps.sessions().findByItem(it) }
        if (existing != null && savedInstanceState != null) {
            val (settings, eink) = kotlinx.coroutines.runBlocking {
                deps.settings().currentReaderSettings() to deps.settings().currentEInkMode()
            }
            supportFragmentManager.fragmentFactory =
                NavigatorFactories.fragmentFactory(this, existing, settings, selectionMenu, eink = eink, onReady = ::onNavigatorReady)
            navigatorLayout = settings.pageLayout(resources.configuration)
            navigatorReady = !reportsReady(existing, existing.lastLocator)
            super.onCreate(savedInstanceState)
            chromeVisible = savedInstanceState.getBoolean(STATE_CHROME)
        } else {
            super.onCreate(null)
        }
        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val root = FrameLayout(this)
        val container = PageCurlLayout(this).apply {
            id = R.id.reader_container
            scope = lifecycleScope
            host = curlHost
        }
        pageCurl = container
        val overlay = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val eink by viewModel.einkMode.collectAsState()
                val theme by viewModel.appTheme.collectAsState()
                val dynamic by viewModel.dynamicColor.collectAsState()
                AbsReaderTheme(theme, dynamic, eink) {
                    ReaderOverlay(
                        viewModel = viewModel,
                        chromeVisible = chromeVisible,
                        navigator = navigator,
                        onBack = { finish() },
                        onHideChrome = { setChrome(false) },
                        onGo = ::goTo,
                        onGoLink = ::goTo,
                        actions = overlayActions,
                    )
                }
            }
        }
        root.addView(container, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        root.addView(overlay, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setContentView(root)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                viewModel.state.collectLatest { state ->
                    if (state is ReaderState.Ready) attachNavigator(state.session)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // E-ink mode changes the page colors, so it re-applies the settings too.
                // The app theme colors the toolbar, and so the status bar icons over it.
                combine(viewModel.readerSettings, viewModel.einkMode, viewModel.appTheme) { settings, _, _ -> settings }
                    .collectLatest(::applySettings)
            }
        }
    }

    private fun attachNavigator(session: ReaderSession) {
        if (supportFragmentManager.findFragmentByTag(NavigatorFactories.TAG) == null) {
            addNavigator(session, viewModel.readerSettings.value, session.lastLocator)
        }
        val nav = supportFragmentManager.findFragmentByTag(NavigatorFactories.TAG) as? VisualNavigator ?: return
        navigator = nav
        if (listenersAttachedTo !== nav) {
            listenersAttachedTo = nav
            navigatorScope?.cancel()
            val scope = lifecycleScope + SupervisorJob(lifecycleScope.coroutineContext.job)
            navigatorScope = scope
            attachInput(nav)
            observeLocator(nav, session, scope)
            observeDecorations(nav, scope)
            viewModel.onReaderVisible()
        }
        applySettings(viewModel.readerSettings.value)
    }

    private fun addNavigator(session: ReaderSession, settings: ReaderSettings, at: Locator?) {
        navigatorReady = !reportsReady(session, at)
        supportFragmentManager.fragmentFactory =
            NavigatorFactories.fragmentFactory(
                this, session, settings, selectionMenu, initialLocator = at, eink = viewModel.einkMode.value,
                onReady = ::onNavigatorReady,
            )
        supportFragmentManager.commitNow {
            add(R.id.reader_container, NavigatorFactories.fragmentClass(session.format), Bundle(), NavigatorFactories.TAG)
        }
        navigatorLayout = settings.pageLayout(resources.configuration)
    }

    /**
     * Whether the navigator will report that it's ready. Only reflowable EPUBs do, and not when the
     * position to open at is in a chapter the book doesn't have: that one never loads, so waiting for
     * it would leave the reader unable to turn pages.
     */
    private fun reportsReady(session: ReaderSession, at: Locator?): Boolean {
        val publication = session.publication
        return session.format == BookFormat.Epub && publication.metadata.layout != Layout.FIXED &&
            (at == null || publication.readingOrder.any { it.url().isEquivalent(at.href) })
    }

    private fun canNavigate(): Boolean = navigator != null && navigatorReady

    private fun onNavigatorReady() {
        if (navigatorReady) return
        navigatorReady = true
        pendingJump?.let { navigator?.go(it, animated = false) }
        pendingJump = null
    }

    /**
     * Replaces the navigator with one built for [settings]' layout, open at the same place.
     * The old navigator's observers go with it; the reading session carries on.
     */
    private fun rebuildNavigator(session: ReaderSession, settings: ReaderSettings) {
        val old = supportFragmentManager.findFragmentByTag(NavigatorFactories.TAG) ?: return
        val at = navigator?.currentLocator?.value ?: session.lastLocator
        navigatorScope?.cancel()
        navigatorScope = null
        listenersAttachedTo = null
        navigator = null
        supportFragmentManager.commitNow { remove(old) }
        addNavigator(session, settings, at)
        attachNavigator(session)
    }

    /** Edge taps turn pages (when enabled); a tap in the middle, or any tap while controls show, toggles them. */
    private val overlayActions = object : ReaderOverlayActions {
        override fun turnPage(forward: Boolean) {
            val nav = navigator as? OverflowableNavigator ?: return
            if (!canNavigate()) return
            val animated = !viewModel.einkMode.value
            if (forward) nav.goForward(animated) else nav.goBackward(animated)
        }

        override fun showSearchResult(locator: Locator) {
            goTo(locator)
            setChrome(false)
            lifecycleScope.launch {
                val tint = if (viewModel.einkMode.value) Annotations.EINK_BLACK else SEARCH_TINT
                (navigator as? DecorableNavigator)?.applyDecorations(
                    listOf(Decoration("search", locator, Decoration.Style.Underline(tint = tint))), GROUP_SEARCH,
                )
            }
        }

        override fun clearSearchHighlight() {
            lifecycleScope.launch { (navigator as? DecorableNavigator)?.applyDecorations(emptyList(), GROUP_SEARCH) }
        }

        override fun shareMarkdown() {
            lifecycleScope.launch {
                val text = viewModel.exportMarkdown()
                val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "Notes: ${title()}")
                    .putExtra(Intent.EXTRA_TEXT, text)
                startActivity(Intent.createChooser(intent, "Share notes"))
            }
        }

        override fun backupJson() = saveJson.launch("${title().take(60)} notes.json")

        override fun restoreJson() = openJson.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))

        override fun openExternal(url: String) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
        }

        override fun processText(text: String) {
            val intent = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
                .putExtra(Intent.EXTRA_PROCESS_TEXT, text)
                .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
            runCatching { startActivity(Intent.createChooser(intent, "Look up with")) }
        }

        override fun startTts() {
            // Start reading aloud from the first element on screen when possible.
            lifecycleScope.launch {
                val nav = navigator
                val from = (nav as? VisualNavigator)?.let { runCatching { it.firstVisibleElementLocator() }.getOrNull() }
                    ?: nav?.currentLocator?.value
                viewModel.startTts(from)
            }
        }
    }

    private fun title() = (viewModel.state.value as? ReaderState.Ready)?.session?.title ?: "Book"

    private suspend fun onSelectionAction(action: SelectionAction) {
        val nav = navigator as? SelectableNavigator ?: return
        val selection = nav.currentSelection() ?: return
        val text = selection.locator.text.highlight.orEmpty()
        when (action) {
            SelectionAction.Highlight -> viewModel.addHighlight(selection.locator, Annotations.highlightColors.first(), openEditor = false)
            SelectionAction.Note -> viewModel.addHighlight(selection.locator, Annotations.highlightColors.first(), openEditor = true)
            SelectionAction.Define -> viewModel.lookup(text)
            SelectionAction.Search -> viewModel.openSearch(text)
            SelectionAction.Copy -> {
                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Selection", text))
            }
        }
        nav.clearSelection()
    }

    private fun observeDecorations(nav: VisualNavigator, scope: CoroutineScope) {
        val decorable = nav as? DecorableNavigator ?: return
        decorable.addDecorationListener(GROUP_HIGHLIGHTS, object : DecorableNavigator.Listener {
            override fun onDecorationActivated(event: DecorableNavigator.OnActivatedEvent): Boolean {
                // E-ink highlights can be two decorations, "<id>" and "<id>-underline".
                viewModel.editAnnotation(event.decoration.id.substringBefore('-').toLongOrNull())
                return true
            }
        })
        scope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(viewModel.annotations, viewModel.einkMode, ::Pair).collectLatest { (list, eink) ->
                    val decorations = list.filter { it.type == AnnotationType.Highlight }.flatMap { a ->
                        val locator = runCatching { Locator.fromJSON(JSONObject(a.locatorJson)) }.getOrNull()
                            ?: return@flatMap emptyList<Decoration>()
                        highlightDecorations(a.id.toString(), locator, a.color, eink)
                    }
                    decorable.applyDecorations(decorations, GROUP_HIGHLIGHTS)
                }
            }
        }
        // Follow the sentence being read aloud.
        scope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.tts.state
                    .map { s -> s.utteranceLocator.takeIf { s.active && s.itemId == currentItemId() } }
                    .distinctUntilChanged()
                    .collectLatest { locator ->
                        if (locator == null) {
                            decorable.applyDecorations(emptyList(), GROUP_TTS)
                        } else {
                            val tint = if (viewModel.einkMode.value) Annotations.EINK_GRAY else TTS_TINT
                            decorable.applyDecorations(
                                listOf(Decoration("tts", locator, Decoration.Style.Highlight(tint = tint))), GROUP_TTS,
                            )
                            if (!chromeVisible && viewModel.tts.state.value.follow) {
                                lastTtsMoveAt = android.os.SystemClock.elapsedRealtime()
                                if (canNavigate()) nav.go(locator, animated = false) else pendingJump = locator
                            }
                        }
                    }
            }
        }
    }

    /**
     * How a highlight is drawn: in its color, or in e-ink mode as a shade, an underline or both,
     * since the colors turn into similar grays there.
     */
    private fun highlightDecorations(id: String, locator: Locator, color: Int?, eink: Boolean): List<Decoration> {
        if (!eink) {
            return listOf(Decoration(id, locator, Decoration.Style.Highlight(tint = color ?: Annotations.highlightColors.first())))
        }
        val style = Annotations.einkStyle(color)
        return listOfNotNull(
            style.shade?.let { Decoration(id, locator, Decoration.Style.Highlight(tint = it)) },
            style.underline?.let {
                Decoration(if (style.shade == null) id else "$id-underline", locator, Decoration.Style.Underline(tint = it))
            },
        )
    }

    /** When read-aloud last turned the page, to tell its moves from the user's. */
    private var lastTtsMoveAt = 0L

    /** Called for page moves the user made; pauses read-aloud's page following. */
    private fun onUserNavigated() {
        val tts = viewModel.tts.state.value
        if (tts.active && tts.itemId == currentItemId()) viewModel.tts.userNavigated()
    }

    private fun currentItemId() = (viewModel.state.value as? ReaderState.Ready)?.session?.itemId

    private fun attachInput(nav: VisualNavigator) {
        nav.addInputListener(object : InputListener {
            override fun onTap(event: TapEvent): Boolean {
                val width = nav.publicationView.width.takeIf { it > 0 } ?: return false
                val x = event.point.x / width
                val overflowable = nav as? OverflowableNavigator
                if (!chromeVisible && overflowable != null && viewModel.readerSettings.value.tapEdgesTurnPages) {
                    when {
                        x < EDGE -> { turnPage(forward = false); return true }
                        x > 1 - EDGE -> { turnPage(forward = true); return true }
                    }
                }
                setChrome(!chromeVisible)
                return true
            }
        })
    }

    @OptIn(FlowPreview::class, ExperimentalReadiumApi::class)
    private fun observeLocator(nav: VisualNavigator, session: ReaderSession, scope: CoroutineScope) {
        scope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var replay = true // the current location, re-sent on every start: not a move
                nav.currentLocator
                    .distinctUntilChanged { a, b -> a.locations == b.locations && a.href == b.href }
                    .onEach {
                        // Swipes aren't reported as input events: a move read-aloud didn't make
                        // recently must be the user's.
                        if (!replay && android.os.SystemClock.elapsedRealtime() - lastTtsMoveAt > TTS_MOVE_WINDOW_MS) onUserNavigated()
                        replay = false
                        viewModel.onPageTurn(it)
                    }
                    .debounce(1_000)
                    .collectLatest { locator ->
                        val path = if (session.format == BookFormat.Epub) elementPath(nav) else null
                        viewModel.savePosition(locator, path)
                    }
            }
        }
    }

    /** CFI element path of the first visible element, computed in the page's WebView. */
    @OptIn(ExperimentalReadiumApi::class)
    private suspend fun elementPath(nav: VisualNavigator): String? = runCatching {
        val epub = nav as? EpubNavigatorFragment ?: return null
        val selector = epub.firstVisibleElementLocator()?.locations?.otherLocations?.get("cssSelector") as? String
            ?: return null
        val raw = epub.evaluateJavascript(EbookLocationCodec.elementPathScript(selector)) ?: return null
        // evaluateJavascript returns a JSON-encoded string.
        (Json.parseToJsonElement(raw) as? JsonPrimitive)?.content?.takeIf { it.startsWith("/") }
    }.getOrNull()

    /**
     * Turns the page for a tap or key press: with a page curl where the navigator supports one, a slide
     * otherwise, or instantly when page turn animation is off or e-ink mode is on (as e-ink screens need).
     */
    private fun turnPage(forward: Boolean) {
        val nav = navigator as? OverflowableNavigator ?: return
        if (!canNavigate()) return
        if (curlHost.curlEnabled()) {
            pageCurl.turnAnimated(forward)
            return
        }
        onUserNavigated()
        val animated = viewModel.readerSettings.value.pageTurnAnimation && !viewModel.einkMode.value
        if (forward) nav.goForward(animated) else nav.goBackward(animated)
    }

    private val curlHost = object : PageCurlLayout.Host {
        private var turnedFrom: Locator? = null

        override fun curlEnabled(): Boolean =
            viewModel.readerSettings.value.pageTurnAnimation && !viewModel.einkMode.value && turnsSideways()

        // E-ink screens ghost and smear while the navigator slides its pages under the finger.
        // Until the book has loaded, this also keeps swipes from the navigator: [turn] ignores them.
        override fun instantSwipeEnabled(): Boolean = !canNavigate() || (viewModel.einkMode.value && turnsSideways())

        /** Whether swipes turn pages: paginated sideways, with no controls showing. */
        @OptIn(ExperimentalReadiumApi::class)
        private fun turnsSideways(): Boolean {
            if (chromeVisible) return false
            // PDFs scroll; reflowable and image books turn pages sideways.
            val nav = navigator as? OverflowableNavigator ?: return false
            if (nav !is EpubNavigatorFragment && nav !is ImageNavigatorFragment) return false
            val overflow = nav.overflow.value
            return !overflow.scroll && overflow.axis == Axis.HORIZONTAL
        }

        @OptIn(ExperimentalReadiumApi::class)
        override fun rightToLeft(): Boolean =
            (navigator as? OverflowableNavigator)?.overflow?.value?.readingProgression == ReadingProgression.RTL

        override fun turn(forward: Boolean): Boolean {
            val nav = navigator as? OverflowableNavigator ?: return false
            if (!canNavigate()) return false
            turnedFrom = nav.currentLocator.value
            onUserNavigated()
            return if (forward) nav.goForward(animated = false) else nav.goBackward(animated = false)
        }

        override suspend fun awaitTurn(): Boolean {
            val nav = navigator ?: return false
            val from = turnedFrom ?: return false
            val moved = withTimeoutOrNull(TURN_TIMEOUT_MS) {
                nav.currentLocator.first { it.href != from.href || it.locations != from.locations }
            } != null
            // The locator updates as the page scrolls; give the new page a few frames to paint.
            if (moved) delay(PAINT_DELAY_MS)
            return moved
        }
    }

    private fun applySettings(settings: ReaderSettings) {
        val session = (viewModel.state.value as? ReaderState.Ready)?.session
        if (session?.format == BookFormat.Epub && navigator != null && settings.pageLayout(resources.configuration) != navigatorLayout) {
            rebuildNavigator(session, settings) // applies the rest of the settings once attached
            return
        }
        val eink = viewModel.einkMode.value
        pageCurl.paperColor = settings.theme.pageColor(eink).toInt()
        (navigator as? EpubNavigatorFragment)?.submitPreferences(settings.toEpubPreferences(eink))
        if (settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateSystemBars(settings)
    }

    private fun setChrome(visible: Boolean) {
        chromeVisible = visible
        updateSystemBars(viewModel.readerSettings.value)
    }

    private fun updateSystemBars(settings: ReaderSettings) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        val systemDark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val dark = when (viewModel.appTheme.value.takeIf { chromeVisible }) {
            AppTheme.Light -> false
            AppTheme.Dark -> true
            else -> systemDark
        }
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
        if (settings.immersive && !chromeVisible) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun goTo(locator: Locator) {
        onUserNavigated()
        if (canNavigate()) navigator?.go(locator, animated = false) else pendingJump = locator
    }

    private fun goTo(link: Link) {
        val session = (viewModel.state.value as? ReaderState.Ready)?.session
        session?.publication?.locatorFromLink(link)?.let(::goTo)
        setChrome(false)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val nav = navigator as? OverflowableNavigator
        if (nav != null && viewModel.readerSettings.value.volumeKeysTurnPages && !chromeVisible) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> { turnPage(forward = true); return true }
                KeyEvent.KEYCODE_VOLUME_UP -> { turnPage(forward = false); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CHROME, chromeVisible)
    }

    override fun onStart() {
        super.onStart()
        if (navigator != null) viewModel.onReaderVisible()
    }

    override fun onStop() {
        super.onStop()
        viewModel.onReaderHidden()
        viewModel.flush()
    }

    companion object {
        const val EXTRA_ITEM_ID = "itemId"
        private const val STATE_CHROME = "chrome"
        private const val EDGE = 0.25f
        /** How long a page turn may take to show before it counts as not having moved (book start or end). */
        private const val TURN_TIMEOUT_MS = 700L
        private const val PAINT_DELAY_MS = 48L
        /** Locator changes this soon after read-aloud turned the page are its own. */
        private const val TTS_MOVE_WINDOW_MS = 3_000L
        private const val GROUP_HIGHLIGHTS = "highlights"
        private const val GROUP_SEARCH = "search"
        private const val GROUP_TTS = "tts"
        private const val SEARCH_TINT = 0xFFFF7043.toInt()
        private const val TTS_TINT = 0x6681D4FA

        fun intent(context: Context, itemId: String): Intent =
            Intent(context, ReaderActivity::class.java).putExtra(EXTRA_ITEM_ID, itemId)
    }
}
