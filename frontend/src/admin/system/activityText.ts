/** What the server's activity log calls things, in the words the site shows. */
const EVENTS: Record<string, string> = {
  stream_start: "Started playing",
  download_7z: "Downloaded",
  upload_7z: "Uploaded",
  login_success: "Signed in",
  login_failed: "Failed sign-in",
  family_switch: "Switched profile",
  family_switch_parent: "Switched back to a grown-up",
  family_device_added: "Added a family device",
  settings: "Changed settings",
  create_card: "Created a card",
  card_create_start: "Started creating a card",
  card_draft_create: "Started a card draft",
  card_edit: "Edited a card",
  card_art_set: "Changed card art",
  card_art_reset: "Reset card art",
  track_icon_set: "Changed a track icon",
  track_icon_clear: "Removed a track icon",
  track_titles_set: "Renamed tracks",
  print_sheet: "Made a print sheet",
  collection_create: "Created a collection",
  collection_rename: "Renamed a collection",
  collection_delete: "Deleted a collection",
  collection_restore: "Restored a collection",
  collection_art_set: "Changed collection art",
  collection_art_reset: "Reset collection art",
  share_cards: "Shared cards",
  unshare_cards: "Stopped sharing cards",
  sharing_update: "Changed sharing",
  art_generate: "Generated art",
  ai_accept: "Accepted a suggestion",
  ai_reject: "Rejected a suggestion",
  ai_settings: "Changed AI settings",
  ai_image_settings: "Changed AI art settings",
  ai_error: "AI request failed",
  source_import_start: "Started an import",
  youtube_import_start: "Started a YouTube import",
  youtube_update: "Updated yt-dlp",
  youtube_rollback: "Went back to an older yt-dlp",
  source_import: "Imported from a source",
  original_card_start: "Started adding a book from a card",
  original_card: "Added a book from a card",
  card_submitted: "Sent a card for approval",
  card_submission_approved: "Approved a card",
  card_submission_declined: "Declined a card",
  card_submission_withdrawn: "Withdrew a card",
  abs_source_add: "Added an Audiobookshelf server",
  abs_source_edit: "Edited an Audiobookshelf server",
  abs_source_remove: "Removed an Audiobookshelf server",
  abs_card_create: "Added a card from Audiobookshelf",
  abs_card_refresh: "Refreshed an Audiobookshelf card",
  abs_card_delete: "Removed an Audiobookshelf card",
  abs_card_export: "Sent a card to Audiobookshelf",
  abs_import_start: "Started an Audiobookshelf import",
  abs_import_done: "Finished an Audiobookshelf import",
  abs_import_cancel: "Canceled an import",
};

/** "Signed in"; an event this page doesn't know yet reads as its own name, "new_thing" to "New thing". */
export function eventLabel(type: string): string {
  const words = type.replace(/_/g, " ").trim();
  return EVENTS[type] ?? (words ? words.charAt(0).toUpperCase() + words.slice(1) : "Activity");
}

/** Events where a plain "Web" names no app: older rows said that for the Android app too. */
const APP_EVENTS = new Set(["stream_start", "download_7z", "login_success", "login_failed"]);

/** "Lantern Android · 10.0.0.5", leaving out whatever wasn't recorded. */
export function activitySource(log: { event_type: string; client_name?: string | null; ip_address?: string | null }): string {
  const app = (log.client_name || "").split("/")[0].trim();
  const shown = app !== "Web" ? app : APP_EVENTS.has(log.event_type) ? "" : "Web browser";
  return [shown, log.ip_address].filter(Boolean).join(" · ");
}
