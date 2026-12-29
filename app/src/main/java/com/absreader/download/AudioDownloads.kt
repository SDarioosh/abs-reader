package com.absreader.download

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.absreader.audio.ChapterSpan
import com.absreader.data.db.AudioDownloadDao
import com.absreader.data.db.AudioDownloadEntity
import com.absreader.data.db.AudioFileEntity
import com.absreader.data.prefs.SettingsRepository
import com.absreader.sync.abs.AbsAudioTrack
import com.absreader.sync.abs.AbsLibraryItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Where an audiobook download stands, for the book page and the Downloads screen. */
sealed interface AudioDownloadState {
    data object None : AudioDownloadState
    /** Waiting to start; [wifiOnly] when it waits for an unmetered network. */
    data class Queued(val wifiOnly: Boolean) : AudioDownloadState
    /** [percent] over all files, -1 before the first bytes arrive; [file] counts from 1. */
    data class Running(val percent: Int, val file: Int, val files: Int) : AudioDownloadState
    data class Failed(val message: String) : AudioDownloadState
    data class Downloaded(val bytes: Long) : AudioDownloadState

    val inProgress: Boolean get() = this is Queued || this is Running
}

/** The bits of a WorkManager record that matter here, so the mapping can be tested without it. */
data class AudioWork(
    val phase: Phase,
    val percent: Int = -1,
    val file: Int = 0,
    val files: Int = 0,
    val error: String? = null,
    val wifiOnly: Boolean = false,
) {
    enum class Phase { Queued, Running, Failed, Ended }
}

/** A chapter as stored with a download. */
@Serializable
data class StoredChapter(val start: Double, val end: Double, val title: String = "")

/** A downloaded audiobook the player can play with no server. */
data class LocalAudiobook(
    val title: String,
    val author: String?,
    val duration: Double,
    val chapters: List<ChapterSpan>,
    val tracks: List<LocalTrack>,
    /** The cover saved with the download, if any. */
    val cover: File?,
)

data class LocalTrack(val file: File, val startOffset: Double, val duration: Double)

/** A download for the Downloads screen. */
data class AudioDownloadRow(val download: AudioDownloadEntity, val state: AudioDownloadState)

/** Pure rules for audiobook downloads, kept apart from Android for tests. */
internal object AudioDownloadRules {
    /** What the screens show, from the saved download (if any) and its latest work record (if any). */
    fun resolve(row: AudioDownloadEntity?, work: AudioWork?): AudioDownloadState = when {
        row?.completedAt != null -> AudioDownloadState.Downloaded(row.totalBytes)
        work?.phase == AudioWork.Phase.Running -> AudioDownloadState.Running(work.percent, work.file, work.files)
        work?.phase == AudioWork.Phase.Queued -> AudioDownloadState.Queued(work.wifiOnly)
        // Cancelled or deleted after it failed: WorkManager keeps the failed record for a while.
        row == null -> AudioDownloadState.None
        work?.phase == AudioWork.Phase.Failed -> AudioDownloadState.Failed(work.error ?: "Download failed.")
        // Files are kept, so downloading again picks up where it stopped.
        else -> AudioDownloadState.Failed("The download stopped before it finished.")
    }

    /**
     * Whether a changed Wi-Fi setting needs this work queued again: always when it's still waiting,
     * and when it's running over any network and may now only use Wi-Fi.
     */
    fun requeue(phase: AudioWork.Phase, wasWifiOnly: Boolean, wifiOnly: Boolean): Boolean = when (phase) {
        AudioWork.Phase.Queued -> true
        AudioWork.Phase.Running -> wifiOnly && !wasWifiOnly
        AudioWork.Phase.Failed, AudioWork.Phase.Ended -> false
    }

    /** Attempts in a row that saved nothing before a download gives up. */
    const val MAX_STALLS = 5

    /**
     * Percent over the whole book. By bytes when the server gave the sizes, otherwise by files,
     * counting [currentFraction] of the file being downloaded. -1 when there's nothing to go by.
     */
    fun percent(doneBytes: Long, totalBytes: Long, filesDone: Int, fileCount: Int, currentFraction: Double): Int = when {
        totalBytes > 0 -> (doneBytes.coerceAtLeast(0) * 100 / totalBytes).toInt().coerceIn(0, 100)
        fileCount > 0 -> ((filesDone + currentFraction.coerceIn(0.0, 1.0)) * 100 / fileCount).toInt().coerceIn(0, 100)
        else -> -1
    }

    /**
     * The item's audio files in playing order, as rows to save. Offsets are summed from the
     * durations in that order, as the server does for its track list. Tracks without a file id
     * (a transcoded stream) can't be downloaded and are left out.
     */
    fun files(accountId: String, item: AbsLibraryItem): List<AudioFileEntity> {
        var offset = 0.0
        return item.media.tracks
            .mapNotNull { track -> ino(track)?.let { track to it } }
            .sortedWith(compareBy<Pair<AbsAudioTrack, String>> { it.first.index }.thenBy { it.first.startOffset })
            .mapIndexed { position, (track, ino) ->
                AudioFileEntity(
                    accountId = accountId,
                    itemId = item.id,
                    ino = ino,
                    position = position,
                    startOffset = offset,
                    duration = track.duration,
                    mimeType = track.mimeType,
                    size = track.metadata?.size ?: 0L,
                    fileName = fileName(position, track),
                    done = false,
                ).also { offset += track.duration }
            }
    }

