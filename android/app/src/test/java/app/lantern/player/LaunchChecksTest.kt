package app.lantern.player

import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchChecksTest {
    private var time = 0L
    private var asked = 0

    private fun shared(keep: (Int) -> Boolean = { true }) = SharedAnswer(2_000L, keep) { time }

    private fun SharedAnswer<Int>.next(key: String = "k", fresh: Boolean = false, quick: Boolean = false) =
        get(key, fresh, quick) { ++asked }

    @Test fun aRecentAnswerIsUsedAgain() {
        val s = shared()
        assertEquals(1, s.next())
        time = 2_000
        assertEquals(1, s.next(quick = true))
        time = 2_001
        assertEquals(2, s.next())
    }

    @Test fun anotherKeyAChangeOrAFreshCheckAsksAgain() {
        val s = shared()
        assertEquals(1, s.next())
        assertEquals(2, s.next(key = "other person"))
        assertEquals(3, s.next())
        s.changed()
        assertEquals(4, s.next())
        assertEquals(5, s.next(fresh = true))
        assertEquals(5, s.next())
    }

    @Test fun refusalsAndFailuresAreNotReused() {
        val s = shared { false }
        assertEquals(1, s.next())
        assertEquals(2, s.next())
        val t = shared()
        assertThrows(IOException::class.java) { t.get("k") { throw IOException("no") } }
        assertEquals(3, t.next())
    }

    /** Starts a request that waits for [release], then calls [join] from another thread and returns both answers. */
    private fun together(s: SharedAnswer<Int>, quickFirst: Boolean = false, join: () -> Int, between: () -> Unit = {}): Pair<Int, Int> {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var first = 0
        var second = 0
        val a = thread { first = s.get("k", quick = quickFirst) { started.countDown(); release.await(); 100 } }
        started.await()
        between()
        val b = thread { second = join() }
        // Either it finishes on its own or it is waiting for the first.
        while (b.isAlive && b.state != Thread.State.WAITING) Thread.sleep(1)
        release.countDown()
        a.join()
        b.join()
        return first to second
    }

    @Test fun callersAtTheSameTimeShareOneRequest() {
        val s = shared()
        assertEquals(100 to 100, together(s, join = { s.next() }))
        assertEquals(0, asked)
    }

    @Test fun aRequestFromBeforeAChangeIsNotJoined() {
        val s = shared()
        assertEquals(100 to 1, together(s, join = { s.next() }, between = { s.changed() }))
    }

    @Test fun aPatientCallerDoesNotJoinAQuickRequest() {
        val s = shared()
        assertEquals(100 to 1, together(s, quickFirst = true, join = { s.next() }))
    }

    @Test fun retryOnlyAfterAQuickCheckThatDidNotConnect() {
        assertTrue(retryAfterQuickCheck(true, IOException(), offline = false))
        assertTrue(retryAfterQuickCheck(true, null, offline = true))
        assertFalse(retryAfterQuickCheck(true, IllegalStateException(), offline = false))
        assertFalse(retryAfterQuickCheck(true, null, offline = false))
        assertFalse(retryAfterQuickCheck(false, IOException(), offline = true))
    }

    @Test fun theFirstRulesAreNotAChange() {
        fun me(curated: Boolean) = MeInfo(false, emptyList(), null, childRules = ChildLimits(curated = curated))
        assertFalse(rulesChanged(null, me(true)))
        assertFalse(rulesChanged(me(true), me(true)))
        assertTrue(rulesChanged(me(false), me(true)))
    }

    @Test fun aCallThatGetsNoConnectionIsCancelled() {
        // Takes the TCP connection and never answers the TLS handshake.
        ServerSocket(0).use { server ->
            val client = OkHttpClient.Builder().eventListenerFactory(ConnectDeadline(200)).build()
            val start = System.nanoTime()
            assertThrows(IOException::class.java) {
                client.newCall(Request.Builder().url("https://127.0.0.1:${server.localPort}/").build()).execute()
            }
            assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 5)
        }
    }

    @Test fun aSlowAnswerOnAConnectionIsNotCancelled() {
        ServerSocket(0).use { server ->
            val answer = thread {
                server.accept().use {
                    it.getInputStream().read(ByteArray(4096))
                    Thread.sleep(600)
                    it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                }
            }
            val client = OkHttpClient.Builder().eventListenerFactory(ConnectDeadline(200)).build()
            client.newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}/").build()).execute().use {
                assertEquals("ok", it.body?.string())
            }
            answer.join()
        }
    }
}
