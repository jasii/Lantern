package app.lantern.player

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * Sleep timer for the one player in this process. It lives beside the player, not the screen,
 * so it keeps counting with the display off or the app in the background.
 * Choices are minutes, or one of [END_OF_CHAPTER] and [END_OF_BOOK].
 * A timer in minutes fades the volume to zero over its last minute ([fadeFactor]); the fade scales
 * [baseVolume], the volume the listener chose within the account's maximum, and every way out of the
 * timer puts that volume back.
 */
object SleepTimer {
    const val OFF = 0
    const val END_OF_CHAPTER = -1
    const val END_OF_BOOK = -2
    private const val FADE_TICK_MS = 250L
    val CHOICES = listOf(OFF, 15, 30, 45, 60, 90, END_OF_CHAPTER, END_OF_BOOK)

    var choice by mutableIntStateOf(OFF)
        private set
    var leftMin by mutableIntStateOf(0)
        private set

    /** The volume the listener chose, 0 to 1 and already capped by the account's maximum. */
    var baseVolume = 1f

    /** True while the player's volume is below [baseVolume] because of the fade. */
    var fading = false
        private set

    /** The phone's own player: the fade and the end-of-chapter flag are about it. */
    private var player: ExoPlayer? = null

    /** The player the session uses: the phone's, or the speaker or TV's while casting. Pausing goes through it. */
    private var session: Player? = null
    private val handler = Handler(Looper.getMainLooper())
    private var endsAt = 0L

    private val tick = object : Runnable {
        override fun run() {
            val left = endsAt - SystemClock.elapsedRealtime()
            if (left <= 0) {
                session?.pause()
                set(OFF)
            } else {
                leftMin = ((left + 59_999L) / 60_000L).toInt()
                if (left <= FADE_MS) {
                    fading = true
                    player?.volume = sleepVolume(baseVolume, left, timerOn = true)
                }
                handler.postDelayed(this, if (left <= FADE_MS) FADE_TICK_MS else 1000)
            }
        }
    }

    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) set(OFF)
        }

        // The end of the last chapter. A book stops here by itself.
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED && choice < 0) set(OFF)
        }

        // A speaker or TV has no pause-at-end flag: pause the moment it moves on to the next chapter, so it waits at its start.
        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
            if (pauseAtChapterEnd(choice, Casting.isCasting, reason) ||
                // A book that repeats never ends: "End of book" stops it as it starts over.
                session?.let { pauseAtBookWrap(choice, it.repeatMode, reason, it.currentMediaItemIndex) } == true
            ) {
                session?.pause()
                set(OFF)
            }
        }
    }

    /** Puts the volume back to what the listener chose, if a fade lowered it. */
    private fun restoreVolume() {
        if (fading) player?.volume = baseVolume
        fading = false
    }

    fun set(value: Int) {
        choice = value
        handler.removeCallbacks(tick)
        restoreVolume()
        player?.pauseAtEndOfMediaItems = value == END_OF_CHAPTER
        if (value > 0) {
            endsAt = SystemClock.elapsedRealtime() + value * 60_000L
            tick.run()
        }
    }

    /** [exo] is the phone's player; [sessionPlayer] is what the session plays through (the same player when nothing can be cast). */
    fun attach(exo: ExoPlayer, sessionPlayer: Player = exo) {
        player = exo
        session = sessionPlayer
        sessionPlayer.addListener(listener)
    }

    fun detach() {
        set(OFF)
        session?.removeListener(listener)
        session = null
        player = null
    }

    fun label(value: Int) = when (value) {
        OFF -> "Off"
        END_OF_CHAPTER -> "End of chapter"
        END_OF_BOOK -> "End of book"
        else -> "$value min"
    }

    /** What is left to run, for showing while the timer is on. */
    fun status() = if (choice > 0) "Sleep in $leftMin min" else "Sleep at ${label(choice).lowercase()}"
}
