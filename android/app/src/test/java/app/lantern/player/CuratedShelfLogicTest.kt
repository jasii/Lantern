package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CuratedShelfLogicTest {
    private val mia = CuratedChild("1", "Mia", slugs = setOf("a"))
    private val sam = CuratedChild("2", "Sam")

    private fun shelves(vararg children: CuratedChild) = CuratedShelves().loaded(children.toList())

    private fun CuratedShelves.slugs(id: String) = children.first { it.id == id }.slugs

    @Test fun buttonLabel() {
        assertNull(shelfButtonLabel(emptyList(), "a"))
        assertEquals("Remove from Mia's shelf", shelfButtonLabel(listOf(mia), "a"))
        assertEquals("Add to Mia's shelf", shelfButtonLabel(listOf(mia), "b"))
        assertEquals("Add to a child's shelf", shelfButtonLabel(listOf(mia, sam), "a"))
    }

    @Test fun onShelfForAnyChild() {
        assertTrue(onAnyShelf(listOf(sam, mia), "a"))
        assertFalse(onAnyShelf(listOf(sam, mia), "b"))
        assertFalse(onAnyShelf(emptyList(), "a"))
    }

    @Test fun doneWording() {
        assertEquals("Added to Mia's shelf", shelfDoneText("Mia", true))
        assertEquals("Removed from Mia's shelf", shelfDoneText("Mia", false))
    }

    @Test fun toggleShowsAtOnceAndIgnoresASecondTap() {
        val state = shelves(mia, sam).begin("1", "b")!!
        assertEquals(setOf("a", "b"), state.slugs("1"))
        assertEquals(emptySet<String>(), state.slugs("2"))
        assertNull(state.begin("1", "b"))
        // Another child or another book is not held up.
        assertEquals(setOf("b"), state.begin("2", "b")!!.slugs("2"))
        assertEquals(setOf("b"), state.begin("1", "a")!!.slugs("1"))
        assertNull(state.begin("9", "b"))
    }

    @Test fun failureRollsBackOnlyThatBook() {
        val state = shelves(mia).begin("1", "a")!!.begin("1", "b")!!.failed("1", "a")
        assertEquals(setOf("a", "b"), state.slugs("1"))
        assertEquals(mapOf(ShelfPick("1", "b") to true), state.pending)
    }

    @Test fun answerKeepsOtherChangesStillOnTheirWay() {
        val state = shelves(mia).begin("1", "b")!!.begin("1", "a")!!.succeeded("1", "b", listOf("a", "b", "c"))
        // "a" is still being taken off.
        assertEquals(setOf("b", "c"), state.slugs("1"))
        assertEquals(1, state.settled)
    }

    @Test fun reloadKeepsChangesStillOnTheirWay() {
        val state = shelves(mia).begin("1", "b")!!.loaded(listOf(mia, sam))
        assertEquals(setOf("a", "b"), state.slugs("1"))
    }

    @Test fun clearingDropsEverythingAndMarksLateAnswers() {
        val before = shelves(mia).begin("1", "b")!!
        val after = before.cleared()
        assertTrue(after.children.isEmpty())
        assertTrue(after.pending.isEmpty())
        assertEquals(before.generation + 1, after.generation)
    }
}
