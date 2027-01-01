package app.lantern.player

import java.nio.ByteBuffer
import kotlin.math.pow

/*
 * Pure logic for even volume: each book carries a gain in dB (set by the server from its measured loudness), and the
 * player applies it so quiet books are turned up and loud ones down. Nothing here touches Android, so it is unit tested
 * directly; [EvenVolumeProcessor] is the thin audio processor around it.
 */

/** The gain the app accepts from a server, in dB. The server limits it as well; this guards against a bad value. */
const val GAIN_MIN_DB = -20.0
const val GAIN_MAX_DB = 12.0

/** A change of gain fades in over this long, so a switch or a new book does not click. */
const val GAIN_RAMP_MS = 50

/** A `gainDb` from the server (a number, or missing, null or not finite) as dB inside the limits; anything else is 0 dB. */
fun gainDbOf(raw: Any?): Double {
    val value = (raw as? Number)?.toDouble() ?: return 0.0
    return if (value.isFinite()) value.coerceIn(GAIN_MIN_DB, GAIN_MAX_DB) else 0.0
}

/** The multiplier for [db] (clamped to the limits first). */
fun gainFactor(db: Double): Double = 10.0.pow(db.coerceIn(GAIN_MIN_DB, GAIN_MAX_DB) / 20.0)

/**
 * The gain to apply right now: none when the switch is off, none while casting (the receiver plays the original
 * file), otherwise the item's own gain ([itemGainDb] null means the item has none).
 */
fun chosenGainDb(enabled: Boolean, casting: Boolean, itemGainDb: Double?): Double =
    if (!enabled || casting) 0.0 else gainDbOf(itemGainDb)

/**
 * One 16-bit sample times [factor], held at full scale: a louder result is cut to the limit instead of wrapping around.
 * The limit before the player volume is what keeps a capped child's book from ever being louder than full-scale audio
 * at that cap: whatever the gain, the result stays inside what the volume cap multiplies.
 */
fun scalePcm16(sample: Int, factor: Double): Int =
    Math.round(sample * factor).coerceIn(Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong()).toInt()

/** One float sample times [factor], held to -1..1 (full scale). */
fun scalePcmFloat(sample: Float, factor: Double): Float = (sample * factor).toFloat().coerceIn(-1f, 1f)

/** The frames a ramp of [GAIN_RAMP_MS] covers at [sampleRate]. */
fun rampFrames(sampleRate: Int): Int = (sampleRate.toLong() * GAIN_RAMP_MS / 1000L).toInt().coerceAtLeast(1)

/** A multiplier that moves in a straight line to a new target over [frames] frames, and stays there. */
class GainRamp(private val frames: Int, start: Double = 1.0) {
    var current = start
        private set
    var target = start
        private set
    private var step = 0.0
    private var left = 0

    /** True while the multiplier is still moving. */
    val moving get() = left > 0

    /** Aim at [factor]. A new aim starts from where the multiplier is now, so a change in mid-ramp is smooth too. */
    fun setTarget(factor: Double) {
        if (factor == target) return
        target = factor
        left = frames
        step = (factor - current) / frames
    }

    /** Jump to [factor] with no ramp (after a flush: a seek or a new queue). */
    fun snap(factor: Double) {
        current = factor
        target = factor
        left = 0
    }

    /** The multiplier for the next frame. */
    fun next(): Double {
        if (left <= 0) return current
        left--
        current = if (left == 0) target else current + step
        return current
    }
}

/**
 * Applies [ramp] to the PCM in [input] (to its limit), writing the same number of bytes to [output]. [float] picks
 * 32-bit float over 16-bit integer samples; the gain moves once per frame, not per channel, so channels stay balanced.
 * Bytes after the last whole frame are copied as they are.
 */
fun applyGain(input: ByteBuffer, output: ByteBuffer, channels: Int, float: Boolean, ramp: GainRamp) {
    val bytes = if (float) 4 else 2
    val frameBytes = channels * bytes
    val frames = input.remaining() / frameBytes
    if (!ramp.moving && ramp.current == 1.0) {
        output.put(input)
        return
    }
    repeat(frames) {
        val factor = ramp.next()
        repeat(channels) {
            if (float) {
                output.putFloat(scalePcmFloat(input.getFloat(), factor))
            } else {
                output.putShort(scalePcm16(input.getShort().toInt(), factor).toShort())
            }
        }
    }
    output.put(input)
}
