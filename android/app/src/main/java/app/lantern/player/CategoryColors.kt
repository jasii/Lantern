package app.lantern.player

import java.util.Locale

/** Slots for the common category names; matches CATEGORY_SLOTS in frontend/src/lib/theme.ts. */
private val CATEGORY_SLOTS = mapOf(
    "all" to 3, "up_next" to 1, "collections" to 4, "story" to 0, "stories" to 0, "music" to 5,
    "radio" to 3, "podcast" to 3, "activities" to 2, "activity" to 2, "education" to 1, "sleep" to 4,
)

/**
 * Which of the six category colours (0 to 5) a category uses. Common names have a fixed slot;
 * any other name gets a steady one from its letters, the same hash as the web `categoryClass`.
 */
fun categoryColorSlot(category: String): Int {
    val key = category.trim().lowercase(Locale.ROOT)
    CATEGORY_SLOTS[key]?.let { return it }
    var h = 7L
    var i = 0
    while (i < key.length) {
        val cp = key.codePointAt(i)
        h = (h * 31 + cp) and 0xFFFFFFFFL
        i += Character.charCount(cp)
    }
    return (h % 6).toInt()
}
