package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenRestoreTest {
    private val open = OpenScreens(settings = true, family = true, admin = true, cards = true, cardSlug = "bear")

    @Test fun sameAdultKeepsEverything() {
        assertEquals(open, restoredScreens(open, "a", "a", "owner", kidLocked = false, serverAdmin = true))
    }

    @Test fun differentOrMissingUserFallsBackToTheLibrary() {
        assertEquals(OpenScreens(), restoredScreens(open, "a", "b", "owner", false, true))
        assertEquals(OpenScreens(), restoredScreens(open, "a", null, null, false, true))
        assertEquals(OpenScreens(), restoredScreens(open, null, "a", "owner", false, true))
    }

    @Test fun aChildOrLockedPhoneNeverGetsAnAdultScreen() {
        val kid = restoredScreens(open, "k", "k", "kid", kidLocked = false, serverAdmin = false)
        assertEquals(OpenScreens(settings = true, cardSlug = "bear"), kid)
        val locked = restoredScreens(open, "a", "a", "owner", kidLocked = true, serverAdmin = true)
        assertEquals(OpenScreens(settings = true, cardSlug = "bear"), locked)
    }

    @Test fun serverAdminPagesNeedTheFlag() {
        val r = restoredScreens(open, "a", "a", "parent", kidLocked = false, serverAdmin = false)
        assertEquals(OpenScreens(settings = true, family = true, cardSlug = "bear"), r)
    }

    @Test fun cardResolvesFromTheLibraryThenFromWhatPlays() {
        val bear = card("bear")
        val owl = card("owl")
        assertEquals(bear, resolveSelectedCard("bear", listOf(owl, bear), null))
        assertEquals(owl, resolveSelectedCard("owl", emptyList(), owl))
        assertNull(resolveSelectedCard("owl", listOf(bear), bear))
        assertNull(resolveSelectedCard(null, listOf(bear), bear))
    }

    @Test fun slugComesFromTheMediaId() {
        assertEquals("bear", slugOfMediaId("bear:3"))
        assertEquals("a:b", slugOfMediaId("a:b:2"))
        assertNull(slugOfMediaId("nocolon"))
        assertNull(slugOfMediaId(null))
    }

    private fun card(slug: String) = LanternCard(
        slug = slug, archiveName = "", archiveSize = 0, title = slug, author = "", cardId = "", category = "", languages = "",
        description = "", coverUrl = null, tracks = emptyList(),
    )
}
