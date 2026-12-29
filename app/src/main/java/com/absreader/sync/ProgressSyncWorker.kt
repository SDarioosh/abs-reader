package com.absreader.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.absreader.data.AccountRepository
import com.absreader.sync.abs.AbsException
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

@HiltWorker
class ProgressSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val progress: ProgressRepository,
    private val accounts: AccountRepository,
    private val listening: com.absreader.audio.ListeningRepository,
    private val bookmarks: com.absreader.audio.BookmarkRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = try {
        // Audiobook positions go out even when an ebook push fails, and the failure still counts.
        val readingError = try {
            progress.pushDirty()
            null
        } catch (e: AbsException) {
            e
        }
        val listeningError = try {
            listening.pushDirty()
            null
        } catch (e: AbsException) {
            e
        }
        bookmarks.pushDirty()
        (readingError ?: listeningError)?.let { throw it }
        if (inputData.getBoolean(KEY_PULL, false)) {
            accounts.activeClient()?.let { (account, client) ->
                listening.applyRemoteAll(account.id, progress.pullAll(account.id, client))
            }
            com.absreader.widget.ContinueReadingWidget.refresh(applicationContext)
        }
        Result.success()
    } catch (_: AbsException.Network) {
        if (runAttemptCount < 5) Result.retry() else Result.failure()
    } catch (e: AbsException.Http) {
        // Server or proxy trouble (502, 503, rate limiting) is usually temporary.
        val transient = e.status >= 500 || e.status == 429
        if (transient && runAttemptCount < 5) Result.retry() else Result.failure()
    } catch (_: AbsException.Unauthorized) {
        Result.failure()
    } catch (_: AbsException) {
        Result.failure()
    }

    companion object {
        const val KEY_PULL = "pull"
    }
}
