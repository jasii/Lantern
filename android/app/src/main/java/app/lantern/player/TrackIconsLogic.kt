package app.lantern.player

/** The pictures of a new card's tracks: which one a row shows, and what is said about it. Wording follows the web. */

/** A picture from the icon library; [url] is on our server and needs the sign-in. */
data class TrackIcon(val id: String, val url: String)

const val MATCH_WAIT_MS = 600L
const val PICTURES_TITLE = "Pictures from track names"

/** The name a track is shown with, which is what its picture is matched by. */
fun shownTrackName(t: EditTrack): String = t.title.ifBlank { t.guess }.ifBlank { t.name }

/**
 * The picture a track shows, or null for a number. A chosen icon wins; a matched one is only for a track that stays
 * whole, as the pieces get their own when the card is made.
 */
fun shownPicture(t: EditTrack, splitAll: Boolean, auto: Boolean, matches: Map<String, TrackIcon>, planned: PlanTrack? = null): String? = when {
    t.iconUrl != null -> t.iconUrl
    t.iconNum != null || !auto -> null
    // With other files split, the plan says which picture this one gets.
    planned?.iconKnown == true -> planned.icon?.url
    wouldCut(t, splitAll) -> null
    else -> matches[t.id]?.url
}

fun picturesHint(
    tracks: List<EditTrack>,
    splitAll: Boolean,
    auto: Boolean,
    answered: Boolean,
    matches: Map<String, TrackIcon>,
    plan: List<PlanTrack>? = null,
): String {
    if (!auto || !answered || tracks.isEmpty()) return "Tracks with no match keep their number"
    val files = fileTracks(tracks, splitAll, plan)
    val n = files.sumOf { f ->
        if (f.grouped) f.planned.count { piecePicture(f.track.pieces[pieceKey(it)], it, true) != null }
        else if (shownPicture(f.track, splitAll, true, matches, f.planned.singleOrNull()) != null) 1 else 0
    }
    return if (n == 0) "No pictures match these names" else "Pictures for $n of ${countText(files.sumOf { it.count }, "track")}"
}

fun iconHint(t: EditTrack, position: Int, picture: String?): String = when {
    t.iconId != null -> "Chosen picture"
    t.iconNum != null -> "Number ${t.iconNum}"
    picture != null -> "From its name"
    else -> "Follows its place"
}

/** A track with [icon] chosen, in place of any number. */
fun withPicture(t: EditTrack, icon: TrackIcon): EditTrack = t.copy(iconNum = null, iconId = icon.id, iconUrl = icon.url)

/** A track with the number [n] chosen, or nothing chosen when null. */
fun withNumber(t: EditTrack, n: Int?): EditTrack = t.copy(iconNum = n, iconId = null, iconUrl = null)
