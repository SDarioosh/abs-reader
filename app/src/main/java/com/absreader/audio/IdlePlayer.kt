package com.absreader.audio

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.SimpleBasePlayer.State
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * What the media session holds while no audiobook is loaded, so car screens can browse and press
 * play before anything plays. It has nothing to play: books start through [AudioPlayerController],
 * which hands the session the book's own player. It can show why the last book couldn't start
 * (signed out, no network), which car screens display on the now-playing page. While a book is being
 * opened it stands in for it, buffering: the notification and the foreground service stay up, and
 * car screens show that something is happening.
 *
 * [onPlayWhenReady] is told when play or pause is pressed meanwhile.
 */
@OptIn(UnstableApi::class)
internal class IdlePlayer(private val onPlayWhenReady: (Boolean) -> Unit) : SimpleBasePlayer(Looper.getMainLooper()) {
    private var error: PlaybackException? = null
    private var opening = false
    private var openingPlays = true

    /** Stands in for a book that is being opened to play, until [showError] or the book's own player. */
    fun showOpening() {
        error = null
        opening = true
        openingPlays = true
        invalidateState()
    }

    /** Shows [message] as the session's error, or clears it. Nothing is being opened any more. */
    fun showError(message: String?) {
        val next = message?.let { PlaybackException(it, null, PlaybackException.ERROR_CODE_UNSPECIFIED) }
        if (!opening && error?.message == next?.message) return
        opening = false
        error = next
        invalidateState()
    }

    override fun getState(): State = if (opening) {
        State.Builder()
            .setAvailableCommands(COMMANDS)
            .setPlaylist(listOf(OPENING))
            .setPlayWhenReady(openingPlays, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(Player.STATE_BUFFERING)
            .build()
    } else {
        idleState()
    }

    private fun idleState(): State = State.Builder()
        .setAvailableCommands(COMMANDS)
        .setPlaybackState(Player.STATE_IDLE)
        .setPlayerError(error)
        .build()

    // The session turns the car's play button into a playback resumption request (see the service);
    // what reaches the player itself has nothing to act on.
    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (opening) {
            openingPlays = playWhenReady
            onPlayWhenReady(playWhenReady)
        }
        return Futures.immediateVoidFuture()
    }
    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()
    override fun handleStop(): ListenableFuture<*> = Futures.immediateVoidFuture()
    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> =
        Futures.immediateVoidFuture()
    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> = Futures.immediateVoidFuture()

    private companion object {
        val OPENING: MediaItemData = MediaMetadata.Builder()
            .setTitle("Opening audiobook\u2026")
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK)
            .build()
            .let { metadata ->
                MediaItemData.Builder("opening")
                    .setMediaItem(MediaItem.Builder().setMediaId("opening").setMediaMetadata(metadata).build())
                    .setMediaMetadata(metadata)
                    .build()
            }

        /**
         * Play and the media item commands make car screens offer the play button and pick books,
         * which the session's callback turns into [AudioPlayerController] calls.
         */
        val COMMANDS: Player.Commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
            )
            .build()
    }
}
