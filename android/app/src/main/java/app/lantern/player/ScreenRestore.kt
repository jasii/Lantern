package app.lantern.player

/** Which full screens are open on the phone, plus the open card's slug. Small on purpose: it is saved across recreation. */
data class OpenScreens(
    val settings: Boolean = false,
    val family: Boolean = false,
    val admin: Boolean = false,
    val cards: Boolean = false,
    val cardSlug: String? = null,
)

/**
 * What stays open after the activity is rebuilt (rotation, text size, theme). Nothing survives a different
 * person, or a missing one. A locked phone or a child never gets an adult screen back, and the server admin
 * pages need the server admin flag, and Cards the right to add cards.
 */
fun restoredScreens(
    saved: OpenScreens,
    owner: String?,
    userId: String?,
    role: String?,
    kidLocked: Boolean,
    serverAdmin: Boolean,
    addCards: String? = null,
): OpenScreens {
    if (userId == null || owner != userId) return OpenScreens()
    val adult = canManageFamily(role) && !kidLocked
    return OpenScreens(
        settings = saved.settings,
        family = saved.family && adult,
        admin = saved.admin && adult && serverAdmin,
        cards = saved.cards && mayAddCards(serverAdmin, adult, addCards),
        cardSlug = saved.cardSlug,
    )
}

/** The open card: from the loaded library, else the one that is playing, else nothing yet. */
fun resolveSelectedCard(slug: String?, library: List<LanternCard>, playing: LanternCard?): LanternCard? {
    if (slug == null) return null
    return library.firstOrNull { it.slug == slug } ?: playing?.takeIf { it.slug == slug }
}

/** The card slug in a player media id ("slug:track"), or null when there is none. */
fun slugOfMediaId(mediaId: String?): String? =
    mediaId?.substringBeforeLast(':', "")?.takeIf { it.isNotEmpty() }
