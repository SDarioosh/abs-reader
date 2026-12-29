package com.absreader.audio

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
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
 * (signed out, no network), which car screens display on the now-playing page.
 */
@OptIn(UnstableApi::class)
internal class IdlePlayer : SimpleBasePlayer(Looper.getMainLooper()) {
    private var error: PlaybackException? = null

    /** Shows [message] as the session's error, or clears it. */
    fun showError(message: String?) {
        val next = message?.let { PlaybackException(it, null, PlaybackException.ERROR_CODE_UNSPECIFIED) }
        if (error?.message == next?.message) return
        error = next
        invalidateState()
    }

    override fun getState(): State = State.Builder()
        .setAvailableCommands(COMMANDS)
        .setPlaybackState(Player.STATE_IDLE)
        .setPlayerError(error)
        .build()

    // The session turns the car's play button into a playback resumption request (see the service);
    // what reaches the player itself has nothing to act on.
    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> = Futures.immediateVoidFuture()
    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()
    override fun handleStop(): ListenableFuture<*> = Futures.immediateVoidFuture()
    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> =
        Futures.immediateVoidFuture()
    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> = Futures.immediateVoidFuture()

    private companion object {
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
