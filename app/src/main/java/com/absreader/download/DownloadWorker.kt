package com.absreader.download

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.absreader.data.AccountRepository
import com.absreader.data.BookFormat
import com.absreader.data.BookRepository
import com.absreader.data.db.AccountDao
import com.absreader.sync.abs.AbsException
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import java.io.IOException

@HiltWorker
class DownloadWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val accountDao: AccountDao,
    private val accounts: AccountRepository,
    private val books: BookRepository,
    private val trackers: com.absreader.trackers.TrackerRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val accountId = inputData.getString(KEY_ACCOUNT) ?: return Result.failure()
        val itemId = inputData.getString(KEY_ITEM) ?: return Result.failure()
        val account = accountDao.get(accountId) ?: return Result.failure(error("Account was removed."))
        val client = accounts.client(account)
        return try {
            val item = client.item(itemId)
            books.cache(accountId, item)
            val format = BookFormat.from(item.media.resolvedEbookFormat)
                ?: return Result.failure(error("This format isn't supported yet."))
            val dest = books.fileFor(accountId, itemId, format)
            var lastReported = -1
            client.downloadEbook(itemId, dest) { read, total ->
                val percent = if (total > 0) (read * 100 / total).toInt() else -1
                if (percent != lastReported) {
                    lastReported = percent
                    setProgressAsync(workDataOf(KEY_PROGRESS to percent))
                }
            }
            // Signed out while downloading: don't leave a file nobody can see or delete.
            if (accountDao.get(accountId) == null) {
                dest.delete()
                return Result.failure(error("Account was removed."))
            }
            books.markDownloaded(accountId, itemId, dest)
            // Best effort: link the book on connected trackers while we're online anyway.
            runCatching { trackers.autoMatch(accountId, itemId) }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AbsException.Network) {
            if (runAttemptCount < 3) Result.retry() else Result.failure(error(e.message))
        } catch (e: AbsException) {
            Result.failure(error(e.message))
        } catch (e: IOException) {
            Result.failure(error(e.message))
        }
    }

    private fun error(message: String?) = workDataOf(KEY_ERROR to (message ?: "Download failed."))

    companion object {
        const val KEY_ACCOUNT = "account"
        const val KEY_ITEM = "item"
        const val KEY_PROGRESS = "progress"
        const val KEY_ERROR = "error"
    }
}
