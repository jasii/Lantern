package app.lantern.player

const val PASSWORD_MIN = 8

/** The rule in one line, shown at every field where a password is chosen. The server checks it too. */
const val PASSWORD_HINT = "At least $PASSWORD_MIN characters, with a capital letter, a lower-case letter and a special character " +
    "such as ! or ?. Not a common password, and without the name used to sign in."

private val UPPER = Regex("\\p{Lu}")
private val LOWER = Regex("\\p{Ll}")
private val SPECIAL = Regex("[^\\p{L}\\p{M}\\p{N}\\s]")
private val WORD = Regex("[\\p{L}\\p{M}\\p{N}]+")

private fun words(text: String): List<String> = WORD.findAll(text.lowercase()).map { it.value }.toList()

/**
 * What is wrong with a password someone chooses, or null when it can be sent. [name] is what the person signs in as.
 * Common passwords are refused by the server only.
 */
fun chosenPasswordProblem(password: String, name: String, what: String = "The password"): String? {
    val missing = listOfNotNull(
        "at least $PASSWORD_MIN characters".takeIf { password.length < PASSWORD_MIN },
        "a capital letter".takeIf { !UPPER.containsMatchIn(password) },
        "a lower-case letter".takeIf { !LOWER.containsMatchIn(password) },
        "a special character such as ! or ?".takeIf { !SPECIAL.containsMatchIn(password) },
    )
    if (missing.isNotEmpty()) {
        val start = if (missing.size > 1) missing.dropLast(1).joinToString(", ") + " and " else ""
        return "$what needs $start${missing.last()}."
    }
    val parts = words(name)
    val folded = words(password).joinToString("")
    val hasName = (parts + parts.joinToString("")).any { it.length >= 3 && it in folded }
    return if (hasName) "$what can't contain the name used to sign in." else null
}

/** The first thing wrong with the change-password form, or null when it can be sent. */
fun passwordChangeProblem(current: String, new: String, repeat: String, name: String): String? {
    if (current.isEmpty()) return "Enter your current password."
    chosenPasswordProblem(new, name, "The new password")?.let { return it }
    if (new == current) return "The new password must be different from the current one."
    if (new != repeat) return "The two new passwords don't match."
    return null
}
