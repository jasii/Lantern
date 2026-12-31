package app.lantern.player

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/**
 * Drag to reorder rows of a LazyColumn by a handle. [ids] are the keys of the rows that can move, in their order now, and
 * [onMove] swaps them as the dragged row passes over another. Rows may leave as a drag starts and come back as it ends:
 * [onStart] and [onEnd] say how far that shifts the dragged row's index, and it stays where it is on screen.
 */
internal class DragReorder(private val list: LazyListState) {
    var ids: List<String> = emptyList()
    var onMove: (from: Int, to: Int) -> Unit = { _, _ -> }
    var onStart: (String) -> Int = { 0 }
    var onEnd: (String) -> Int = { 0 }
    var dragged by mutableStateOf<String?>(null)
        private set
    private var offset by mutableFloatStateOf(0f)

    /** How far the finger is from where it took hold, down the screen. */
    private var moved = 0f

    /** The list index the row had before the last swap, until the list has been laid out again. */
    private var waitingFor = -1

    /** Where the row was when rows above it left, until it is back there. */
    private var heldTop: Int? = null

    private fun info() = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == dragged }

    fun start(id: String) {
        dragged = id
        offset = 0f
        moved = 0f
        waitingFor = -1
        val me = info()
        val shift = onStart(id)
        heldTop = me?.offset
        // Keeps the row under the finger.
        if (me != null) list.requestScrollToItem(me.index + shift, -me.offset)
    }

    /** After the rows have left: makes up for what the list could not scroll. */
    suspend fun settle() {
        repeat(2) { withFrameNanos { } }
        val top = heldTop ?: return
        info()?.let { offset += top - it.offset }
        heldTop = null
    }

    fun drag(by: Float) {
        offset += by
        moved += by
        swap()
    }

    fun end() {
        val id = dragged ?: return
        val me = info()
        val shift = onEnd(id)
        dragged = null
        offset = 0f
        // The page does not move as the other rows come back.
        if (me != null) list.requestScrollToItem(me.index + shift, -me.offset)
    }

    private fun swap() {
        val me = info() ?: return
        if (heldTop != null || me.index == waitingFor) return
        waitingFor = -1
        val rows = list.layoutInfo.visibleItemsInfo.mapNotNull { item ->
            (item.key as? String)?.takeIf { it in ids }?.let { RowSpan(it, item.offset, item.size) }
        }
        val id = dragged ?: return
        val self = RowSpan(id, me.offset, me.size)
        val target = dragTarget(me.offset + offset + me.size / 2f, id, rows) ?: return
        // A short row past a tall one can land beyond the edge; it waits for the list to scroll.
        if (!landsInView(self, target, list.layoutInfo.viewportStartOffset, list.layoutInfo.viewportEndOffset)) return
        val from = ids.indexOf(id)
        val to = ids.indexOf(target.key)
        if (from < 0 || to < 0) return
        offset += me.offset - swappedTop(self, target)
        waitingFor = me.index
        // Without this the list follows the first visible row when that one moves.
        list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        onMove(from, to)
    }

    /**
     * Scrolls while the dragged row is held near an edge and has further to go. A row picked up near an edge scrolls only
     * once the finger has gone [slop] towards it, or the list would run off while the row is carried the other way.
     */
    suspend fun autoScroll(edge: Float, max: Float, slop: Float) {
        while (dragged != null) {
            withFrameNanos { }
            val me = info() ?: continue
            val step = autoScrollStep(me.offset + offset, me.offset + offset + me.size, list.layoutInfo.viewportStartOffset, list.layoutInfo.viewportEndOffset, edge, max)
            val at = ids.indexOf(dragged)
            if (step == 0f || (if (step < 0) moved > -slop else moved < slop)) continue
            if ((step < 0 && at <= 0) || (step > 0 && at >= ids.lastIndex)) continue
            // The row's place in the list moves with the scroll; the offset keeps it under the finger.
            offset += list.scrollBy(step)
            swap()
        }
    }

    /** Lifts the dragged row over the others. */
    fun row(id: String): Modifier = if (dragged != id) Modifier else Modifier.zIndex(1f).graphicsLayer { translationY = offset }

    fun handle(id: String): Modifier = Modifier.pointerInput(this, id) {
        detectDragGestures(
            onDragStart = { start(id) },
            onDrag = { change, amount -> change.consume(); drag(amount.y) },
            onDragEnd = { end() },
            onDragCancel = { end() },
        )
    }
}

@Composable
internal fun rememberDragReorder(list: LazyListState): DragReorder {
    val state = remember(list) { DragReorder(list) }
    val density = LocalDensity.current
    // A row that went while it was held (a new split) takes its handle with it, so nothing else would end the drag.
    SideEffect { state.dragged?.let { if (state.ids.isNotEmpty() && it !in state.ids) state.end() } }
    LaunchedEffect(state.dragged) {
        if (state.dragged != null) {
            state.settle()
            with(density) { state.autoScroll(72.dp.toPx(), 14.dp.toPx(), 8.dp.toPx()) }
        }
    }
    return state
}
