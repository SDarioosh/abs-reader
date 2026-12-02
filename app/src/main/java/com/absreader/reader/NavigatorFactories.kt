package com.absreader.reader

import android.content.Context
import android.content.Intent
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentFactory
import com.absreader.data.BookFormat
import com.absreader.data.prefs.ReaderSettings
import com.absreader.data.prefs.ReaderTextAlign
import com.absreader.data.prefs.ReaderTheme
import org.readium.adapter.pdfium.navigator.PdfiumEngineProvider
import org.readium.adapter.pdfium.navigator.PdfiumPreferences
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.image.ImageNavigatorFragment
import org.readium.r2.navigator.pdf.PdfNavigatorFactory
import org.readium.r2.navigator.pdf.PdfNavigatorFragment
import org.readium.r2.navigator.preferences.Color
import org.readium.r2.navigator.preferences.FontFamily
import org.readium.r2.navigator.preferences.TextAlign
import org.readium.r2.navigator.preferences.Theme
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.util.AbsoluteUrl

fun ReaderSettings.toEpubPreferences(): EpubPreferences = EpubPreferences(
    theme = when (theme) {
        ReaderTheme.Light -> Theme.LIGHT
        ReaderTheme.Sepia -> Theme.SEPIA
        ReaderTheme.Dark, ReaderTheme.Black -> Theme.DARK
    },
    backgroundColor = if (theme == ReaderTheme.Black) Color(0xFF000000.toInt()) else null,
    textColor = if (theme == ReaderTheme.Black) Color(0xFFCFCFCF.toInt()) else null,
    fontFamily = fontFamily?.let { FontFamily(it) },
    fontSize = fontSize,
    lineHeight = lineHeight.takeUnless { publisherStyles },
    pageMargins = pageMargins,
    textAlign = when (textAlign) {
        ReaderTextAlign.Publisher -> null
        ReaderTextAlign.Start -> TextAlign.START
        ReaderTextAlign.Justify -> TextAlign.JUSTIFY
    }.takeUnless { publisherStyles },
    hyphens = hyphens.takeUnless { publisherStyles },
    scroll = scroll,
    publisherStyles = publisherStyles,
)

/** Background color of the reader chrome so the overlay matches the page. */
fun ReaderTheme.pageColor(): Long = when (this) {
    ReaderTheme.Light -> 0xFFFFFFFF
    ReaderTheme.Sepia -> 0xFFFAF4E8
    ReaderTheme.Dark -> 0xFF121212
    ReaderTheme.Black -> 0xFF000000
}

object NavigatorFactories {
    const val TAG = "navigator"

    @OptIn(ExperimentalReadiumApi::class)
    fun fragmentFactory(
        context: Context,
        session: ReaderSession,
        settings: ReaderSettings,
        selectionCallback: android.view.ActionMode.Callback? = null,
        initialLocator: Locator? = session.lastLocator,
    ): FragmentFactory {
        val appContext = context.applicationContext
        return when (session.format) {
            BookFormat.Epub -> EpubNavigatorFactory(session.publication).createFragmentFactory(
                initialLocator = initialLocator,
                initialPreferences = settings.toEpubPreferences(),
                configuration = EpubNavigatorFragment.Configuration(
                    readiumCssRsProperties = settings.pageLayout.toRsProperties(),
                ).apply {
                    selectionActionModeCallback = selectionCallback
                },
                listener = object : EpubNavigatorFragment.Listener {
                    override fun onExternalLinkActivated(url: AbsoluteUrl) {
                        runCatching {
                            appContext.startActivity(
                                Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url.toString()))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }
                },
            )
            BookFormat.Pdf -> PdfNavigatorFactory(session.publication, PdfiumEngineProvider())
                .createFragmentFactory(initialLocator = initialLocator, initialPreferences = PdfiumPreferences())
            BookFormat.Cbz -> ImageNavigatorFragment.createFactory(session.publication, initialLocator)
        }
    }

    fun fragmentClass(format: BookFormat): Class<out Fragment> = when (format) {
        BookFormat.Epub -> EpubNavigatorFragment::class.java
        BookFormat.Pdf -> PdfNavigatorFragment::class.java
        BookFormat.Cbz -> ImageNavigatorFragment::class.java
    }
}
