package app.lantern.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class UpdaterTest {
    private fun copy(bytes: ByteArray, total: Long): Pair<ByteArray, List<Int>> {
        val out = ByteArrayOutputStream()
        val seen = mutableListOf<Int>()
        copyWithProgress(ByteArrayInputStream(bytes), out, total) { seen += it }
        return out.toByteArray() to seen
    }

    @Test fun copiesEverythingAndCountsUpToOneHundred() {
        val bytes = ByteArray(1_000_000) { (it % 251).toByte() }
        val (copied, seen) = copy(bytes, bytes.size.toLong())
        assertArrayEquals(bytes, copied)
        assertEquals(0, seen.first())
        assertEquals(100, seen.last())
        assertEquals(seen.distinct().sorted(), seen)
    }

    @Test fun unknownSizeStaysAtZeroButStillCopies() {
        val bytes = ByteArray(200_000) { 7 }
        val (copied, seen) = copy(bytes, -1)
        assertArrayEquals(bytes, copied)
        assertEquals(listOf(0), seen)
    }

    @Test fun percentStaysInRange() {
        assertEquals(0, downloadPercent(0, 24_072_301))
        assertEquals(50, downloadPercent(12_100_000, 24_072_301))
        assertEquals(100, downloadPercent(30, 20))
        assertEquals(0, downloadPercent(30, 0))
    }
}
