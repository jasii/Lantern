package app.lantern.player

data class LicensedProject(
    val name: String,
    val license: String,
    val url: String,
    /** Index into [Licenses.texts]; null when there is only the link. */
    val text: Int?,
)

data class LicenseGroup(val title: String, val items: List<LicensedProject>)

data class Licenses(val groups: List<LicenseGroup>, val texts: List<String>) {
    fun project(name: String): LicensedProject? = groups.firstNotNullOfOrNull { g -> g.items.firstOrNull { it.name == name } }
}

/** Reads assets/licenses.json once it is plain maps and lists; org.json is only a stub in unit tests. */
fun licensesFrom(root: Map<*, *>): Licenses = Licenses(
    groups = (root["groups"] as List<*>).map { g ->
        g as Map<*, *>
        LicenseGroup(
            g["title"] as String,
            (g["items"] as List<*>).map { i ->
                i as Map<*, *>
                LicensedProject(i["name"] as String, i["license"] as String, i["url"] as String, (i["text"] as? Number)?.toInt())
            },
        )
    },
    texts = (root["texts"] as List<*>).map { it as String },
)

/** A license text as its paragraphs, so a long one can be a lazy list. */
fun licenseParagraphs(text: String): List<String> = text.split("\n\n").filter { it.isNotBlank() }
