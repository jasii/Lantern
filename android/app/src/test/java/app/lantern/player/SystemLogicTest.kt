package app.lantern.player

import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemLogicTest {
    private fun ai(provider: String = "openai", hasKey: Boolean = true, defaults: Map<String, String> = mapOf("openai" to "gpt-x")) =
        AiSettings(provider, "", "", false, "", hasKey, "abcd", defaults)

    private fun image(provider: String = "openai", hasKey: Boolean = false, borrowed: Boolean = false, ready: Boolean = false) =
        ImageSettings(provider, "", "", "style", "img-default", mapOf("gemini" to "gem-img"), hasKey, "wxyz", borrowed, ready)

    @Test fun aiKeyHints() {
        assertEquals("Saved, ends in abcd", aiKeyHint(ai(), "openai"))
        // A saved key only belongs to the provider it was entered for.
        assertEquals("Paste API key", aiKeyHint(ai(), "gemini"))
        assertEquals("Optional", aiKeyHint(ai(), "custom"))
        assertEquals("Optional", aiKeyHint(null, "custom"))
        assertEquals("Paste API key", aiKeyHint(ai(hasKey = false), "openai"))
        assertEquals("Paste API key", aiKeyHint(null, "anthropic"))
    }

    @Test fun imageKeyHints() {
        assertEquals("Saved, ends in wxyz", imageKeyHint(image(hasKey = true), "openai"))
        assertEquals("Using the same key as the AI assistant", imageKeyHint(image(borrowed = true), "openai"))
        assertEquals("Paste API key", imageKeyHint(image(borrowed = true), "gemini"))
        assertEquals("Paste API key", imageKeyHint(null, "openai"))
    }

    @Test fun providerLabels() {
        assertEquals("Google Gemini", providerLabel(AI_PROVIDERS, "gemini"))
        assertEquals("Off", providerLabel(IMAGE_PROVIDERS, ""))
        assertEquals("mystery", providerLabel(AI_PROVIDERS, "mystery"))
    }

    @Test fun aiRequestKeepsTheSavedKeyWhenNothingTyped() {
        val r = aiSaveRequest("openai", " gpt ", "http://x", true, "rules", "   ", false)
        assertNull(r.apiKey)
        assertEquals("gpt", r.model)
        // The base URL only goes with a custom provider.
        assertEquals("", r.baseUrl)
        assertEquals("http://x/v1", aiSaveRequest("custom", "", " http://x/v1 ", false, "", "", false).baseUrl)
        assertEquals("sk-1", aiSaveRequest("openai", "", "", false, "", " sk-1 ", false).apiKey)
        assertTrue(aiSaveRequest("openai", "", "", false, "", "", true).clearKey)
    }

    @Test fun requestsNeverPrintTheKey() {
        val a = aiSaveRequest("openai", "m", "", true, "", "sk-secret-123", false)
        val i = imageSaveRequest("openai", "m", "s", "sk-secret-123", false)
        assertFalse(a.toString().contains("secret"))
        assertFalse(i.toString().contains("secret"))
        assertTrue(a.toString().contains("keyTyped=true"))
    }

    @Test fun imageRequest() {
        val r = imageSaveRequest("", " m ", "style", "", false)
        assertEquals("", r.provider)
        assertEquals("m", r.model)
        assertNull(r.apiKey)
    }

    @Test fun imageReady() {
        assertEquals("Saved.", imageReadyHint(image(), true, "Saved."))
        assertEquals("Not ready yet: add a key.", imageReadyHint(image(ready = false), true, ""))
        assertEquals("", imageReadyHint(image(ready = true), true, ""))
        assertEquals("", imageReadyHint(image(ready = false), false, ""))
        assertEquals("", imageReadyHint(null, true, ""))
    }

    @Test fun libraryRefresh() {
        assertEquals("No new books. 12 books in the library.", libraryRefreshText(12, 0, 0))
        assertEquals("1 book added, 2 books removed. 5 books in the library.", libraryRefreshText(5, 1, 2))
        assertEquals("1 book added. 1 book in the library.", libraryRefreshText(1, 1, 0))
    }

    @Test fun libraryDiffBySlug() {
        assertEquals(1 to 2, libraryDiff(listOf("a", "b", "c"), listOf("c", "d")))
        assertEquals(0 to 0, libraryDiff(listOf("a"), listOf("a")))
    }

    @Test fun deviceLines() {
        val zone = TimeZone.getTimeZone("UTC")
        val d = FamilyDevice("1", "Kitchen", 1_767_225_600.0, null, null, false)
        assertEquals("Kitchen", deviceTitle(d))
        assertEquals("Kitchen (this device)", deviceTitle(d.copy(current = true)))
        val now = 1_767_571_200_000L // Jan 5, 2026
        assertEquals("Not used yet, added Jan 1", deviceDetail(d, now, zone, Locale.US))
        assertEquals("Not used yet, added Jan 1", deviceDetail(d.copy(lastUsedAt = 0.0), now, zone, Locale.US))
        assertEquals("Used Jan 2, added Jan 1", deviceDetail(d.copy(lastUsedAt = 1_767_312_000.0), now, zone, Locale.US))
    }

    @Test fun dayAgoNamesTheDay() {
        val zone = TimeZone.getTimeZone("UTC")
        val now = 1_767_225_600_000L // Jan 1, 2026, 00:00
        assertEquals("today", dayAgoText(1_767_225_600.0, now, zone, Locale.US))
        // The day counts, not the hours between, also over New Year.
        assertEquals("yesterday", dayAgoText(1_767_225_599.0, now, zone, Locale.US))
        assertEquals("Dec 30, 2025", dayAgoText(1_767_052_800.0, now, zone, Locale.US))
    }

    @Test fun devicesGroupByWhoAddedThem() {
        fun d(id: String, by: String?, used: Double?, current: Boolean = false) = FamilyDevice(id, "TV", 100.0, used, by, current)
        val groups = deviceGroups(listOf(d("1", "Sam", 500.0), d("2", "Ana", 900.0), d("3", "Sam", 700.0), d("4", " ", null), d("5", null, 200.0)))
        assertEquals(listOf("Ana", "Sam", "Unknown"), groups.map { it.who })
        assertEquals(listOf("3", "1"), groups[1].devices.map { it.id })
        assertEquals(listOf("5", "4"), groups[2].devices.map { it.id })
        // The device in hand leads, with its group, whatever was used last.
        val mine = deviceGroups(listOf(d("1", "Sam", 500.0, current = true), d("2", "Ana", 900.0), d("3", "Sam", 700.0)))
        assertEquals(listOf("Sam", "Ana"), mine.map { it.who })
        assertEquals("1", mine[0].devices.first().id)
        assertTrue(deviceGroups(emptyList()).isEmpty())
    }

    @Test fun longListsStartShort() {
        fun list(n: Int) = List(n) { FamilyDevice("$it", "TV", 1.0, null, null, false) }
        assertEquals(6, shortList(list(6)).size)
        assertEquals(listOf("0", "1", "2", "3", "4"), shortList(list(7)).map { it.id })
    }

    @Test fun deviceGroupLine() {
        val zone = TimeZone.getTimeZone("UTC")
        val now = 1_767_571_200_000L
        val d = FamilyDevice("1", "TV", 1_767_225_600.0, null, "Sam", false)
        assertEquals("1 device, not used yet", deviceGroupDetail(DeviceGroup("Sam", listOf(d)), now, zone, Locale.US))
        val used = DeviceGroup("Sam", listOf(d, d.copy(id = "2", lastUsedAt = 1_767_312_000.0, current = true)))
        assertEquals("2 devices, last used Jan 2. Includes this one.", deviceGroupDetail(used, now, zone, Locale.US))
    }

    @Test fun assistantLinesOnTheSystemPage() {
        val name = providerLabel(AI_PROVIDERS, "openai")
        assertEquals("", aiSummary(null))
        assertEquals("Not set up", aiSummary(ai(hasKey = false)))
        assertEquals("$name · Suggests when asked", aiSummary(ai()))
        assertEquals("$name · Suggests automatically", aiSummary(ai().copy(enabled = true)))
        assertEquals("$name · Needs attention", aiSummary(ai().copy(problem = "No such model")))
        assertEquals("Off", imageSummary(image(provider = "")))
        assertEquals("OpenAI · Needs a key", imageSummary(image()))
        assertEquals("OpenAI · Needs attention", imageSummary(image().copy(problem = "No such model")))
        assertEquals("OpenAI", imageSummary(image(ready = true)))
    }

    @Test fun savedPictureLine() {
        assertEquals("Saved. Add a key to make pictures.", imageSavedText(image()))
        assertEquals("Saved.", imageSavedText(image(ready = true)))
        assertEquals("Saved.", imageSavedText(image(provider = "")))
        assertEquals("Saved, but it won't work yet.", imageSavedText(image().copy(problem = "No such model")))
    }

    @Test fun systemTabIsAdminOnlyBeforeServer() {
        assertTrue(FamilyTab.ADMIN_SYSTEM.isAdminTab)
        val tabs = familyTabs("owner", true)
        assertTrue(FamilyTab.ADMIN_SYSTEM in tabs)
        assertEquals(tabs.indexOf(FamilyTab.SERVER) - 1, tabs.indexOf(FamilyTab.ADMIN_SYSTEM))
        assertFalse(FamilyTab.ADMIN_SYSTEM in familyTabs("owner", false))
        assertFalse(FamilyTab.ADMIN_SYSTEM in familyTabs("parent", false))
    }
}
