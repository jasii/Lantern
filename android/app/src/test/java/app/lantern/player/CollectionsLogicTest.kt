package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionsLogicTest {
    private fun book(slug: String, title: String = slug, author: String = "") = CollectionBook(slug, title, author, null)
    private fun col(key: String, hidden: Boolean = false) = AdminCollection(key, "C$key", "manual", hidden, emptyList(), emptyList(), null, false)

    @Test fun sourceLabels() {
        assertEquals("Auto", collectionSourceLabel("auto"))
        assertEquals("Edited", collectionSourceLabel("auto_override"))
        assertEquals("Custom", collectionSourceLabel("manual"))
    }

    @Test fun hiddenSplit() {
        val (shown, hidden) = splitCollections(listOf(col("1"), col("2", hidden = true), col("3")))
        assertEquals(listOf("1", "3"), shown.map { it.key })
        assertEquals(listOf("2"), hidden.map { it.key })
    }

    @Test fun names() {
        assertEquals("Bedtime", cleanCollectionName("  Bedtime "))
        assertNull(cleanCollectionName("   "))
        assertNull(cleanCollectionName("x".repeat(COLLECTION_NAME_MAX + 1)))
        assertEquals(COLLECTION_NAME_MAX, cleanCollectionName("x".repeat(COLLECTION_NAME_MAX))?.length)
    }

    @Test fun addable() {
        val lib = listOf(book("a", "Bear Tales", "Ann"), book("b", "Moon", "Bo"), book("c", "Bear Night", "Cy"))
        assertEquals(listOf("b", "c"), addableBooks(lib, listOf("a"), "").map { it.slug })
        assertEquals(listOf("c"), addableBooks(lib, listOf("a"), " BEAR ").map { it.slug })
        assertEquals(listOf("b"), addableBooks(lib, emptyList(), "bo").map { it.slug })
    }

    @Test fun picking() {
        assertEquals(setOf("a"), toggled(emptySet(), "a"))
        assertEquals(emptySet<String>(), toggled(setOf("a"), "a"))
        assertEquals(listOf("a", "b", "c"), slugsWithAdded(listOf("a", "b"), setOf("b", "c")))
    }

    @Test fun suggestionCards() {
        val s = CollectionSuggestion(1, "new_collection", "N", "", listOf(book("a"), book("b"), book("c")))
        assertEquals(listOf("a", "c"), suggestionSlugs(s, setOf("b")))
        assertTrue(suggestionSlugs(s, setOf("a", "b", "c")).isEmpty())
    }

    @Test fun aiMessage() {
        assertEquals("Still working.", askAiMessage("Still working.", null))
        assertEquals("1 new suggestion.", askAiMessage(null, 1))
        assertEquals("3 new suggestions.", askAiMessage("", 3))
        assertEquals("No new suggestions.", askAiMessage(null, 0))
        assertEquals("No new suggestions.", askAiMessage(null, null))
    }

    @Test fun tabBadge() {
        assertEquals("Collections", adminTabLabel(FamilyTab.ADMIN_COLLECTIONS, 0))
        assertEquals("Collections (4)", adminTabLabel(FamilyTab.ADMIN_COLLECTIONS, 4))
        assertEquals("Library", adminTabLabel(FamilyTab.ADMIN_LIBRARY, 4))
    }

    @Test fun listeningPeople() {
        val kids = listOf(Profile("k1", "Mia"), Profile("k2", "Leo"))
        assertEquals(listOf("me" to "You", "k1" to "Mia", "k2" to "Leo"), listeningPeople("me", kids).map { it.id to it.name })
        assertEquals("k2", listeningPick("k2", "me", kids))
        assertEquals("me", listeningPick("gone", "me", kids))
        assertEquals("me", listeningPick("me", "me", emptyList()))
    }

    @Test fun listeningTabOrder() {
        val tabs = familyTabs("owner", false)
        assertEquals(FamilyTab.APPROVALS, tabs[tabs.indexOf(FamilyTab.LISTENING) - 1])
        assertEquals(FamilyTab.ACCOUNT, tabs[tabs.indexOf(FamilyTab.LISTENING) + 1])
        assertTrue(FamilyTab.LISTENING in familyTabs("parent", false))
        assertTrue(FamilyTab.ADMIN_COLLECTIONS in familyTabs(null, true))
        assertTrue(FamilyTab.ADMIN_COLLECTIONS !in familyTabs("owner", false))
    }
}
