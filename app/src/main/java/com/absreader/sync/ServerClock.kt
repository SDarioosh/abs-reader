package com.absreader.sync

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Audiobookshelf stamps progress (`lastUpdate`) with the server's clock, while this device stamps
 * its own edits with the phone's clock. "Newest wins" only works when both are on one clock, so
 * every progress timestamp the app stores is on the server's clock: the device's time plus an
 * offset estimated from the `Date` header of the server's responses.
 *
 * Without this, a phone running a few minutes fast ignored positions saved on other devices for
 * those minutes, and a phone running slow lost its own unpushed page turns to older server copies.
 */
open class ClockOffsets(private val storage: Storage) {
    interface Storage {
        fun load(server: String): Long?
        fun save(server: String, offsetMs: Long)
    }

    private val offsets = ConcurrentHashMap<String, Long>()

    /** Server time minus device time, in ms. 0 until the server has answered once. */
    fun offset(server: String): Long = offsets[server] ?: storage.load(server)?.also { offsets[server] = it } ?: 0L

    /** Device time [localMs] expressed on [server]'s clock. */
    fun toServer(server: String, localMs: Long): Long = localMs + offset(server)

    fun now(server: String, localNow: Long = System.currentTimeMillis()): Long = toServer(server, localNow)

    /**
     * Records a response whose `Date` header said [serverDateMs] and that arrived around [localMs].
     * `Date` has one-second resolution, so the true server time is on average half a second later.
     */
    fun record(server: String, serverDateMs: Long, localMs: Long) {
        val estimate = serverDateMs + 500 - localMs
        val previous = offsets.put(server, estimate)
        // Persist only real changes, not sub-second jitter, to keep writes rare.
        if (previous == null || kotlin.math.abs(previous - estimate) > 1_000) storage.save(server, estimate)
    }

    fun recordDateHeader(server: String, dateHeader: String?, localMs: Long) {
        val serverMs = parseHttpDate(dateHeader) ?: return
        record(server, serverMs, localMs)
    }

    companion object {
        fun parseHttpDate(value: String?): Long? = value?.let {
            runCatching { ZonedDateTime.parse(it.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
        }

        /** The server URL part of an account id (`<serverUrl>|<userId>`). */
        fun serverOf(accountId: String): String = accountId.substringBeforeLast('|')
    }
}

@Singleton
class ServerClock @Inject constructor(@ApplicationContext context: Context) : ClockOffsets(PrefsStorage(context)) {
    private class PrefsStorage(context: Context) : Storage {
        private val prefs = context.getSharedPreferences("server_clock", Context.MODE_PRIVATE)
        override fun load(server: String): Long? = if (prefs.contains(server)) prefs.getLong(server, 0) else null
        override fun save(server: String, offsetMs: Long) = prefs.edit().putLong(server, offsetMs).apply()
    }
}
