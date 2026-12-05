package me.rerere.rikkahub.service

import android.content.Context
import android.content.Intent
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.tts.controller.TtsController
import me.rerere.tts.model.PlaybackStatus
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * TTS playback rides a MediaSessionCompat so lockscreen / headset /
 * car controls (play, pause, next, fast-forward) drive the same queue as the in-app
 * TTS controller. Attached once at app start; the session activates while speaking and
 * reports Stopped when the queue ends.
 *
 * The session holds no foreground service of its own - background survivability is the
 * voice-session FGS's job (M10); this is the control surface.
 */
object TtsMediaSession : KoinComponent {

    private val ttsController: TtsController by inject()
    private var session: MediaSessionCompat? = null
    private var scope: CoroutineScope? = null

    private val ACTIONS: Long = PlaybackStateCompat.ACTION_PLAY or
        PlaybackStateCompat.ACTION_PAUSE or
        PlaybackStateCompat.ACTION_STOP or
        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
        PlaybackStateCompat.ACTION_FAST_FORWARD

    /** Idempotent; call once after Koin starts. */
    fun attach(context: Context) {
        if (session != null) return
        val s = MediaSessionCompat(context.applicationContext, "rikkahub_tts").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = ttsController.resume()
                override fun onPause() = ttsController.pause()
                override fun onStop() = ttsController.stop()
                override fun onSkipToNext() = ttsController.skipNext()
                override fun onFastForward() = ttsController.fastForward(5_000L)
            })
        }
        session = s
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { sc ->
            sc.launch {
                ttsController.isSpeaking.collect { speaking ->
                    s.isActive = speaking
                    if (speaking) {
                        // Two MediaSessions used to compete on the
                        // lockscreen: the media-playback session stayed "playing" while TTS
                        // talked. TTS takes over the control surface, so pause music/audiobook
                        // playback before speaking starts.
                        pauseOtherPlayback(context.applicationContext)
                    } else {
                        s.setPlaybackState(
                            PlaybackStateCompat.Builder()
                                .setState(PlaybackStateCompat.STATE_STOPPED, 0L, 1f)
                                .setActions(ACTIONS)
                                .build(),
                        )
                    }
                }
            }
            sc.launch {
                // The player reports its position 10 times a second; the system extrapolates
                // the position from state + speed, so a push is needed only when the status,
                // speed or chunk changes.
                ttsController.playbackState
                    .distinctUntilChanged(::samePlaybackSurface)
                    .collect { state ->
                    s.setPlaybackState(
                        PlaybackStateCompat.Builder()
                            .setState(state.toCompatStatus(), state.positionMs, state.speed.coerceAtLeast(0.1f))
                            .setActions(ACTIONS)
                            .build(),
                    )
                }
            }
        }
    }

    /** For tests/diagnostics. */
    internal fun isAttached(): Boolean = session != null

    /**
     * Pauses the music/audiobook player so only one MediaSession is actively playing while
     * TTS speaks. Wrapped: the service may not be running, and some OEMs refuse the start.
     */
    private fun pauseOtherPlayback(context: Context) {
        runCatching {
            context.startService(
                Intent(context, MediaPlaybackService::class.java)
                    .setAction(MediaPlaybackService.ACTION_PAUSE),
            )
        }
    }

    private fun me.rerere.tts.model.PlaybackState.toCompatStatus(): Int = when (status) {
        PlaybackStatus.Playing -> PlaybackStateCompat.STATE_PLAYING
        PlaybackStatus.Paused -> PlaybackStateCompat.STATE_PAUSED
        PlaybackStatus.Buffering -> PlaybackStateCompat.STATE_BUFFERING
        else -> PlaybackStateCompat.STATE_STOPPED
    }
}

/** Whether [a] and [b] look the same on the lock-screen controls (position aside). */
internal fun samePlaybackSurface(a: me.rerere.tts.model.PlaybackState, b: me.rerere.tts.model.PlaybackState): Boolean =
    a.status == b.status && a.speed == b.speed && a.currentChunkIndex == b.currentChunkIndex