    /**
     * The track's file id. Servers before 2.17 don't send it with the track, only in its URL
     * (`/api/items/:id/file/:ino`); a transcoded stream (`/hls/…`) has none.
     */
    fun ino(track: AbsAudioTrack): String? =
        track.ino?.takeIf { it.isNotBlank() }
            ?: Regex("^/api/items/[^/]+/file/([^/?#]+)$").find(track.contentUrl.substringBefore('?'))?.groupValues?.get(1)

    /** `003.mp3`: numbered so names never clash, with the extension the player recognizes. */
    fun fileName(position: Int, track: AbsAudioTrack): String =
        "%03d.%s".format(position + 1, extension(track.metadata?.ext, track.mimeType))

    fun extension(ext: String?, mimeType: String?): String {
        val clean = ext?.trim()?.removePrefix(".")?.lowercase()?.takeIf { it.matches(Regex("[a-z0-9]{1,5}")) }
        if (clean != null) return clean
        return when (mimeType?.lowercase()) {
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/mp4", "audio/x-m4b", "audio/m4b" -> "m4b"
            "audio/x-m4a", "audio/m4a" -> "m4a"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/ogg", "audio/opus" -> "ogg"
            "audio/aac" -> "aac"
            "audio/webm" -> "webm"
            "audio/wav", "audio/x-wav" -> "wav"
            else -> "audio"
        }
    }

    fun chapters(item: AbsLibraryItem): List<StoredChapter> =
        item.media.chapters.filter { it.end > it.start }.sortedBy { it.start }.map { StoredChapter(it.start, it.end, it.title) }

    /** The server's length, or the end of the last file. */
    fun duration(item: AbsLibraryItem, files: List<AudioFileEntity>): Double =
        item.media.duration?.takeIf { it > 0 } ?: files.lastOrNull()?.let { it.startOffset + it.duration } ?: 0.0

    /**
     * The whole file's size as a download response states it: a range answer (206) in its
     * `Content-Range` (`bytes 100-999/1000`), a full answer in its length. -1 when it doesn't say.
     */
    fun responseSize(code: Int, contentRange: String?, contentLength: Long): Long =
        if (code == 206) {
            contentRange?.substringAfterLast('/', "")?.trim()?.toLongOrNull() ?: -1L
        } else {
            contentLength.takeIf { it >= 0 } ?: -1L
        }

    /** Whether the server's file is no longer the size the download was planned with. */
    fun sizeChanged(expected: Long, actual: Long): Boolean = expected > 0 && actual >= 0 && actual != expected

    /** Characters an item id may keep in a folder name. */
    fun folderName(itemId: String): String = itemId.replace(Regex("[^A-Za-z0-9_-]"), "_")
}

