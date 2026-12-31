package app.lantern.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

const val LIBRARY_REFRESH_MS = 2 * 60_000L
/** A parent's right to add cards, while the Cards page is open. */
const val CARDS_ACCESS_REFRESH_MS = 30_000L
const val WAITING_CARDS_REFRESH_MS = 5 * 60_000L

/** Runs [block] each time the app comes to the front, then every [everyMs] until it leaves. */
@Composable
fun WhileOpen(vararg keys: Any?, everyMs: Long, block: suspend () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, *keys) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                block()
                delay(everyMs)
            }
        }
    }
}
