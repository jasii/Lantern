package app.lantern.player

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvenVolumeLogicTest {
    @Test
    fun missingNullOrNotFiniteGainIsZero() {
        assertEquals(0.0, gainDbOf(null), 0.0)
        assertEquals(0.0, gainDbOf("loud"), 0.0)
        assertEquals(0.0, gainDbOf(Double.NaN), 0.0)
        assertEquals(0.0, gainDbOf(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(0.0, gainDbOf(Any()), 0.0)
    }

    @Test
    fun gainIsReadFromAnyNumberAndClamped() {
        assertEquals(-3.5, gainDbOf(-3.5), 0.0)
        assertEquals(4.0, gainDbOf(4), 0.0)
        assertEquals(GAIN_MAX_DB, gainDbOf(40.0), 0.0)
        assertEquals(GAIN_MIN_DB, gainDbOf(-90), 0.0)
        assertEquals(12.0, gainDbOf(12.0), 0.0)
        assertEquals(-20.0, gainDbOf(-20.0), 0.0)
    }

    @Test
    fun factorFollowsDecibels() {
        assertEquals(1.0, gainFactor(0.0), 1e-9)
        assertEquals(2.0, gainFactor(6.0206), 1e-3)
        assertEquals(0.5, gainFactor(-6.0206), 1e-3)
        assertEquals(3.981, gainFactor(12.0), 1e-3)
    }

    @Test
    fun factorIsClampedToTheLimits() {
        assertEquals(gainFactor(GAIN_MAX_DB), gainFactor(60.0), 1e-12)
        assertEquals(gainFactor(GAIN_MIN_DB), gainFactor(-60.0), 1e-12)
    }

    @Test
    fun gainChoiceForAnItem() {
        assertEquals(5.0, chosenGainDb(enabled = true, casting = false, itemGainDb = 5.0), 0.0)
        assertEquals(0.0, chosenGainDb(enabled = false, casting = false, itemGainDb = 5.0), 0.0)
        assertEquals(0.0, chosenGainDb(enabled = true, casting = true, itemGainDb = 5.0), 0.0)
        assertEquals(0.0, chosenGainDb(enabled = true, casting = false, itemGainDb = null), 0.0)
        assertEquals(GAIN_MAX_DB, chosenGainDb(enabled = true, casting = false, itemGainDb = 99.0), 0.0)
    }

    @Test
    fun sixteenBitSampleIsLimitedNotWrapped() {
        assertEquals(2000, scalePcm16(1000, 2.0))
        assertEquals(-500, scalePcm16(-1000, 0.5))
        assertEquals(32767, scalePcm16(30000, 4.0))
        assertEquals(-32768, scalePcm16(-30000, 4.0))
        assertEquals(32767, scalePcm16(32767, 3.98))
        assertEquals(-32768, scalePcm16(-32768, 3.98))
    }

    @Test
    fun floatSampleIsLimitedToFullScale() {
        assertEquals(0.5f, scalePcmFloat(0.25f, 2.0), 1e-6f)
        assertEquals(1f, scalePcmFloat(0.9f, 3.98), 0f)
        assertEquals(-1f, scalePcmFloat(-0.9f, 3.98), 0f)
    }

    @Test
    fun cappedChildNeverGetsLouderThanFullScaleAtTheCap() {
        // The limit comes before the player volume, so the loudest possible sample is full scale times the volume cap.
        val cap = volumeCap(60)
        for (db in listOf(GAIN_MAX_DB, 6.0, 0.0, -6.0)) {
            val factor = gainFactor(db)
            assertTrue(scalePcm16(Short.MAX_VALUE.toInt(), factor) * cap <= Short.MAX_VALUE * cap + 1e-6)
            assertTrue(scalePcm16(Short.MIN_VALUE.toInt(), factor) * cap >= Short.MIN_VALUE * cap - 1e-6)
            assertTrue(scalePcmFloat(1f, factor) * cap <= cap)
        }
    }

    private fun pcm16(vararg samples: Int): ByteBuffer =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.nativeOrder()).also { b -> samples.forEach { b.putShort(it.toShort()) }; b.flip() }

    private fun pcmFloat(vararg samples: Float): ByteBuffer =
        ByteBuffer.allocate(samples.size * 4).order(ByteOrder.nativeOrder()).also { b -> samples.forEach { b.putFloat(it) }; b.flip() }

    private fun run(input: ByteBuffer, channels: Int, float: Boolean, ramp: GainRamp): ByteBuffer {
        val out = ByteBuffer.allocate(input.remaining()).order(ByteOrder.nativeOrder())
        applyGain(input, out, channels, float, ramp)
        out.flip()
        return out
    }

    @Test
    fun steadyGainOnSixteenBitStereo() {
        val out = run(pcm16(1000, -1000, 20000, -20000), 2, false, GainRamp(10, start = 2.0))
        assertEquals(2000, out.short.toInt())
        assertEquals(-2000, out.short.toInt())
        assertEquals(32767, out.short.toInt())
        assertEquals(-32768, out.short.toInt())
    }

    @Test
    fun steadyGainOnFloat() {
        val out = run(pcmFloat(0.1f, -0.1f, 0.6f), 1, true, GainRamp(10, start = 2.0))
        assertEquals(0.2f, out.float, 1e-6f)
        assertEquals(-0.2f, out.float, 1e-6f)
        assertEquals(1f, out.float, 0f)
    }

    @Test
    fun unitGainPassesAudioThroughUntouched() {
        val input = pcm16(5, -5, 300, -300)
        val out = run(input, 2, false, GainRamp(10))
        assertEquals(5, out.short.toInt())
        assertEquals(-5, out.short.toInt())
        assertEquals(300, out.short.toInt())
        assertEquals(-300, out.short.toInt())
    }

    @Test
    fun rampMovesInAStraightLineAndLandsOnTheTarget() {
        val ramp = GainRamp(4, start = 1.0)
        ramp.setTarget(2.0)
        assertTrue(ramp.moving)
        assertEquals(1.25, ramp.next(), 1e-9)
        assertEquals(1.5, ramp.next(), 1e-9)
        assertEquals(1.75, ramp.next(), 1e-9)
        assertEquals(2.0, ramp.next(), 1e-9)
        assertFalse(ramp.moving)
        assertEquals(2.0, ramp.next(), 0.0)
    }

    @Test
    fun rampTakesFiftyMillisecondsOfFrames() {
        assertEquals(2400, rampFrames(48_000))
        assertEquals(2205, rampFrames(44_100))
        assertEquals(1, rampFrames(10))
    }

    @Test
    fun aChangeInTheMiddleOfARampStartsFromWhereItIs() {
        val ramp = GainRamp(4, start = 1.0)
        ramp.setTarget(2.0)
        ramp.next()
        ramp.next()
        assertEquals(1.5, ramp.current, 1e-9)
        ramp.setTarget(1.0)
        assertEquals(1.375, ramp.next(), 1e-9)
    }

    @Test
    fun rampAppliesPerFrameAcrossChannels() {
        val ramp = GainRamp(2, start = 1.0)
        ramp.setTarget(3.0)
        val out = run(pcm16(100, 100, 100, 100, 100, 100), 2, false, ramp)
        assertEquals(200, out.short.toInt())
        assertEquals(200, out.short.toInt())
        assertEquals(300, out.short.toInt())
        assertEquals(300, out.short.toInt())
        assertEquals(300, out.short.toInt())
        assertEquals(300, out.short.toInt())
    }

    @Test
    fun snapJumpsWithNoRamp() {
        val ramp = GainRamp(100, start = 1.0)
        ramp.setTarget(0.5)
        ramp.next()
        ramp.snap(2.0)
        assertFalse(ramp.moving)
        assertEquals(2.0, ramp.next(), 0.0)
    }

    @Test
    fun aHalfFrameAtTheEndIsCopiedAsIs() {
        val input = ByteBuffer.allocate(6).order(ByteOrder.nativeOrder())
        input.putShort(1000).putShort(1000).put(7).put(9).flip()
        val out = run(input, 2, false, GainRamp(10, start = 2.0))
        assertEquals(2000, out.short.toInt())
        assertEquals(2000, out.short.toInt())
        assertEquals(7, out.get().toInt())
        assertEquals(9, out.get().toInt())
    }

    @Test
    fun gainOfAnOldServerChangesNothing() {
        assertEquals(0.0, gainDbOf(null), 0.0)
        assertEquals(1.0, gainFactor(chosenGainDb(true, false, null)), 0.0)
    }
}
