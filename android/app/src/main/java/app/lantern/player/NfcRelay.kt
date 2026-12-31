package app.lantern.player

/*
 * Handing an original card on to the app it came with, and the Settings card that explains how to make Lantern the
 * app that opens when a card is tapped while Lantern is closed. No Android types, so it can be tested. Nothing here
 * sees more than a label, a link already checked by idFromCardLink, and what Android says about web links.
 */

/** The package of the app the original cards belong to. Only ever opened with an explicit intent for this package. */
const val ORIGINAL_APP_PACKAGE = "com.yotoplay.yoto"

/** The two hosts whose links Android must hand to Lantern; the www forms follow them. */
val NFC_MAIN_HOSTS = listOf("yoto.io", "share.yoto.co")

/** Android's DomainVerificationUserState.DOMAIN_STATE_SELECTED: the person chose this app for the host. */
const val DOMAIN_STATE_SELECTED_VALUE = 1

/** What the "isn't in your library" dialog offers. */
data class NfcUnknownChoices(val canLink: Boolean, val openIn: String?, val canAdd: Boolean = false) {
    /** False when there is nothing to offer, so the tap is only a notice. */
    val show get() = canAdd || canLink || openIn != null
}

fun nfcUnknownChoices(
    canLink: Boolean,
    mayRelay: Boolean,
    hasLink: Boolean,
    originalLabel: String?,
    original: Boolean = false,
    live: Boolean = false,
    mayAdd: Boolean = false,
): NfcUnknownChoices = NfcUnknownChoices(
    canLink,
    originalLabel?.takeIf { mayRelay && hasLink && it.isNotBlank() },
    canAdd = original && hasLink && mayRelay && live && mayAdd,
)

fun nfcOpenInLabel(appLabel: String) = "Open in $appLabel"

fun nfcRelayFailedNotice(appLabel: String) = "Couldn't open $appLabel"

/** What Android says about Lantern and the card hosts. */
fun lanternHandlesCardLinks(linkHandlingAllowed: Boolean, hostStates: Map<String, Int>): Boolean =
    linkHandlingAllowed && NFC_MAIN_HOSTS.all { hostStates[it] == DOMAIN_STATE_SELECTED_VALUE }

/** Whether the "while Lantern is closed" card is shown: a parent's Settings, on a phone with NFC, from Android 12. */
fun showCardOpeningSetting(parent: Boolean, hasNfc: Boolean, sdk: Int): Boolean = parent && hasNfc && sdk >= 31

enum class CardOpeningTarget { LANTERN, ORIGINAL }

data class CardOpeningButton(val target: CardOpeningTarget, val text: String)

data class CardOpeningUi(val title: String, val lines: List<String>, val buttons: List<CardOpeningButton>)

const val CARD_OPENING_TITLE = "Use your cards while Lantern is closed"

/**
 * The words and buttons of the card. [lanternSelected] is true when Android hands the card links to Lantern.
 * [otherLabel] is the other app's own label, or null when it isn't installed. From Android 17 ([sdk] 37) the system
 * asks before opening a card, which is said in either state.
 */
fun cardOpeningUi(lanternSelected: Boolean, otherLabel: String?, sdk: Int): CardOpeningUi {
    val asks = if (sdk >= 37) listOf("Android asks before opening a card.") else emptyList()
    val lanternButton = CardOpeningButton(CardOpeningTarget.LANTERN, "Settings for Lantern")
    if (lanternSelected) {
        return CardOpeningUi(CARD_OPENING_TITLE, listOf("On. Tapping a card opens Lantern.") + asks, listOf(lanternButton))
    }
    val lines = mutableListOf("Android decides which app opens when you tap a card. To choose Lantern:")
    val buttons = mutableListOf<CardOpeningButton>()
    if (otherLabel != null) {
        lines += "1. In $otherLabel, turn off Open supported links."
        lines += "2. In Lantern, turn on Open supported links, then tap Add link and choose them all."
        lines += "Cards Lantern doesn't have can still be opened in $otherLabel from Lantern."
        lines += "Turning this off in $otherLabel also stops its other web links opening there."
        buttons += CardOpeningButton(CardOpeningTarget.ORIGINAL, "Settings for $otherLabel")
    } else {
        lines += "1. In Lantern, turn on Open supported links, then tap Add link and choose them all."
    }
    buttons += lanternButton
    return CardOpeningUi(CARD_OPENING_TITLE, lines + asks, buttons)
}
