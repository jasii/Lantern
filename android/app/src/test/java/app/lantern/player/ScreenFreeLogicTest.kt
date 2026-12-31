package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenFreeLogicTest {
    @Test fun lookingThroughTheFavoritesGoesRound() {
        assertEquals(0, screenFreeFavorite(null, 1, 3))
        assertEquals(1, screenFreeFavorite(0, 1, 3))
        assertEquals(0, screenFreeFavorite(2, 1, 3))
        assertEquals(2, screenFreeFavorite(0, -1, 3))
        assertNull(screenFreeFavorite(null, 1, 0))
    }

    @Test fun volumeDots() {
        assertEquals(0, screenFreeVolumeDots(0))
        assertEquals(1, screenFreeVolumeDots(5))
        assertEquals(9, screenFreeVolumeDots(85))
        assertEquals(10, screenFreeVolumeDots(100))
    }

    @Test fun driftStartsInPlaceAndKeepsMovingWithinItsBounds() {
        assertEquals(0f to 0f, screenFreeDrift(0))
        val night = (0..1200).map(::screenFreeDrift)
        assertTrue(night.all { (x, y) -> x in -1f..1f && y in -1f..1f })
        assertTrue(night.zipWithNext().all { (a, b) -> a != b })
        // Both directions get used, so no side is lit more than the other.
        assertEquals(0.0, night.map { it.first }.average(), 0.05)
        assertEquals(0.0, night.map { it.second }.average(), 0.05)
    }
}
