package app.lantern.player

/** What the server's activity log calls things, in the words the app shows. */
private val EVENT_LABELS = mapOf(
    "stream_start" to "Started playing",
    "download_7z" to "Downloaded",
    "upload_7z" to "Uploaded",
    "login_success" to "Signed in",
    "login_failed" to "Failed sign-in",
    "family_switch" to "Switched profile",
    "family_switch_parent" to "Switched back to a grown-up",
    "family_device_added" to "Added a family device",
    "settings" to "Changed settings",
    "create_card" to "Created a card",
    "card_create_start" to "Started creating a card",
    "card_draft_create" to "Started a card draft",
    "card_edit" to "Edited a card",
    "card_art_set" to "Changed card art",
    "card_art_reset" to "Reset card art",
    "track_icon_set" to "Changed a track icon",
    "track_icon_clear" to "Removed a track icon",
    "track_titles_set" to "Renamed tracks",
    "print_sheet" to "Made a print sheet",
    "collection_create" to "Created a collection",
    "collection_rename" to "Renamed a collection",
    "collection_delete" to "Deleted a collection",
    "collection_restore" to "Restored a collection",
    "collection_art_set" to "Changed collection art",
    "collection_art_reset" to "Reset collection art",
    "share_cards" to "Shared cards",
    "unshare_cards" to "Stopped sharing cards",
    "sharing_update" to "Changed sharing",
    "art_generate" to "Generated art",
    "ai_accept" to "Accepted a suggestion",
    "ai_reject" to "Rejected a suggestion",
    "ai_settings" to "Changed AI settings",
    "ai_image_settings" to "Changed AI art settings",
    "ai_error" to "AI request failed",
    "source_import_start" to "Started an import",
    "source_import" to "Imported from a source",
    "original_card_start" to "Started adding a book from a card",
    "original_card_add" to "Added a book from a card",
    "original_card" to "Added a book from a card",
    "card_submitted" to "Sent a card for approval",
    "card_submission_approved" to "Approved a card",
    "card_submission_declined" to "Declined a card",
    "card_submission_withdrawn" to "Withdrew a card",
    "abs_source_add" to "Added an Audiobookshelf server",
    "abs_source_edit" to "Edited an Audiobookshelf server",
    "abs_source_remove" to "Removed an Audiobookshelf server",
    "abs_card_create" to "Added a card from Audiobookshelf",
    "abs_card_refresh" to "Refreshed an Audiobookshelf card",
    "abs_card_delete" to "Removed an Audiobookshelf card",
    "abs_card_export" to "Sent a card to Audiobookshelf",
    "abs_import_start" to "Started an Audiobookshelf import",
    "abs_import_done" to "Finished an Audiobookshelf import",
    "abs_import_cancel" to "Canceled an import",
)

/** "Signed in"; an event this app doesn't know yet reads as its own name, "new_thing" to "New thing". */
fun eventLabel(type: String): String =
    EVENT_LABELS[type] ?: type.replace('_', ' ').trim().replaceFirstChar { it.uppercase() }.ifEmpty { "Activity" }

/** "Started playing: Goodnight Moon", or just the event when no card is involved. */
fun activityText(log: ActivityLogInfo): String = eventLabel(log.eventType) + if (log.cardTitle.isBlank()) "" else ": ${log.cardTitle}"

/** Events where a plain "Web" names no app: older rows said that for the Android app too. */
private val APP_EVENTS = setOf("stream_start", "download_7z", "login_success", "login_failed")

/** "Lantern Android · 10.0.0.5", leaving out whatever wasn't recorded. */
fun activitySource(log: ActivityLogInfo): String {
    val app = log.clientName.substringBefore('/').trim()
    val shown = if (app != "Web") app else if (log.eventType in APP_EVENTS) "" else "Web browser"
    return listOf(familiesText(log.families), shown, log.ipAddress).filter { it.isNotBlank() }.joinToString(" · ")
}

/** "Track 3: The Storm", or "Track 3" when the track has no name. */
fun streamTrackText(s: LiveStreamInfo): String = "Track ${s.trackNum}" + if (s.trackTitle.isBlank()) "" else ": ${s.trackTitle}"

/** "Lantern Android · Paused"; playing is what the list is about, so it goes unsaid. */
fun streamSource(s: LiveStreamInfo): String =
    listOf(familiesText(s.families), s.clientName.substringBefore('/').trim(), if (s.state == "playing") "" else s.state.replaceFirstChar { it.uppercase() })
        .filter { it.isNotBlank() }.joinToString(" · ")

/** How far into the track, 0 to 1; null when the length isn't known. */
fun streamFraction(s: LiveStreamInfo): Float? =
    if (s.durationSec > 0) (s.positionSec / s.durationSec).coerceIn(0.0, 1.0).toFloat() else null
