package app.lantern.player

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * The few cards that were started in this process, kept so the playback service knows the details a listening
 * report needs (title, tracks) without asking the server. Only the person who started a card sees it again, and
 * the list is emptied when somebody signs out. It holds a handful of cards, not the library.
 */
object PlaybackRegistry {
    private const val KEEP = 8
    private val lock = Any()
    private var owner: String? = null
    private val cards = LinkedHashMap<String, LanternCard>()

    /** Remembers [card] for [userId]. A different person starts the list over. */
    fun note(userId: String?, card: LanternCard) {
        if (userId == null) return
        synchronized(lock) {
            if (owner != userId) {
                cards.clear()
                owner = userId
            }
            cards.remove(card.slug)
            cards[card.slug] = card
            while (cards.size > KEEP) cards.remove(cards.keys.first())
        }
    }

    fun find(userId: String?, slug: String): LanternCard? = synchronized(lock) {
        if (userId == null || owner != userId) null else cards[slug]
    }

    fun clear() = synchronized(lock) {
        owner = null
        cards.clear()
    }
}

/**
 * Tells an open screen that the service stopped playback because the account is resting, so the rest screen
 * shows at once instead of at its next check. Nothing is replayed to a screen that opens later.
 */
object PlaybackRestSignal {
    private val flow = MutableSharedFlow<Rest>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val events: SharedFlow<Rest> get() = flow

    fun send(rest: Rest) {
        flow.tryEmit(rest)
    }
}
