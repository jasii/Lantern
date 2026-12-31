package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OriginalCardLogicTest {
    @Test fun answers() {
        assertEquals(OriginalCardAnswer.Started("j1", "Ab123"), parseOriginalCardAnswer(mapOf("jobId" to "j1", "cardId" to "Ab123")))
        assertEquals(
            OriginalCardAnswer.Exists("Ab123", "moana", "Moana"),
            parseOriginalCardAnswer(mapOf("exists" to true, "cardId" to "Ab123", "slug" to "moana", "title" to "Moana")),
        )
        assertEquals(OriginalCardAnswer.Failed(ORIGINAL_CARD_ADD_FAILED), parseOriginalCardAnswer(emptyMap()))
    }

    @Test fun waitingForApproval() {
        assertEquals(
            OriginalCardAnswer.Waiting("abc", "sub1"),
            parseOriginalCardAnswer(mapOf("exists" to false, "cardId" to "abc", "status" to "waiting", "submissionId" to "sub1")),
        )
        assertEquals("Adding cards is turned off for your family", originalCardFailure(403, "Adding cards is turned off for your family"))
    }

    @Test fun failureWords() {
        assertEquals(CANT_REACH_TEXT, originalCardFailure(0, ""))
        assertEquals(ORIGINAL_CARD_NEEDS_UPDATE, originalCardFailure(404, "Not Found"))
        assertEquals(ORIGINAL_CARD_NEEDS_UPDATE, originalCardFailure(405, "Method Not Allowed"))
        assertEquals("Another one is running.", originalCardFailure(409, "Another one is running."))
        assertEquals("Not a card link.", originalCardFailure(400, "Not a card link."))
        assertEquals(ORIGINAL_CARD_ADD_FAILED, originalCardFailure(422, "[{\"input\":\"secret\"}]"))
    }

    @Test fun linkIsHandedOutOnceAndNotPrinted() {
        val pending = PendingCardLink("https://yoto.io/Ab123?sig=secret")
        assertEquals("PendingCardLink", pending.toString())
        assertEquals("https://yoto.io/Ab123?sig=secret", pending.take())
        assertNull(pending.take())
        assertEquals(
            "NfcFlowState(cardId=Ab123, startAtPicker=false, canLink=true)",
            NfcFlowState("Ab123", false, addLink = "https://yoto.io/Ab123?sig=secret").toString(),
        )
    }

    @Test fun slugOnlyWhenFinishedAndCreated() {
        fun job(status: String, line: String) = ImportJob(
            "j", "", status, 2, 1, JobCounts(0, 0, 0), listOf(JobResult("Ab123", "Moana", line, "moana", null, null)),
            emptyList(), null, emptyList(), "original",
        )
        assertEquals("moana", originalCardSlug(job("done", "created")))
        assertNull(originalCardSlug(job("running", "created")))
        assertNull(originalCardSlug(job("done", "error")))
    }
}
