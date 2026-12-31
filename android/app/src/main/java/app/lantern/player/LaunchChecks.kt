package app.lantern.player

import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener

/*
 * The first checks of a launch or profile choice: they give up on connecting early, and calls for the same answer
 * share one request. Without Android types so it can be tested.
 */

/** How long a first check may spend getting a connection. */
const val LAUNCH_CONNECT_MS = 4_000L

/** How long an answer of /api/auth/me may be used again. */
const val ME_REUSE_MS = 2_000L

/**
 * Cancels a call that has no connection after [ms]. OkHttp's connect timeout is for each address of the server,
 * so it alone does not bound the wait; this covers all of them, the name lookup included. A cancelled call fails
 * with an [IOException], like any other that could not connect.
 */
class ConnectDeadline(private val ms: Long) : EventListener.Factory {
    private companion object {
        val timer = ScheduledThreadPoolExecutor(1) { Thread(it, "connect-deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    }

    override fun create(call: Call): EventListener = object : EventListener() {
        private var pending: java.util.concurrent.ScheduledFuture<*>? = null

        private fun done() {
            pending?.cancel(false)
        }

        override fun callStart(call: Call) {
            pending = timer.schedule({ call.cancel() }, ms, TimeUnit.MILLISECONDS)
        }

        override fun connectionAcquired(call: Call, connection: Connection) = done()
        override fun callEnd(call: Call) = done()
        override fun callFailed(call: Call, ioe: IOException) = done()
    }
}

/** Whether a quick check that did not get through is tried once more, with the usual timeouts. */
fun retryAfterQuickCheck(quick: Boolean, failure: Throwable?, offline: Boolean): Boolean =
    quick && (failure is IOException || offline)

/** Whether a child's rules differ from the ones already known. The first answer is not a change. */
fun rulesChanged(known: MeInfo?, fresh: MeInfo): Boolean = known != null && known.childRules != fresh.childRules

/**
 * One request's answer for everyone who asks at about the same time. Callers join a request in flight, and an answer
 * accepted by [keep] is used again for [keepMs]. Nothing is shared across another key or a [changed] call. The
 * calls block, so cancelling a waiting coroutine does not cancel the request the others wait for.
 */
class SharedAnswer<T>(
    private val keepMs: Long,
    private val keep: (T) -> Boolean,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Flight<T>(val key: Any, val changes: Int, val quick: Boolean) {
        lateinit var task: FutureTask<T>
        @Volatile var keptAt: Long? = null
    }

    private val changes = AtomicInteger()
    private var last: Flight<T>? = null

    /** Something may have changed on the server: earlier requests answer only those already waiting. */
    fun changed() {
        changes.incrementAndGet()
    }

    private fun usable(f: Flight<T>, key: Any, quick: Boolean): Boolean {
        if (f.key != key || f.changes != changes.get()) return false
        // A request in flight is only joined by callers as patient as the one who made it.
        if (!f.task.isDone) return f.quick == quick
        val at = f.keptAt ?: return false
        return now() - at <= keepMs
    }

    /** [fresh] always asks again; [quick] says [ask] gives up early. */
    fun get(key: Any, fresh: Boolean = false, quick: Boolean = false, ask: () -> T): T {
        var mine = false
        val flight = synchronized(this) {
            last?.takeIf { !fresh && usable(it, key, quick) } ?: Flight<T>(key, changes.get(), quick).also { f ->
                f.task = FutureTask { ask().also { if (keep(it)) f.keptAt = now() } }
                last = f
                mine = true
            }
        }
        if (mine) flight.task.run()
        return try {
            flight.task.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }
}
