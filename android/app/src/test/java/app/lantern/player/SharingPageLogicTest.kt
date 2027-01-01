package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharingPageLogicTest {
    private val collections = listOf(ShareCollection("a", "Bedtime", 3), ShareCollection("b", "Songs", 5), ShareCollection("c", "Bed songs", 1))
    private val cards = listOf(CollectionBook("one", "Moon Tale", "Ann Lee", null), CollectionBook("two", "Sun Tale", "", null))

    @Test fun pickedOnesComeFirstAndKeepTheirOrder() {
        assertEquals(listOf("b", "c", "a"), pickedFirst(collections) { it.key != "a" }.map { it.key })
        assertEquals(collections, pickedFirst(collections) { false })
    }

    @Test fun searchMatchesNamesTitlesAndAuthors() {
        assertEquals(listOf("a", "c"), collectionsMatching(collections, " bed ").map { it.key })
        assertEquals(collections, collectionsMatching(collections, " "))
        assertEquals(listOf("one"), cardsMatching(cards, "lee").map { it.slug })
        assertEquals(cards, cardsMatching(cards, "TALE"))
    }

    @Test fun emptyListSaysWhy() {
        assertEquals("Nothing matches your search.", shareEmptyText("x", collections = true))
        assertEquals("No collections yet.", shareEmptyText(" ", collections = true))
        assertEquals("No cards yet.", shareEmptyText("", collections = false))
    }

    private fun account(id: String) = ServerAccount(
        id, id, "parent", true, false, 85, null, null, null, false, null, null, 0.0, null, null, null, 0, 0.0, 0, emptyList(),
    )
    private fun family(id: String, name: String) = AdminHousehold(id, name, null, 1, 0, 0.0)
    private fun group(family: AdminHousehold?, vararg ids: String) = FamilyGroup(family, ids.map { account(it) })

    @Test fun findsTheFamilyOfThePersonWhenNamesRepeat() {
        val groups = listOf(group(family("h1", "Smith"), "ann", "bob"), group(family("h2", "Jones")), group(family("h3", "Smith"), "cy"), group(null, "dee"))
        assertEquals(1, familyRow(groups, FamilyTarget("Smith", "ann"), before = 1))
        assertEquals(5, familyRow(groups, FamilyTarget("Smith", "cy"), before = 1))
        assertEquals(6, familyRow(groups, FamilyTarget("Jones", "cy"), before = 3))
        assertNull(familyRow(groups, FamilyTarget("Gone", "ann"), before = 1))
    }
}
