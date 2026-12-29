package com.absreader.audio.car

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.absreader.BuildConfig
import com.absreader.audio.AbsBearerInterceptor
import com.absreader.data.AccountRepository
import com.absreader.data.db.AudioDownloadDao
import com.absreader.download.AudioDownloads
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Book covers for car screens. Covers on the server need the account's token, which a car host
 * can't send, so browse entries point at `content://<app>.covers/cover/<account>/<item>` instead;
 * this fetches the cover with the account's own client (its certificate and headers too), or takes
 * the one saved with a download, and keeps a copy in the cache folder.
 */
@Singleton
class CarCovers @Inject constructor(
    @ApplicationContext private val context: Context,
    private val accounts: AccountRepository,
    private val downloadDao: AudioDownloadDao,
) {
    private val dir: File get() = File(context.cacheDir, "car-covers")

    /** The cover file for [itemId] of [accountId], or null when there is none (or no such account). */
    suspend fun file(accountId: String, itemId: String): File? = withContext(Dispatchers.IO) {
        val account = accounts.account(accountId) ?: return@withContext null
        downloadDao.get(accountId, itemId)?.let { row ->
            File(row.directory, AudioDownloads.COVER_FILE).takeIf { it.isFile }?.let { return@withContext it }
        }
        val cached = File(dir, hash("$accountId|$itemId"))
        if (cached.isFile && System.currentTimeMillis() - cached.lastModified() < FRESH_MS) return@withContext cached
        val client = accounts.client(account)
        val okHttp = accounts.okHttp(account).newBuilder().addInterceptor(AbsBearerInterceptor(client)).build()
        val bytes = runCatching {
            okHttp.newCall(Request.Builder().url(client.coverUrl(itemId, width = COVER_WIDTH)).build()).execute().use { response ->
                if (!response.isSuccessful) null else response.body.bytes().takeIf { it.size in 1..MAX_BYTES }
            }
        }.getOrNull()
        if (bytes == null) return@withContext cached.takeIf { it.isFile }
        dir.mkdirs()
        val tmp = File(dir, cached.name + ".part")
        runCatching {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(cached)) tmp.delete()
        }
        prune()
        cached.takeIf { it.isFile }
    }

    /** Keeps the newest [MAX_FILES] covers. */
    private fun prune() {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") } ?: return
        if (files.size <= MAX_FILES) return
        files.sortedByDescending { it.lastModified() }.drop(MAX_FILES).forEach { it.delete() }
    }

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    companion object {
        val AUTHORITY: String = BuildConfig.APPLICATION_ID + ".covers"

        /** Car screens show covers up to about this wide. */
        private const val COVER_WIDTH = 512
        private const val MAX_BYTES = 4 * 1024 * 1024
        private const val MAX_FILES = 300
        private const val FRESH_MS = 7L * 24 * 60 * 60 * 1000

        fun uri(accountId: String, itemId: String): Uri =
            Uri.Builder().scheme("content").authority(AUTHORITY).appendPath("cover").appendPath(accountId).appendPath(itemId).build()

        /** Lets [packageName] (a car host) read the cover at [uri]; the provider itself isn't open to other apps. */
        fun grant(context: Context, packageName: String, uri: Uri) {
            if (packageName == context.packageName) return
            runCatching { context.grantUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }
}

/**
 * Serves [CarCovers] to car hosts. Not exported: a car host reads a cover only through the
 * permission granted for its URI when the browse entry was sent to it.
 */
class CoverProvider : ContentProvider() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps {
        fun covers(): CarCovers
    }

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Covers are read-only.")
        val segments = uri.pathSegments
        if (segments.size != 3 || segments[0] != "cover") throw FileNotFoundException(uri.toString())
        val context = context ?: throw FileNotFoundException(uri.toString())
        val covers = EntryPointAccessors.fromApplication(context.applicationContext, Deps::class.java).covers()
        // Binder thread: waiting for the network here is what content providers do.
        val file = runBlocking { covers.file(segments[1], segments[2]) } ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = "image/*"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
