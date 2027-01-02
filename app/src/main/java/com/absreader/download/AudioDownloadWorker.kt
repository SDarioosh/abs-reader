package com.absreader.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.absreader.audio.AbsBearerInterceptor
import com.absreader.data.AccountRepository
import com.absreader.data.BookRepository
import com.absreader.data.db.AccountDao
import com.absreader.data.db.AudioDownloadDao
import com.absreader.data.db.AudioDownloadEntity
import com.absreader.data.db.AudioFileEntity
import com.absreader.net.withOwnConnections
import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsException
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Downloads one audiobook's audio files, one after another, with `GET /api/items/:id/file/:ino/download`
 * (which the server allows only to users with download permission). Each file is written to a
 * `.part` file and renamed when complete, so a stopped download resumes where it was with an HTTP
 * range request, and finished files are never downloaded again.
 */
@HiltWorker
class AudioDownloadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val accountDao: AccountDao,
    private val accounts: AccountRepository,
    private val books: BookRepository,
    private val dao: AudioDownloadDao,
    private val downloads: AudioDownloads,
    private val json: Json,
    private val trackers: com.absreader.trackers.TrackerRepository,
) : CoroutineWorker(context, params) {

    /** A failure that trying again won't fix. */
    private class Permanent(message: String) : Exception(message)

    /** Whether this attempt saved anything that the next one can build on. */
    private var progressed = false
    private val stalls = context.getSharedPreferences("audio_download_stalls", Context.MODE_PRIVATE)

    private var foregroundAllowed = true
    private var lastNotifiedPercent = Int.MIN_VALUE

    override suspend fun doWork(): Result {
        val accountId = inputData.getString(KEY_ACCOUNT) ?: return Result.failure()
        val itemId = inputData.getString(KEY_ITEM) ?: return Result.failure()
        val account = accountDao.get(accountId) ?: return Result.failure(error("Account was removed."))
        val client = accounts.client(account)
        return try {
            val (download, files) = plan(accountId, itemId, client)
            notifyProgress(download.title, -1)
            val okHttp = accounts.okHttp(account).newBuilder().addInterceptor(AbsBearerInterceptor(client)).build().withOwnConnections()
            val dir = File(download.directory)
            withContext(Dispatchers.IO) {
                if (!dir.isDirectory && !dir.mkdirs()) throw AbsException.Storage(IOException("Couldn't create the download folder."))
            }
            checkSpace(dir, files)
            saveCover(okHttp, client.coverUrl(itemId, 800), File(dir, AudioDownloads.COVER_FILE))

            var doneBytes = 0L
            var filesDone = 0
            var lastPercent = Int.MIN_VALUE
            for ((n, file) in files.withIndex()) {
                val dest = File(dir, file.fileName)
                if (file.done && dest.isFile) {
                    doneBytes += file.size.takeIf { it > 0 } ?: dest.length()
                    filesDone++
                    continue
                }
                val url = "${client.baseUrl}/api/items/$itemId/file/${file.ino}/download"
                fetch(okHttp, url, dest, file.size) { read, fileTotal ->
                    val fraction = if (fileTotal > 0) read.toDouble() / fileTotal else 0.0
                    val percent = AudioDownloadRules.percent(doneBytes + read, download.totalBytes, filesDone, files.size, fraction)
                    if (percent != lastPercent) {
                        lastPercent = percent
                        setProgressAsync(workDataOf(KEY_PERCENT to percent, KEY_FILE to n + 1, KEY_FILES to files.size))
                        notifyProgressAsync(download.title, percent)
                    }
                }
                dao.setFileDone(accountId, itemId, file.ino, true)
                doneBytes += file.size.takeIf { it > 0 } ?: dest.length()
                filesDone++
            }

            // Signed out while downloading: don't leave files nobody can see or delete.
            if (accountDao.get(accountId) == null) {
                withContext(Dispatchers.IO) { dir.deleteRecursively() }
                dao.delete(accountId, itemId)
                return Result.failure(error("Account was removed."))
            }
            dao.setCompleted(accountId, itemId, System.currentTimeMillis())
            // Best effort: link the book on connected trackers while we're online anyway.
            runCatching { trackers.autoMatch(accountId, itemId) }
            clearStalls()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Permanent) {
            Result.failure(error(e.message))
        } catch (e: AbsException.Network) {
            retryOrFail(e.message)
        } catch (e: AbsException.Http) {
            if (e.status >= 500) retryOrFail(e.message) else Result.failure(error(e.message))
        } catch (e: AbsException) {
            Result.failure(error(e.message))
        } catch (e: IOException) {
            Result.failure(error(e.message))
        }
    }

    /**
     * Tries again until several attempts in a row saved nothing. WorkManager's own count also goes up
     * each time Wi-Fi drops, so a long book would run out of attempts while it's getting there.
     */
    private fun retryOrFail(message: String?): Result {
        val key = "${currentAccount()}|${currentItem()}"
        // A download started anew doesn't carry over the count of one that was cancelled.
        val before = if (runAttemptCount == 0) 0 else stalls.getInt(key, 0)
        val count = if (progressed) 0 else before + 1
        if (count >= AudioDownloadRules.MAX_STALLS) {
            clearStalls()
            return Result.failure(error(message))
        }
        stalls.edit().putInt(key, count).apply()
        return Result.retry()
    }

    private fun clearStalls() = stalls.edit().remove("${currentAccount()}|${currentItem()}").apply()

    /** The saved file list, or a new one from the server for a download that hasn't been read yet. */
    private suspend fun plan(accountId: String, itemId: String, client: AbsClient): Pair<AudioDownloadEntity, List<AudioFileEntity>> {
        val saved = dao.get(accountId, itemId)
        val savedFiles = dao.files(accountId, itemId)
        if (saved != null && savedFiles.isNotEmpty()) return saved to savedFiles

        val item = client.item(itemId)
        books.cache(accountId, item)
        val files = AudioDownloadRules.files(accountId, item)
        if (files.isEmpty()) throw Permanent("This item has no audio files that can be downloaded.")
        val download = AudioDownloadEntity(
            accountId = accountId,
            itemId = itemId,
            title = item.media.metadata.title ?: saved?.title ?: "Untitled",
            author = item.media.metadata.displayAuthor ?: saved?.author,
            duration = AudioDownloadRules.duration(item, files),
            chaptersJson = json.encodeToString(AudioDownloadRules.chapters(item)),
            directory = saved?.directory ?: downloads.directory(accountId, itemId).absolutePath,
            totalBytes = files.sumOf { it.size },
            createdAt = saved?.createdAt ?: System.currentTimeMillis(),
            completedAt = null,
        )
        dao.replace(download, files)
        return download to files
    }

    private suspend fun checkSpace(dir: File, files: List<AudioFileEntity>) = withContext(Dispatchers.IO) {
        val remaining = files.filter { !(it.done && File(dir, it.fileName).isFile) }
            .sumOf { (it.size - File(dir, it.fileName + PART).length()).coerceAtLeast(0) }
        val free = dir.usableSpace
        if (remaining > 0 && free in 0 until remaining + SPACE_MARGIN) {
            throw AbsException.Storage(null)
        }
    }

    /**
     * Downloads [url] to [dest], resuming a `.part` file left by an earlier attempt. [onProgress]
     * gets the bytes of this file on the device and its full size (or -1).
     */
    private suspend fun fetch(
        okHttp: OkHttpClient,
        url: String,
        dest: File,
        expectedSize: Long,
        onProgress: (read: Long, total: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val part = File(dest.parentFile, dest.name + PART)
        val have = part.length()
        if (expectedSize > 0 && have == expectedSize) {
            // Complete already; only the rename was left.
            if (!part.renameTo(dest)) throw AbsException.Storage(IOException("Couldn't save the downloaded file."))
            return@withContext
        }
        val request = Request.Builder().url(url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
        val call = okHttp.newCall(request)
        // Cancelling the work (Pause, Cancel, the network rule no longer met) also ends a read
        // stuck waiting on the network, which would otherwise keep writing this file next to the
        // download that replaces it.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            val response = try {
                call.execute()
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw AbsException.Network(e)
            }
            response.use {
                when {
                    response.code == 403 -> throw Permanent("Your account isn't allowed to download from this server.")
                    response.code == 404 -> filesChanged(dest, "The server no longer has this file. Download the book again.")
                    response.code == 416 -> {
                        // The range is past the end: start this file over next time.
                        part.delete()
                        throw AbsException.Network(IOException(), "The download has to start over.")
                    }
                    response.code == 401 -> throw AbsException.Unauthorized()
                    !response.isSuccessful -> throw AbsException.Http(response.code, response.message)
                }
                val append = response.code == 206 && have > 0
                val bodyLength = response.body.contentLength()
                // Replaced on the server with another size (e.g. its metadata rewritten): what was
                // saved, and the sizes planned, belong to the old file.
                val serverSize = AudioDownloadRules.responseSize(response.code, response.header("Content-Range"), bodyLength)
                if (AudioDownloadRules.sizeChanged(expectedSize, serverSize)) {
                    filesChanged(dest, "The audiobook's files changed on the server. Download it again.")
                }
                val total = when {
                    expectedSize > 0 -> expectedSize
                    bodyLength >= 0 -> bodyLength + (if (append) have else 0L)
                    else -> -1L
                }
                var written = if (append) have else 0L
                val input = response.body.byteStream()
                val out = try {
                    FileOutputStream(part, append)
                } catch (e: IOException) {
                    throw AbsException.Storage(e)
                }
                out.use {
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = try {
                            input.read(buffer)
                        } catch (e: IOException) {
                            currentCoroutineContext().ensureActive()
                            throw AbsException.Network(e)
                        }
                        if (n == -1) break
                        try {
                            out.write(buffer, 0, n)
                        } catch (e: IOException) {
                            throw AbsException.Storage(e)
                        }
                        written += n
                        progressed = true
                        onProgress(written, total)
                    }
                }
                if (expectedSize > 0 && written > expectedSize) {
                    // Longer than the file: written twice over. Start it again.
                    part.delete()
                    progressed = false
                    throw AbsException.Network(IOException(), "The download has to start over.")
                }
                if (expectedSize > 0 && written < expectedSize) {
                    throw AbsException.Network(IOException(), "The connection closed before the file finished.")
                }
            }
        } finally {
            watcher.cancel()
        }
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) throw AbsException.Storage(IOException("Couldn't save the downloaded file."))
    }

    /**
     * The server's files changed: plan again from the item on the next try, and drop partial
     * files, which may belong to files that are gone.
     */
    private suspend fun filesChanged(dest: File, message: String): Nothing {
        dao.deleteFiles(currentAccount(), currentItem())
        dest.parentFile?.listFiles()?.filter { it.name.endsWith(PART) }?.forEach { it.delete() }
        throw Permanent(message)
    }

    private fun currentAccount(): String = inputData.getString(KEY_ACCOUNT).orEmpty()
    private fun currentItem(): String = inputData.getString(KEY_ITEM).orEmpty()

    /** The cover, for the notification and lock screen when playing offline. Best effort. */
    private suspend fun saveCover(okHttp: OkHttpClient, url: String, dest: File) = withContext(Dispatchers.IO) {
        if (dest.isFile) return@withContext
        runCatching {
            okHttp.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return@use
                val bytes = response.body.bytes()
                if (bytes.size in 1..MAX_COVER_BYTES) dest.writeBytes(bytes)
            }
        }
    }

    /** Runs as a foreground service while downloading, so a long book isn't stopped after ten minutes. */
    private suspend fun notifyProgress(title: String, percent: Int) {
        if (!foregroundAllowed) return
        lastNotifiedPercent = percent
        try {
            setForeground(foregroundInfo(title, percent))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Not allowed from the background on newer Android: download without the notification.
            foregroundAllowed = false
        }
    }

    private fun notifyProgressAsync(title: String, percent: Int) {
        if (!foregroundAllowed || percent == lastNotifiedPercent) return
        lastNotifiedPercent = percent
        runCatching { setForegroundAsync(foregroundInfo(title, percent)) }
    }

    private fun foregroundInfo(title: String, percent: Int): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(if (percent >= 0) "Downloading · $percent%" else "Downloading")
            .setProgress(100, percent.coerceIn(0, 100), percent < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(0, "Pause", WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
            .build()
        val notificationId = NOTIFICATION_BASE + (inputData.getString(KEY_ITEM)?.hashCode() ?: 0) % 10_000
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    private fun error(message: String?) = workDataOf(KEY_ERROR to (message ?: "Download failed."))

    companion object {
        const val KEY_ACCOUNT = "account"
        const val KEY_ITEM = "item"
        const val KEY_PERCENT = "percent"
        const val KEY_FILE = "file"
        const val KEY_FILES = "files"
        const val KEY_ERROR = "error"

        private const val PART = ".part"
        private const val BUFFER = 64 * 1024
        private const val SPACE_MARGIN = 50L * 1024 * 1024
        private const val MAX_COVER_BYTES = 4 * 1024 * 1024
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_BASE = 40_000
    }
}
