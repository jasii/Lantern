package app.lantern.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.nio.ByteBuffer

/** The key of a book's gain (dB) in each media item's extras; set by [lanternMediaItems], read by [mediaItemGainDb]. */
const val EXTRA_GAIN_DB = "lantern.gainDb"

/**
 * Even volume: the gain of the item being heard, applied inside the audio sink so it is separate from `Player.volume`
 * (the volume cap and the sleep fade keep working on top). The gain follows the item the player is on: [attach] reads
 * it at each item change, and the processor ramps to it over [GAIN_RAMP_MS]. The switch (per device) is read on every
 * buffer, so a change is heard at once. Casting never applies it: the receiver plays the original file.
 */
object EvenVolume {
    @Volatile var enabled = true

    @Volatile private var itemGainDb: Double? = null

    /** The dB to apply to the next audio. */
    fun currentDb(): Double = chosenGainDb(enabled, Casting.isCasting, itemGainDb)

    /** Follows [player]'s current item. */
    @OptIn(UnstableApi::class)
    fun attach(player: Player) {
        val update = { itemGainDb = mediaItemGainDb(player.currentMediaItem) }
        update()
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_TIMELINE_CHANGED,
                        Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                    )
                ) update()
            }
        })
    }
}

/** The gain a media item carries (extras of its metadata), or null when it has none (an item of an old server). */
fun mediaItemGainDb(item: MediaItem?): Double? {
    val extras = item?.mediaMetadata?.extras ?: return null
    return if (extras.containsKey(EXTRA_GAIN_DB)) gainDbOf(extras.getDouble(EXTRA_GAIN_DB)) else null
}

/**
 * Media3's own `GainProcessor` does not fit: its gain is a function of the sample position inside one stream, with no
 * way to tell which queue item is playing or to ramp between books, so it cannot follow the item being heard. This one
 * takes the dB from [gainDb] on each buffer instead. 16-bit and float PCM only (what the sink hands the chain); any
 * other format leaves the processor inactive and the audio untouched.
 */
@OptIn(UnstableApi::class)
class EvenVolumeProcessor(private val gainDb: () -> Double) : BaseAudioProcessor() {
    private var ramp = GainRamp(rampFrames(48_000))
    private var channels = 2
    private var float = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        channels = inputAudioFormat.channelCount
        float = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        ramp = GainRamp(rampFrames(inputAudioFormat.sampleRate), gainFactor(gainDb()))
        return inputAudioFormat
    }

    override fun onFlush() {
        // A seek or a new queue: start on the right gain at once, with no ramp from the old one.
        ramp.snap(gainFactor(gainDb()))
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        ramp.setTarget(gainFactor(gainDb()))
        val out = replaceOutputBuffer(size)
        applyGain(inputBuffer, out, channels, float, ramp)
        out.flip()
    }
}

/** The default renderers with [processor] ahead of the sink's own processors (speed and silence skipping stay as they were). */
@OptIn(UnstableApi::class)
class EvenVolumeRenderersFactory(context: android.content.Context, private val processor: AudioProcessor) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
        DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
            .setAudioProcessors(arrayOf(processor))
            .build()
}
