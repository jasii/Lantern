package app.lantern.player

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorMessagesTest {
    @Test fun lostConnectionsGetOneSentence() {
        assertEquals(CANT_REACH_TEXT, friendlyError(ConnectException("Failed to connect to /10.0.2.2:8099")))
        assertEquals(CANT_REACH_TEXT, friendlyError(UnknownHostException("Unable to resolve host \"lantern\"")))
        assertEquals(CANT_REACH_TEXT, friendlyError(SSLHandshakeException("handshake failed")))
        assertEquals(CANT_REACH_TEXT, friendlyError(IOException("unexpected end of stream")))
        // What a launch check that gave up on connecting fails with.
        assertEquals(CANT_REACH_TEXT, friendlyError(java.net.SocketException("Socket closed")))
        assertEquals(CANT_REACH_TEXT, friendlyError(IOException("Canceled")))
        assertEquals(CANT_REACH_TEXT, friendlyError(ApiStatusError(0, "", "No answer from the server")))
    }

    @Test fun plainExceptionsCarryingNetworkTextAreCaughtToo() {
        assertEquals(CANT_REACH_TEXT, friendlyError(IllegalStateException("Failed to connect to /10.0.2.2:8099")))
        assertEquals(TOO_SLOW_TEXT, friendlyError(IllegalStateException("timeout")))
    }

    @Test fun timeoutsGetTheirOwnSentence() {
        assertEquals(TOO_SLOW_TEXT, friendlyError(SocketTimeoutException("timeout")))
        assertEquals(TOO_SLOW_TEXT, friendlyError(IOException("Read timed out")))
    }

    @Test fun serverSentencesPassThrough() {
        assertEquals("That current password is not right.", friendlyError(IllegalStateException("That current password is not right.")))
        assertEquals("Needs 4 to 8 digits.", friendlyError(ApiStatusError(400, "Needs 4 to 8 digits.", "Needs 4 to 8 digits.")))
        assertEquals("Not on your shelf", friendlyError(FamilyException(403, "Not on your shelf")))
    }

    @Test fun bareStatusesBecomeSentences() {
        assertEquals(httpStatusText(500), friendlyError(IllegalStateException("Failed (500)")))
        assertEquals(httpStatusText(503), friendlyError(IllegalStateException("Library fetch failed (503)")))
        assertEquals(httpStatusText(404), friendlyError(ApiStatusError(404, "", "")))
        assertTrue(httpStatusText(500).startsWith("Lantern ran into a problem"))
        assertEquals("Too many tries. Wait a moment and try again.", httpStatusText(429))
    }

    @Test fun sessionAndFallback() {
        assertEquals("You were signed out. Sign in again.", friendlyError(SessionExpired()))
        assertEquals("Couldn't save", friendlyError(IllegalStateException(""), "Couldn't save"))
        assertEquals("Couldn't save", friendlyError(null, "Couldn't save"))
    }

    @Test fun cancellationIsNeverShownAsText() {
        assertEquals("fallback", friendlyError(CancellationException("job was cancelled"), "fallback"))
    }

    @Test fun appWrittenIoSentencesAreKept() {
        assertEquals("Couldn't read the file", friendlyError(IOException("Couldn't read the file")))
    }

    @Test fun connectionProblemFlag() {
        assertTrue(isConnectionProblem(ConnectException("Failed to connect")))
        assertFalse(isConnectionProblem(IllegalStateException("Needs 4 to 8 digits.")))
    }
}
