package com.absreader.reader

import android.content.Context
import android.content.Intent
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
import com.absreader.data.prefs.ReaderSettings
import com.absreader.sync.abs.EbookLocationCodec
import com.absreader.ui.theme.AbsReaderTheme
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.readium.r2.navigator.OverflowableNavigator
import org.readium.r2.navigator.VisualNavigator
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.shared.ExperimentalReadiumApi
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
    private var listenersAttachedTo: VisualNavigator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // The navigator fragment must be recreated with a factory, so set one before super.onCreate.
        // If the publication is gone (process death), drop the saved fragments and reopen.
        val deps = EntryPointAccessors.fromApplication(applicationContext, Deps::class.java)
        val itemId = intent.getStringExtra(EXTRA_ITEM_ID)
        val existing = deps.sessions().current?.takeIf { it.itemId == itemId }
        if (existing != null && savedInstanceState != null) {
            val settings = kotlinx.coroutines.runBlocking { deps.settings().currentReaderSettings() }
            supportFragmentManager.fragmentFactory = NavigatorFactories.fragmentFactory(this, existing, settings)
            super.onCreate(savedInstanceState)
        } else {
            super.onCreate(null)
        }
        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val root = FrameLayout(this)
        val container = FrameLayout(this).apply { id = R.id.reader_container }
        val overlay = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                AbsReaderTheme {
                    ReaderOverlay(
                        viewModel = viewModel,
                        chromeVisible = chromeVisible,
                        navigator = navigator,
                        onBack = { finish() },
                        onHideChrome = { setChrome(false) },
                        onGo = ::goTo,
                        onGoLink = ::goTo,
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
                viewModel.readerSettings.collectLatest(::applySettings)
            }
        }
    }

    private fun attachNavigator(session: ReaderSession) {
        var fragment = supportFragmentManager.findFragmentByTag(NavigatorFactories.TAG)
        if (fragment == null) {
            supportFragmentManager.fragmentFactory =
                NavigatorFactories.fragmentFactory(this, session, viewModel.readerSettings.value)
            supportFragmentManager.commitNow {
                add(R.id.reader_container, NavigatorFactories.fragmentClass(session.format), Bundle(), NavigatorFactories.TAG)
            }
            fragment = supportFragmentManager.findFragmentByTag(NavigatorFactories.TAG)
        }
        val nav = fragment as? VisualNavigator ?: return
        navigator = nav
        if (listenersAttachedTo !== nav) {
            listenersAttachedTo = nav
            attachInput(nav)
            observeLocator(nav, session)
        }
        applySettings(viewModel.readerSettings.value)
    }

    /** Edge taps turn pages (when enabled); a tap in the middle, or any tap while controls show, toggles them. */
    private fun attachInput(nav: VisualNavigator) {
        nav.addInputListener(object : InputListener {
            override fun onTap(event: TapEvent): Boolean {
                val width = nav.publicationView.width.takeIf { it > 0 } ?: return false
                val x = event.point.x / width
                val overflowable = nav as? OverflowableNavigator
                if (!chromeVisible && overflowable != null && viewModel.readerSettings.value.tapEdgesTurnPages) {
                    when {
                        x < EDGE -> { overflowable.goBackward(animated = true); return true }
                        x > 1 - EDGE -> { overflowable.goForward(animated = true); return true }
                    }
                }
                setChrome(!chromeVisible)
                return true
            }
        })
    }

    @OptIn(FlowPreview::class, ExperimentalReadiumApi::class)
    private fun observeLocator(nav: VisualNavigator, session: ReaderSession) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                nav.currentLocator
                    .distinctUntilChanged { a, b -> a.locations == b.locations && a.href == b.href }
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

    private fun applySettings(settings: ReaderSettings) {
        (navigator as? EpubNavigatorFragment)?.submitPreferences(settings.toEpubPreferences())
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
        if (settings.immersive && !chromeVisible) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun goTo(locator: Locator) {
        navigator?.go(locator, animated = false)
    }

    private fun goTo(link: Link) {
        navigator?.go(link, animated = false)
        setChrome(false)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val nav = navigator as? OverflowableNavigator
        if (nav != null && viewModel.readerSettings.value.volumeKeysTurnPages && !chromeVisible) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> return nav.goForward(animated = true).let { true }
                KeyEvent.KEYCODE_VOLUME_UP -> return nav.goBackward(animated = true).let { true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStop() {
        super.onStop()
        viewModel.flush()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) viewModel.closeSession()
    }

    companion object {
        const val EXTRA_ITEM_ID = "itemId"
        private const val EDGE = 0.25f

        fun intent(context: Context, itemId: String): Intent =
            Intent(context, ReaderActivity::class.java).putExtra(EXTRA_ITEM_ID, itemId)
    }
}
