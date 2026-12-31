package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AvatarPhotoTest {
    @Test fun smallPictureKeepsItsSize() {
        assertEquals(800 to 600, scaledSize(800, 600))
        assertEquals(1024 to 1024, scaledSize(1024, 1024))
    }

    @Test fun bigPictureShrinksToLongestSide() {
        assertEquals(1024 to 768, scaledSize(4096, 3072))
        assertEquals(768 to 1024, scaledSize(3000, 4000))
    }

    @Test fun extremeShapeNeverReachesZero() {
        assertEquals(1024 to 1, scaledSize(100000, 10))
        assertEquals(1 to 1, scaledSize(0, 50))
    }

    @Test fun sampleSizeStaysAtLeastTarget() {
        assertEquals(1, sampleSizeFor(1500, 1000))
        assertEquals(2, sampleSizeFor(2048, 1536))
        assertEquals(4, sampleSizeFor(4096, 3072))
        assertEquals(4, sampleSizeFor(8000, 6000))
        assertEquals(8, sampleSizeFor(9000, 6000))
    }

    @Test fun cropPictureSampleKeepsAbout2048() {
        assertEquals(1, sampleSizeFor(3000, 2000, AVATAR_CROP_SIDE))
        assertEquals(2, sampleSizeFor(4096, 3072, AVATAR_CROP_SIDE))
        assertEquals(2, sampleSizeFor(8000, 6000, AVATAR_CROP_SIDE))
        assertEquals(4, sampleSizeFor(9000, 6000, AVATAR_CROP_SIDE))
    }

    @Test fun exifTurns() {
        assertEquals(90, exifDegrees(6))
        assertEquals(180, exifDegrees(3))
        assertEquals(270, exifDegrees(8))
        assertEquals(0, exifDegrees(1))
    }

    @Test fun joinsServerAndPath() {
        assertEquals("http://h:1/api/avatars/u?v=3", joinServerUrl("http://h:1/", "/api/avatars/u?v=3"))
        assertEquals("http://h:1/api/avatars/u", joinServerUrl("http://h:1", "api/avatars/u"))
        assertEquals("https://x/y.png", joinServerUrl("http://h:1", "https://x/y.png"))
        assertNull(joinServerUrl("http://h:1", null))
        assertNull(joinServerUrl("http://h:1", " "))
    }
}
