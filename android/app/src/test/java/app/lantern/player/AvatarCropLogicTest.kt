package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AvatarCropLogicTest {
    private fun inside(r: SquareRect, w: Int, h: Int) =
        r.side >= 1 && r.left >= 0 && r.top >= 0 && r.left + r.side <= w && r.top + r.side <= h

    @Test fun landscapeStartsAsCentredSquareOfShortSide() {
        assertEquals(SquareRect(500, 0, 1000), cropSquare(initialCrop(2000, 1000), 2000, 1000))
    }

    @Test fun portraitStartsAsCentredSquareOfShortSide() {
        assertEquals(SquareRect(0, 500, 1000), cropSquare(initialCrop(1000, 2000), 1000, 2000))
    }

    @Test fun squareStartsAsWholePicture() {
        assertEquals(SquareRect(0, 0, 800), cropSquare(initialCrop(800, 800), 800, 800))
    }

    @Test fun zoomedHalvesTheSideAtTwoTimes() {
        val s = zoomCrop(initialCrop(2000, 1000), 2000, 1000, 2f, 0f, 0f, 500f)
        assertEquals(SquareRect(750, 250, 500), cropSquare(s, 2000, 1000))
    }

    @Test fun zoomIsLimited() {
        val s = zoomCrop(initialCrop(2000, 1000), 2000, 1000, 50f, 0f, 0f, 500f)
        assertEquals(CROP_MAX_ZOOM, s.zoom, 0f)
        assertEquals(200, cropSquare(s, 2000, 1000).side)
        assertEquals(1f, zoomCrop(initialCrop(2000, 1000), 2000, 1000, 0.1f, 0f, 0f, 500f).zoom, 0f)
    }

    @Test fun panStopsAtEveryEdge() {
        val z = zoomCrop(initialCrop(2000, 1000), 2000, 1000, 2f, 0f, 0f, 500f)
        // Drag the picture far right/down: the view moves to the left/top edge.
        val tl = panCrop(z, 2000, 1000, 100000f, 100000f, 500f)
        assertEquals(SquareRect(0, 0, 500), cropSquare(tl, 2000, 1000))
        val br = panCrop(z, 2000, 1000, -100000f, -100000f, 500f)
        assertEquals(SquareRect(1500, 500, 500), cropSquare(br, 2000, 1000))
    }

    @Test fun panAtMinZoomOnlyMovesTheLongAxis() {
        val s = panCrop(initialCrop(2000, 1000), 2000, 1000, -100f, 100f, 500f)
        // 500 px circle over a 1000 px square: 2 picture px per screen px.
        assertEquals(SquareRect(700, 0, 1000), cropSquare(s, 2000, 1000))
    }

    @Test fun zoomKeepsThePointUnderTheFingerWhenRoomAllows() {
        val start = CropState(2f, 1000f, 500f)
        val circle = 500f
        val fx = 100f
        val fy = -50f
        val before = cropScale(2000, 1000, start.zoom, circle)
        val pointX = start.cx + fx / before
        val pointY = start.cy + fy / before
        val s = zoomCrop(start, 2000, 1000, 3f, fx, fy, circle)
        val after = cropScale(2000, 1000, s.zoom, circle)
        assertEquals(pointX, s.cx + fx / after, 0.01f)
        assertEquals(pointY, s.cy + fy / after, 0.01f)
    }

    @Test fun zoomOutAtAnEdgeIsClamped() {
        val edge = clampCrop(CropState(5f, 0f, 0f), 2000, 1000)
        val out = zoomCrop(edge, 2000, 1000, 1f, -200f, -200f, 500f)
        assertTrue(inside(cropSquare(out, 2000, 1000), 2000, 1000))
    }

    @Test fun rectAlwaysInsideForAnyState() {
        val sizes = listOf(2000 to 1000, 1000 to 2000, 800 to 800, 3 to 2000, 1 to 1, 2048 to 1536)
        for ((w, h) in sizes) for (zoom in listOf(-1f, 0f, 1f, 1.7f, 5f, 9f, Float.NaN)) for (x in listOf(-5000f, 0f, w / 2f, w + 5000f)) for (y in listOf(-5000f, 0f, h / 2f, h + 5000f)) {
            val r = cropSquare(CropState(zoom, x, y), w, h)
            assertTrue("$w x $h $zoom $x $y -> $r", inside(r, w, h))
        }
    }
}