/**
 * Audiobook downloads: one [AudioDownloadWorker] per book, which saves its audio files under the
 * app's own storage (`files/audiobooks/<account>/<item>/`) and keeps the track list and chapters
 * in Room so the book plays with no network. Ebook downloads are separate ([Downloads]): an item
 * with both can have either, or both, on the device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class AudioDownloads @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: AudioDownloadDao,
    private val settings: SettingsRepository,
    private val json: Json,
) {
    private val workManager get() = WorkManager.getInstance(context)

    fun directory(accountId: String, itemId: String): File =
        File(File(context.filesDir, "audiobooks/${hash(accountId)}"), AudioDownloadRules.folderName(itemId))

    /**
     * Starts (or resumes) downloading. [title] and [author] show on the Downloads screen until the
     * worker has read the item from the server. Waits for Wi-Fi when the setting says so.
     */
    suspend fun enqueue(accountId: String, itemId: String, title: String, author: String?) {
        if (dao.get(accountId, itemId)?.completedAt != null) return
        val wifiOnly = settings.audioDownloadWifiOnly.first()
        workManager.enqueueUniqueWork(name(accountId, itemId), ExistingWorkPolicy.KEEP, request(accountId, itemId, wifiOnly))
        dao.insertIfMissing(
            AudioDownloadEntity(
                accountId = accountId,
                itemId = itemId,
                title = title,
                author = author,
                duration = 0.0,
                chaptersJson = "[]",
                directory = directory(accountId, itemId).absolutePath,
                totalBytes = 0,
                createdAt = System.currentTimeMillis(),
            )
        )
    }

    /**
     * After the Wi-Fi setting changes: downloads still waiting to start are queued again under the
     * new rule, and so are running ones when only Wi-Fi is allowed from now on. What was already
     * saved is kept either way.
     */
    suspend fun applyWifiOnly(wifiOnly: Boolean) {
        for (row in dao.incomplete()) {
            val name = name(row.accountId, row.itemId)
            val latest = workFlow(row.accountId, row.itemId).first() ?: continue
            if (!AudioDownloadRules.requeue(latest.phase, latest.wifiOnly, wifiOnly)) continue
            workManager.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request(row.accountId, row.itemId, wifiOnly))
        }
    }

    /** Stops a download that hasn't finished and removes what it saved. */
    suspend fun cancel(accountId: String, itemId: String) {
        workManager.cancelUniqueWork(name(accountId, itemId))
        if (dao.get(accountId, itemId)?.completedAt == null) removeFiles(accountId, itemId)
    }

    /** Removes the download, finished or not. */
    suspend fun delete(accountId: String, itemId: String) {
        workManager.cancelUniqueWork(name(accountId, itemId))
        removeFiles(accountId, itemId)
    }

    /** Stops every audiobook download of an account (signing out); its files go with the account. */
    fun cancelAll(accountId: String) {
        workManager.cancelAllWorkByTag(accountTag(accountId))
    }

    fun observe(accountId: String, itemId: String): Flow<AudioDownloadState> =
        combine(dao.observe(accountId, itemId), workFlow(accountId, itemId)) { row, work -> AudioDownloadRules.resolve(row, work) }

    /** Every audiobook download of the account, with its state, by title. */
    fun observeAll(accountId: String): Flow<List<AudioDownloadRow>> = dao.observeAll(accountId).flatMapLatest { rows ->
        if (rows.isEmpty()) {
            flowOf(emptyList())
        } else {
            combine(rows.map { row -> workFlow(row.accountId, row.itemId).map { AudioDownloadRow(row, AudioDownloadRules.resolve(row, it)) } }) {
                it.toList()
            }
        }
    }

    /**
     * The downloaded book, when every file is on the device. A download whose files were removed
     * outside the app is marked unfinished, so the book page offers to download it again.
     */
    suspend fun playable(accountId: String, itemId: String): LocalAudiobook? {
        val row = dao.get(accountId, itemId)?.takeIf { it.completedAt != null } ?: return null
        val files = dao.files(accountId, itemId)
        if (files.isEmpty()) return null
        val dir = File(row.directory)
        val cover = File(dir, COVER_FILE)
        val (missing, hasCover) = withContext(Dispatchers.IO) { files.filter { !File(dir, it.fileName).isFile } to cover.isFile }
        if (missing.isNotEmpty()) {
            missing.forEach { dao.setFileDone(accountId, itemId, it.ino, false) }
            dao.setCompleted(accountId, itemId, null)
            return null
        }
        val chapters = runCatching { json.decodeFromString<List<StoredChapter>>(row.chaptersJson) }.getOrDefault(emptyList())
        return LocalAudiobook(
            title = row.title,
            author = row.author,
            duration = row.duration,
            chapters = chapters.map { ChapterSpan(it.start, it.end, it.title) },
            tracks = files.map { LocalTrack(File(dir, it.fileName), it.startOffset, it.duration) },
            cover = cover.takeIf { hasCover },
        )
    }

    private suspend fun removeFiles(accountId: String, itemId: String) {
        val dir = dao.get(accountId, itemId)?.directory?.let(::File) ?: directory(accountId, itemId)
        withContext(Dispatchers.IO) { dir.deleteRecursively() }
        dao.delete(accountId, itemId)
    }

    private fun workFlow(accountId: String, itemId: String): Flow<AudioWork?> =
        workManager.getWorkInfosForUniqueWorkFlow(name(accountId, itemId)).map { infos -> infos.lastOrNull()?.toAudioWork() }

    private fun WorkInfo.toAudioWork() = AudioWork(
        phase = when (state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> AudioWork.Phase.Queued
            WorkInfo.State.RUNNING -> AudioWork.Phase.Running
            WorkInfo.State.FAILED -> AudioWork.Phase.Failed
            WorkInfo.State.SUCCEEDED, WorkInfo.State.CANCELLED -> AudioWork.Phase.Ended
        },
        percent = progress.getInt(AudioDownloadWorker.KEY_PERCENT, -1),
        file = progress.getInt(AudioDownloadWorker.KEY_FILE, 0),
        files = progress.getInt(AudioDownloadWorker.KEY_FILES, 0),
        error = outputData.getString(AudioDownloadWorker.KEY_ERROR),
        wifiOnly = TAG_WIFI_ONLY in tags,
    )

    private fun request(accountId: String, itemId: String, wifiOnly: Boolean) =
        OneTimeWorkRequestBuilder<AudioDownloadWorker>()
            .setInputData(workDataOf(AudioDownloadWorker.KEY_ACCOUNT to accountId, AudioDownloadWorker.KEY_ITEM to itemId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .setRequiresStorageNotLow(true)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .addTag(accountTag(accountId))
            .apply { if (wifiOnly) addTag(TAG_WIFI_ONLY) }
            .build()

    private fun name(accountId: String, itemId: String) = "audio-download|$accountId|$itemId"

    private fun accountTag(accountId: String) = "audio-download-account|$accountId"

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    companion object {
        const val COVER_FILE = "cover.jpg"
        private const val TAG = "audio-download"
        private const val TAG_WIFI_ONLY = "audio-download-wifi-only"
    }
}
