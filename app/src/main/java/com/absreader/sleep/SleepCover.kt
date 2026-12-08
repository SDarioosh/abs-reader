package com.absreader.sleep

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.DisplayMetrics
import android.view.Display
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.absreader.data.prefs.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Puts the cover of the book being read on the device's sleep screen, the way a Kindle does.
 *
 * Netronix-made e-readers (MobiScribe and others) show the images in the shared `Sleep` folder
 * when they sleep, taking turns if there are several, and fit each one to the screen. The app
 * can't write there without access, so the user grants it once by picking that folder; then
 * every book opened replaces the one image the app keeps there.
 */
@Singleton
class SleepCover @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
) {
    private val lock = Mutex()

    /** Whether this device draws its sleep screen from the Sleep folder. */
    val isSupported: Boolean by lazy {
        runCatching { Settings.System.getString(context.contentResolver, "sleep_screen_mode") != null }.getOrDefault(false)
    }

    /** A picker intent that opens on the Sleep folder, for granting access. */
    fun pickFolderIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(AUTHORITY, SLEEP_DOC_ID))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)

    /**
     * Turns the sleep cover on with the folder the user picked. Returns an error to show, or null
     * on success; any other folder is refused, since the device only reads the Sleep folder.
     */
    suspend fun enable(tree: Uri): String? {
        if (tree.authority != AUTHORITY || DocumentsContract.getTreeDocumentId(tree) != SLEEP_DOC_ID) {
            return "Pick the folder named Sleep in the device's main storage."
        }
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(tree, flags) }
            .onFailure { return "Couldn't get access to the Sleep folder." }
        settings.setSleepCoverFolder(tree.toString())
        return null
    }

    /** Turns the sleep cover off: removes the app's image and gives the folder access back. */
    suspend fun disable() = lock.withLock {
        val tree = folder() ?: return@withLock
        withContext(Dispatchers.IO) {
            runCatching { findFile(context.contentResolver, tree)?.let { DocumentsContract.deleteDocument(context.contentResolver, it) } }
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        settings.setSleepCoverFolder(null)
    }

    /**
     * Makes the sleep screen show [itemId]'s cover, if the user turned this on. Uses the server's
     * cover ([coverUrl], cached for offline use), else [fallback] (the cover in the book file),
     * else a page with the [title] and [author]. Never throws.
     */
    suspend fun show(itemId: String, title: String, author: String?, coverUrl: String, fallback: suspend () -> Bitmap?) {
        try {
            lock.withLock {
                val tree = folder() ?: return
                val (width, height) = screenSize()
                val cover = loadCover(coverUrl, width, height) ?: runCatching { fallback() }.getOrNull()
                val page = compose(width, height, cover, title, author)
                withContext(Dispatchers.IO) { write(tree, page) }
                page.recycle()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Couldn't update the sleep cover for $itemId", e)
        }
    }

    private suspend fun folder(): Uri? {
        val uri = settings.sleepCoverFolder.first()?.let(Uri::parse) ?: return null
        val granted = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        return uri.takeIf { granted }
    }

    /** The screen's size in portrait; the device rotates the image itself in landscape. */
    private fun screenSize(): Pair<Int, Int> {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics().also {
            @Suppress("DEPRECATION")
            display.getRealMetrics(it)
        }
        val short = minOf(metrics.widthPixels, metrics.heightPixels)
        val long = maxOf(metrics.widthPixels, metrics.heightPixels)
        return short to long
    }

    private suspend fun loadCover(url: String, width: Int, height: Int): Bitmap? = runCatching {
        SingletonImageLoader.get(context).execute(
            ImageRequest.Builder(context).data(url).size(width, height).allowHardware(false).build(),
        ).image?.toBitmap()
    }.getOrNull()

    /** A white page the size of the screen with the cover as large as fits, centered. */
    private fun compose(width: Int, height: Int, cover: Bitmap?, title: String, author: String?): Bitmap {
        val page = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(page)
        canvas.drawColor(Color.WHITE)
        if (cover != null && cover.width > 0 && cover.height > 0) {
            val scale = minOf(width.toFloat() / cover.width, height.toFloat() / cover.height)
            val w = cover.width * scale
            val h = cover.height * scale
            val dest = RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
            canvas.drawBitmap(cover, Rect(0, 0, cover.width, cover.height), dest, Paint(Paint.FILTER_BITMAP_FLAG))
        } else {
            drawTitlePage(canvas, width, height, title, author)
        }
        return page
    }

    private fun drawTitlePage(canvas: Canvas, width: Int, height: Int, title: String, author: String?) {
        val margin = width / 10
        val textWidth = width - 2 * margin
        fun layout(text: String, size: Float, bold: Boolean): StaticLayout {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = size
                isFakeBoldText = bold
            }
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, textWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(6)
                .build()
        }
        val titleLayout = layout(title, width / 13f, bold = true)
        val authorLayout = author?.takeIf { it.isNotBlank() }?.let { layout(it, width / 22f, bold = false) }
        val gap = width / 20f
        val total = titleLayout.height + (authorLayout?.let { gap + it.height } ?: 0f)
        var y = (height - total) / 2
        canvas.save()
        canvas.translate(margin.toFloat(), y)
        titleLayout.draw(canvas)
        canvas.restore()
        if (authorLayout != null) {
            y += titleLayout.height + gap
            canvas.save()
            canvas.translate(margin.toFloat(), y)
            authorLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun write(tree: Uri, page: Bitmap) {
        val resolver = context.contentResolver
        val file = findFile(resolver, tree)
            ?: DocumentsContract.createDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, SLEEP_DOC_ID), "image/jpeg", FILE_NAME)
            ?: error("Couldn't create $FILE_NAME")
        resolver.openOutputStream(file, "wt").use { out ->
            checkNotNull(out) { "Couldn't write $FILE_NAME" }
            check(page.compress(Bitmap.CompressFormat.JPEG, 95, out)) { "Couldn't encode the sleep cover" }
        }
    }

    /** The app's image in the Sleep folder, if it's there. */
    private fun findFile(resolver: ContentResolver, tree: Uri): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, SLEEP_DOC_ID)
        resolver.query(
            children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == FILE_NAME) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
            }
        }
        return null
    }

    private companion object {
        const val TAG = "SleepCover"
        const val AUTHORITY = "com.android.externalstorage.documents"
        const val SLEEP_DOC_ID = "primary:Sleep"
        /** The device only shows names ending in a lowercase .jpg or .png. */
        const val FILE_NAME = "abs-reader-cover.jpg"
    }
}
