package app.lantern.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvenVolumeProcessorTest {
    private fun pcm16(vararg samples: Int): ByteBuffer =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.nativeOrder()).also { b -> samples.forEach { b.putShort(it.toShort()) }; b.flip() }

    private fun shorts(b: ByteBuffer): List<Int> = List(b.remaining() / 2) { b.short.toInt() }

    private fun processor(db: () -> Double, rate: Int = 1000, encoding: Int = C.ENCODING_PCM_16BIT) =
        EvenVolumeProcessor(db).also { it.configure(AudioProcessor.AudioFormat(rate, 1, encoding)); it.flush() }

    @Test
    fun appliesTheGainOfTheMomentToEachBuffer() {
        var db = 6.0206
        val p = processor({ db })
        p.queueInput(pcm16(1000, 1000))
        assertEquals(listOf(2000, 2000), shorts(p.output))
        db = 0.0
        p.queueInput(pcm16(1000))
        // Moving to the new gain ramps over the next 50 ms (50 frames at 1 kHz), so the first frame is barely lower.
        val first = shorts(p.output).single()
        assertTrue(first in 1000..2000)
    }

    @Test
    fun aNewItemsGainIsReachedAfterTheRamp() {
        var db = 0.0
        val p = processor({ db })
        db = 6.0206
        p.queueInput(pcm16(*IntArray(100) { 1000 }))
        val out = shorts(p.output)
        assertTrue(out.first() in 1000..1100)
        assertEquals(2000, out.last())
        assertTrue(out.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun aFlushStartsOnTheRightGainAtOnce() {
        var db = 0.0
        val p = processor({ db })
        db = 6.0206
        p.flush()
        p.queueInput(pcm16(1000))
        assertEquals(listOf(2000), shorts(p.output))
    }

    @Test
    fun loudGainNeverWrapsAround() {
        val p = processor({ 12.0 })
        p.queueInput(pcm16(30000, -30000))
        assertEquals(listOf(32767, -32768), shorts(p.output))
    }

    @Test
    fun floatAudioIsGainedAndLimited() {
        val p = processor({ 6.0206 }, encoding = C.ENCODING_PCM_FLOAT)
        val input = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putFloat(0.25f).putFloat(0.75f).also { it.flip() }
        p.queueInput(input)
        val out = p.output.order(ByteOrder.nativeOrder())
        assertEquals(0.5f, out.float, 1e-3f)
        assertEquals(1f, out.float, 0f)
    }

    @Test
    fun otherFormatsAreRefused() {
        val p = EvenVolumeProcessor { 0.0 }
        try {
            p.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_24BIT))
            throw AssertionError("expected UnhandledAudioFormatException")
        } catch (_: AudioProcessor.UnhandledAudioFormatException) {
        }
        assertFalse(p.isActive)
    }
}
