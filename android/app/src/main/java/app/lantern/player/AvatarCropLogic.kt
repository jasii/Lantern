package app.lantern.player

/** Largest zoom of the crop screen, as a multiple of the zoom where the circle is just filled. */
const val CROP_MAX_ZOOM = 5f

/**
 * Where the crop circle looks into the picture. [cx] and [cy] are the picture pixel under the centre of the
 * circle; [zoom] is 1 when the circle is filled by the picture's shorter side, up to [CROP_MAX_ZOOM].
 * Kept in picture pixels so it does not depend on the screen size (rotation keeps it).
 */
data class CropState(val zoom: Float, val cx: Float, val cy: Float)

/** A square of the picture in whole pixels: the part the circle shows. */
data class SquareRect(val left: Int, val top: Int, val side: Int)

/** The picture centred, circle just filled. */
fun initialCrop(bitmapW: Int, bitmapH: Int): CropState = CropState(1f, bitmapW / 2f, bitmapH / 2f)

/** Side, in picture pixels, of the square the circle shows at [zoom]. */
fun cropSide(bitmapW: Int, bitmapH: Int, zoom: Float): Float = minOf(bitmapW, bitmapH) / zoom

/** Screen pixels per picture pixel when the circle is [circlePx] across. */
fun cropScale(bitmapW: Int, bitmapH: Int, zoom: Float, circlePx: Float): Float = circlePx / cropSide(bitmapW, bitmapH, zoom)

/** Zoom limited to 1..[CROP_MAX_ZOOM] and the centre moved so the circle stays inside the picture. */
fun clampCrop(state: CropState, bitmapW: Int, bitmapH: Int): CropState {
    val zoom = if (state.zoom.isNaN()) 1f else state.zoom.coerceIn(1f, CROP_MAX_ZOOM)
    val half = cropSide(bitmapW, bitmapH, zoom) / 2f
    val cx = if (state.cx.isNaN()) bitmapW / 2f else state.cx.coerceIn(half, maxOf(half, bitmapW - half))
    val cy = if (state.cy.isNaN()) bitmapH / 2f else state.cy.coerceIn(half, maxOf(half, bitmapH - half))
    return CropState(zoom, cx, cy)
}

/** Drags the picture by ([dx], [dy]) screen pixels: the picture follows the finger. */
fun panCrop(state: CropState, bitmapW: Int, bitmapH: Int, dx: Float, dy: Float, circlePx: Float): CropState {
    val s = cropScale(bitmapW, bitmapH, state.zoom, circlePx)
    return clampCrop(state.copy(cx = state.cx - dx / s, cy = state.cy - dy / s), bitmapW, bitmapH)
}

/**
 * Sets the zoom so the picture point under ([focusX], [focusY]) (screen pixels from the circle's centre) stays
 * under the same screen point; (0, 0) zooms about the middle.
 */
fun zoomCrop(state: CropState, bitmapW: Int, bitmapH: Int, newZoom: Float, focusX: Float, focusY: Float, circlePx: Float): CropState {
    val zoom = newZoom.coerceIn(1f, CROP_MAX_ZOOM)
    val before = cropScale(bitmapW, bitmapH, state.zoom, circlePx)
    val after = cropScale(bitmapW, bitmapH, zoom, circlePx)
    return clampCrop(
        CropState(zoom, state.cx + focusX / before - focusX / after, state.cy + focusY / before - focusY / after),
        bitmapW, bitmapH,
    )
}

/** The square of the picture the circle shows, always inside the picture and at least 1 pixel. */
fun cropSquare(state: CropState, bitmapW: Int, bitmapH: Int): SquareRect {
    val c = clampCrop(state, bitmapW, bitmapH)
    val short = minOf(bitmapW, bitmapH)
    val side = Math.round(cropSide(bitmapW, bitmapH, c.zoom)).coerceIn(1, maxOf(1, short))
    val left = Math.round(c.cx - side / 2f).coerceIn(0, maxOf(0, bitmapW - side))
    val top = Math.round(c.cy - side / 2f).coerceIn(0, maxOf(0, bitmapH - side))
    return SquareRect(left, top, side)
}
