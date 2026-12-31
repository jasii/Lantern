package app.lantern.player

/** Which rows the Settings page shows, in eight groups: Appearance, Listening, Screen-free mode, Books and cards, This device, Account, Support Lantern and About Lantern. */
data class SettingsLayout(
    val theme: Boolean,
    val speed: Boolean,
    val autoplay: Boolean,
    val evenVolume: Boolean,
    val recap: Boolean,
    val downloads: Boolean,
    val autoOpen: Boolean,
    val household: Boolean,
    val refresh: Boolean,
    val updates: Boolean,
    val switchProfile: Boolean,
    val signOut: Boolean,
    val version: Boolean,
    /** The "Use Lantern in the car" help card: phones only, adults only. */
    val car: Boolean = false,
    /** The "Linked cards" card and its switch: adults only, whether or not the phone reads NFC. */
    val nfcLinks: Boolean = false,
    /** Starts the black screen-free player: anyone unlocked, children too. */
    val screenFree: Boolean = false,
    /** The switch for its green books button: adults only. */
    val screenFreeGreen: Boolean = false,
    /** The Ko-fi link: adults only. */
    val tip: Boolean = false,
    /** The open source licenses page: adults only. */
    val licenses: Boolean = false,
) {
    val hasListening get() = speed || autoplay || evenVolume || recap
    val hasDevice get() = car || autoOpen || updates
    val hasAccount get() = switchProfile || signOut
}

/**
 * A child (or a locked screen) sees only what suits a child: theme, Screen-free mode, Switch profile and, where the parents allow
 * saving books ([childDownloads]), the saved books.
 * The playback speed, Autoplay, Even volume, Recap, storage, household, car help, update, Support Lantern and About Lantern rows are for unlocked adults.
 */
fun settingsLayout(locked: Boolean, kid: Boolean, homeDevice: Boolean, playingStories: Boolean, manyHouseholds: Boolean, hasHousehold: Boolean = true, childDownloads: Boolean = false): SettingsLayout {
    val full = !locked && !kid
    return SettingsLayout(
        theme = !locked,
        speed = full && playingStories,
        autoplay = full,
        evenVolume = full,
        recap = full,
        downloads = full || (kid && !locked && childDownloads),
        autoOpen = full && homeDevice,
        household = full && manyHouseholds,
        refresh = full,
        updates = full,
        // An unlocked adult in a household can switch too: a phone signed in before home devices existed becomes one on the first tap.
        switchProfile = !locked && (homeDevice || (full && hasHousehold)),
        signOut = full,
        version = full,
        car = full,
        nfcLinks = full,
        screenFree = !locked,
        screenFreeGreen = full,
        tip = full,
        licenses = full,
    )
}

/** Rows of the avatar menu below the name: Settings for anyone unlocked, Switch (same condition as the Settings row) for an unlocked home device or an unlocked adult with a household, Family for an unlocked adult with a household, Admin only for an unlocked server admin, Cards for anyone who may add cards. */
data class AccountMenuLayout(val settings: Boolean, val admin: Boolean, val cards: Boolean = admin, val family: Boolean = false, val switchProfile: Boolean = false)

fun accountMenuLayout(locked: Boolean, serverAdmin: Boolean, parent: Boolean, hasHousehold: Boolean = true, homeDevice: Boolean = false, addCards: String? = null): AccountMenuLayout =
    AccountMenuLayout(settings = !locked, admin = serverAdmin && parent, cards = mayAddCards(serverAdmin, parent && !locked, addCards), family = parent && hasHousehold && !locked, switchProfile = !locked && (homeDevice || (parent && hasHousehold)))

/** The "Support Lantern" line in the avatar menu: for parents only, until they close it. [hidden] is null while the server has not said. */
fun showsSupport(locked: Boolean, parent: Boolean, hidden: Boolean?): Boolean = parent && !locked && hidden == false

const val TIP_URL = "https://ko-fi.com/lololdev"

/** Android Auto hides apps that did not come from the Play Store until this one-time change is made on the phone. */
const val CAR_HELP_TEXT = "Lantern isn't from the Play Store, so Android Auto hides it until you allow it once: " +
    "open Android Auto settings, tap Version 10 times, then in the \u22EE menu open Developer settings and turn on Unknown sources."
