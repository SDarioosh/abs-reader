package com.absreader.widget

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.absreader.MainActivity
import com.absreader.data.AccountRepository
import com.absreader.data.db.BookDao
import com.absreader.reader.ReaderActivity
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first

private data class WidgetBook(val itemId: String, val title: String, val author: String?, val progress: Float, val cover: Bitmap?, val downloaded: Boolean)

/** Home-screen shortcut back into the book (or books) you're reading. */
class ContinueReadingWidget : GlanceAppWidget() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps {
        fun accounts(): AccountRepository
        fun books(): BookDao
    }

    override val sizeMode = SizeMode.Responsive(setOf(SMALL, WIDE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, Deps::class.java)
        val account = deps.accounts().awaitActiveAccount()
        val books = account?.let { a ->
            val client = deps.accounts().client(a)
            deps.books().observeContinueReading(a.id, limit = 3).first().map {
                WidgetBook(it.itemId, it.title, it.author, (it.progress ?: 0.0).toFloat(), loadCover(context, client.coverUrl(it.itemId, 300)), it.filePath != null)
            }
        }.orEmpty()
        provideContent { GlanceTheme { Content(books, signedIn = account != null) } }
    }

    private suspend fun loadCover(context: Context, url: String): Bitmap? = runCatching {
        val result = SingletonImageLoader.get(context).execute(
            ImageRequest.Builder(context).data(url).size(240, 360).allowHardware(false).build(),
        )
        result.image?.toBitmap()
    }.getOrNull()

    @Composable
    private fun Content(books: List<WidgetBook>, signedIn: Boolean) {
        val root = GlanceModifier.fillMaxSize().background(GlanceTheme.colors.widgetBackground).cornerRadius(16.dp).padding(10.dp)
        if (books.isEmpty()) {
            val context = androidx.glance.LocalContext.current
            Box(root.clickable(actionStartActivity(android.content.Intent(context, MainActivity::class.java))), contentAlignment = Alignment.Center) {
                Text(
                    if (signedIn) "Start a book in ABS Reader and it'll show up here." else "Sign in to ABS Reader.",
                    style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 13.sp),
                )
            }
            return
        }
        val wide = LocalSize.current.width >= WIDE.width
        if (!wide) {
            Box(root) { BookCell(books.first(), GlanceModifier.fillMaxSize()) }
        } else {
            Column(root) {
                Text("Continue reading", style = TextStyle(color = GlanceTheme.colors.onSurface, fontWeight = FontWeight.Medium, fontSize = 13.sp))
                Spacer(GlanceModifier.height(6.dp))
                Row(GlanceModifier.fillMaxWidth()) {
                    books.forEachIndexed { i, book ->
                        if (i > 0) Spacer(GlanceModifier.width(8.dp))
                        BookCell(book, GlanceModifier.defaultWeight())
                    }
                }
            }
        }
    }

    @Composable
    private fun BookCell(book: WidgetBook, modifier: GlanceModifier) {
        val percent = (book.progress * 100).toInt()
        val context = androidx.glance.LocalContext.current
        // A book read on another device may not be downloaded here: the reader could only show an
        // error, so open the app instead.
        val target = if (book.downloaded) ReaderActivity.intent(context, book.itemId) else android.content.Intent(context, MainActivity::class.java)
        Column(
            modifier
                .clickable(actionStartActivity(target))
                .semantics { contentDescription = "Continue ${book.title}, $percent percent read" },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (book.cover != null) {
                Image(
                    ImageProvider(book.cover),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = GlanceModifier.defaultWeight().fillMaxWidth().cornerRadius(6.dp),
                )
            } else {
                Box(
                    GlanceModifier.defaultWeight().fillMaxWidth().background(GlanceTheme.colors.secondaryContainer).cornerRadius(6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(book.title, maxLines = 3, style = TextStyle(color = GlanceTheme.colors.onSecondaryContainer, fontSize = 12.sp))
                }
            }
            Spacer(GlanceModifier.height(4.dp))
            LinearProgressIndicator(
                progress = book.progress,
                modifier = GlanceModifier.fillMaxWidth().height(3.dp),
                color = GlanceTheme.colors.primary,
                backgroundColor = GlanceTheme.colors.surfaceVariant,
            )
            Text("$percent%", style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 11.sp))
        }
    }

    companion object {
        private val SMALL = DpSize(110.dp, 150.dp)
        private val WIDE = DpSize(250.dp, 150.dp)

        /** Refreshes every placed widget, e.g. after reading or a sync. */
        suspend fun refresh(context: Context) {
            runCatching { ContinueReadingWidget().updateAll(context) }
        }
    }
}

class ContinueReadingWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = ContinueReadingWidget()
}

