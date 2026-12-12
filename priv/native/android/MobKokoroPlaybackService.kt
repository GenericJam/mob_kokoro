// mob_kokoro plugin: the Media3 MediaSessionService that owns the ExoPlayer.
//
// Media3 runs the media notification, the lock-screen controls, headset and
// Bluetooth buttons, audio focus and "becoming noisy" (headphones pulled) from
// the session. MobKokoroBridge controls the player through a MediaController
// bound to this service, which also makes Media3 start it in the foreground
// (type mediaPlayback) while it plays.
package io.mob.kokoro

import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

class MobKokoroPlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(attrs, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(15_000)
            .setSeekForwardIncrementMs(15_000)
            .build()
        session = MediaSession.Builder(this, SentencePlayer(player)).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    // Swiping the app away stops the service unless something is playing.
    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}

/**
 * Previous / next move by sentence, using the sentence starts the bridge keeps
 * per item (MobKokoroBridge.sentenceStarts). Items without them fall back to
 * Media3's item moves. Previous within the first 1.5 s of a sentence goes to
 * the one before; later it restarts the current sentence.
 */
class SentencePlayer(player: Player) : ForwardingPlayer(player) {
    private val restartWindowMs = 1_500L

    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon()
            .addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS)
            .build()

    override fun isCommandAvailable(command: Int): Boolean =
        command == Player.COMMAND_SEEK_TO_NEXT || command == Player.COMMAND_SEEK_TO_PREVIOUS ||
            super.isCommandAvailable(command)

    override fun seekToNext() {
        val starts = startsOf(currentMediaItemIndex) ?: return super.seekToNext()
        val k = sentenceAt(starts, currentPosition)
        when {
            k + 1 < starts.size -> seekTo(currentMediaItemIndex, starts[k + 1])
            currentMediaItemIndex + 1 < mediaItemCount -> seekTo(currentMediaItemIndex + 1, 0L)
        }
    }

    override fun seekToPrevious() {
        val starts = startsOf(currentMediaItemIndex) ?: return super.seekToPrevious()
        val pos = currentPosition
        val k = sentenceAt(starts, pos)
        when {
            pos - starts[k] > restartWindowMs -> seekTo(currentMediaItemIndex, starts[k])
            k > 0 -> seekTo(currentMediaItemIndex, starts[k - 1])
            currentMediaItemIndex > 0 -> {
                val prev = currentMediaItemIndex - 1
                seekTo(prev, startsOf(prev)?.lastOrNull() ?: 0L)
            }
            else -> seekTo(currentMediaItemIndex, 0L)
        }
    }

    private fun startsOf(index: Int): LongArray? {
        if (index < 0 || index >= mediaItemCount) return null
        val starts = MobKokoroBridge.sentenceStarts[getMediaItemAt(index).mediaId]
        return if (starts == null || starts.isEmpty()) null else starts
    }

    // Index of the last sentence starting at or before pos.
    private fun sentenceAt(starts: LongArray, pos: Long): Int {
        var k = 0
        while (k + 1 < starts.size && starts[k + 1] <= pos) k++
        return k
    }
}
