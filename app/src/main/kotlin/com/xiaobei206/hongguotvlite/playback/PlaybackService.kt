package com.xiaobei206.hongguotvlite.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.xiaobei206.hongguotvlite.TvApplication
import com.xiaobei206.hongguotvlite.LiteActivity

/**
 * PlaybackService keeps the episode playing with the screen off, and shows
 * it in the notification shade and on the lock screen, with buttons for
 * the episodes either side.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val app = application as TvApplication
        val model = app.model ?: return
        val player = model.player
        // The video holds one episode at a time: the buttons either side
        // move between episodes, as the player's swipes do.
        val episodes = object : ForwardingPlayer(app.video.exo) {
            private val extra = listOf(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            )

            override fun getAvailableCommands(): Player.Commands =
                super.getAvailableCommands().buildUpon().addAll(*extra.toIntArray()).build()

            override fun isCommandAvailable(command: Int): Boolean = command in extra || super.isCommandAvailable(command)

            override fun hasNextMediaItem() = player.hasNext

            override fun hasPreviousMediaItem() = player.hasPrevious

            // Route system/TV remote commands through the same model as the on-screen controls.
            override fun play() {
                if (player.isPresented && player.video.hasItem) {
                    player.video.play()
                } else {
                    val recent = model.history.list.firstOrNull() ?: return
                    val start = if (recent.finished || !recent.position.isFinite()) 0.0
                        else (recent.position - 3.0).coerceAtLeast(0.0)
                    player.play(recent.seriesID, recent.episode, start)
                }
            }

            override fun pause() {
                if (player.isPresented) player.video.pause() else super.pause()
            }

            override fun stop() {
                player.leave()
                super.stop()
            }

            override fun seekBack() {
                if (player.isPresented) player.skip(-10.0) else super.seekBack()
            }

            override fun seekForward() {
                if (player.isPresented) player.skip(10.0) else super.seekForward()
            }

            override fun seekToNext() = player.step(1)

            override fun seekToNextMediaItem() = player.step(1)

            override fun seekToPrevious() = player.step(-1)

            override fun seekToPreviousMediaItem() = player.step(-1)
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, LiteActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0) or
                PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, episodes).setSessionActivity(open).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** Swiping the app away from the recent apps stops the video, as closing a player does. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        session?.player?.pause()
        stopSelf()
    }

    override fun onDestroy() {
        // The video belongs to the app, which goes on using it.
        session?.release()
        session = null
        super.onDestroy()
    }
}
