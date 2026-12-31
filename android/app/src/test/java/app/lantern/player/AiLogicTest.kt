package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AiLogicTest {
    private fun known(ready: Boolean, problem: String = "", setup: AiSetupPage = AiSetupPage.TEXT) =
        AiStatus.Known(mapOf(AiFeature.TEXT to AiFeatureStatus(ready, problem, setup)))

    @Test fun onlyTheAdminHasAi() {
        assertEquals(AiState.NONE, aiFor(AiFeature.TEXT, admin = false, status = known(true)).state)
        assertEquals(AiState.READY, aiFor(AiFeature.TEXT, admin = true, status = known(true)).state)
    }

    @Test fun waitsForTheStatusAndTriesWhenItCannotBeAsked() {
        assertEquals(AiState.LOADING, aiFor(AiFeature.TEXT, true, AiStatus.Loading).state)
        assertEquals(AiState.READY, aiFor(AiFeature.TEXT, true, AiStatus.Unknown).state)
        assertEquals(AiState.READY, aiFor(AiFeature.PICTURES, true, known(false)).state)
    }

    @Test fun anUnreadyFeatureLeadsToItsSettings() {
        val plain = aiFor(AiFeature.TEXT, true, known(false))
        assertEquals(Ai(AiState.OFF), plain)
        assertEquals("Set up AI", plain.linkText)
        assertEquals("Add a key first", aiBlockedText(plain, "Add a key first"))
        val broken = aiFor(AiFeature.TEXT, true, known(false, "No such model", AiSetupPage.PICTURES))
        assertEquals("Fix AI setup", broken.linkText)
        assertEquals(AiSetupPage.PICTURES, broken.page)
        assertEquals("No such model", aiBlockedText(broken, "Add a key first"))
        assertEquals("", aiBlockedText(Ai(AiState.READY), "Add a key first"))
    }

    @Test fun modelNotes() {
        val all = AiAbilities(text = true, pictures = true, listens = true)
        assertEquals("", textModelNote("openai", null))
        assertEquals("", textModelNote("openai", all.copy(text = null)))
        assertEquals("This model can't answer in text. Choose another one.", textModelNote("openai", all.copy(text = false)))
        assertEquals("Can suggest collections and card details, and name tracks from the audio.", textModelNote("gemini", all))
        assertEquals("Can suggest collections and card details. Can't name tracks from the audio.", textModelNote("openrouter", all))
        assertEquals("Can make pictures.", pictureModelNote(all))
        assertEquals("This model can't make pictures. Choose another one.", pictureModelNote(all.copy(pictures = false)))
        assertEquals("", pictureModelNote(all.copy(pictures = null)))
    }

    @Test fun abilitiesOfTheChosenModel() {
        val listed = AiAbilities(true, false, false)
        val kept = AiAbilities(true, true, true)
        val list = AiModels(listOf("a"), "", mapOf("a" to listed))
        val defaults = mapOf("openai" to "a", "gemini" to "g")
        assertEquals(listed, chosenAbilities("openai", "", list, "gemini", "", kept, defaults))
        assertEquals(kept, chosenAbilities("gemini", " ", null, "gemini", "g", kept, defaults))
        assertNull(chosenAbilities("gemini", "other", null, "gemini", "g", kept, defaults))
    }

    @Test fun modelMenu() {
        assertEquals(listOf("" to "Default (a)", "old" to "old", "a" to "a"), modelChoices("old", listOf("a"), "a"))
        assertEquals(listOf("" to "Choose a model", "a" to "a"), modelChoices("a", listOf("a"), ""))
    }

    @Test fun modelHints() {
        assertEquals("Loading the models…", modelHint(true, "", asked = true, mustType = false, note = "n"))
        assertEquals("Could not list the models. Bad key", modelHint(false, "Bad key", asked = true, mustType = false, note = "n"))
        assertEquals("Add your key and save to see every model.", modelHint(false, "", asked = false, mustType = false, note = "n"))
        assertEquals("n", modelHint(false, "", asked = false, mustType = true, note = "n"))
    }

    @Test fun savedLine() {
        assertEquals("Saved.", aiSavedText("", ""))
        assertEquals("Saved. Not checked.", aiSavedText("", "Not checked."))
        assertEquals("Saved, but it won't work yet.", aiSavedText("Bad", "Not checked."))
    }
}
