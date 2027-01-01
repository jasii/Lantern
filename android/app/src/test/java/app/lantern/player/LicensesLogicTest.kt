package app.lantern.player

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LicensesLogicTest {
    private val json = File("src/main/assets/licenses.json").readText()
    private val licenses = licensesFrom(Json(json).value() as Map<*, *>)
    private val projects = licenses.groups.flatMap { it.items }

    @Test
    fun parsesGroupsProjectsAndMissingText() {
        val parsed = licensesFrom(
            Json("""{"groups":[{"title":"Tools","items":[{"name":"A","license":"MIT","url":"https://a","text":0},{"name":"B","license":"Various","url":"https://b","text":null}]}],"texts":["x\ny \"z\" \u00a9"]}""").value() as Map<*, *>,
        )
        assertEquals("Tools", parsed.groups.single().title)
        assertEquals(0, parsed.project("A")!!.text)
        assertNull(parsed.project("B")!!.text)
        assertNull(parsed.project("C"))
        assertEquals("x\ny \"z\" \u00a9", parsed.texts.single())
    }

    @Test
    fun theShippedFileIsComplete() {
        assertEquals(listOf("Android app", "Website", "Server", "Tools", "Fonts and icons"), licenses.groups.map { it.title })
        projects.forEach {
            assertTrue(it.name, it.name.isNotBlank() && it.license.isNotBlank() && it.url.startsWith("https://"))
            assertTrue(it.name, it.text == null || it.text in licenses.texts.indices)
        }
        // The page is opened by name.
        assertEquals(projects.size, projects.map { it.name }.distinct().size)
        assertTrue(projects.any { it.name == "yt-dlp" })
    }

    @Test
    fun splitsATextIntoParagraphs() {
        assertEquals(listOf("MIT License", "One\nTwo"), licenseParagraphs("MIT License\n\nOne\nTwo"))
        assertEquals(emptyList<String>(), licenseParagraphs(""))
        licenses.texts.forEach { assertTrue(licenseParagraphs(it).isNotEmpty()) }
    }
}

/** Just enough JSON for the licenses file. */
private class Json(private val s: String) {
    private var at = 0

    fun value(): Any? {
        space()
        return when (s[at]) {
            '{' -> {
                val map = LinkedHashMap<String, Any?>()
                sequence('}') { val name = value() as String; space(); at++; map[name] = value() }
                map
            }
            '[' -> mutableListOf<Any?>().also { list -> sequence(']') { list += value() } }
            '"' -> string()
            else -> {
                val word = s.substring(at).takeWhile { it.isLetterOrDigit() || it == '-' || it == '.' }
                at += word.length
                if (word == "null") null else word.toInt()
            }
        }
    }

    private fun sequence(end: Char, item: () -> Unit) {
        at++
        space()
        while (s[at] != end) {
            item()
            space()
            if (s[at] == ',') at++
            space()
        }
        at++
    }

    private fun space() {
        while (s[at].isWhitespace()) at++
    }

    private fun string(): String {
        val out = StringBuilder()
        at++
        while (s[at] != '"') {
            var c = s[at++]
            if (c == '\\') {
                c = when (val e = s[at++]) {
                    'n' -> '\n'
                    't' -> '\t'
                    'r' -> '\r'
                    'f' -> '\u000C'
                    'b' -> '\b'
                    'u' -> s.substring(at, at + 4).toInt(16).toChar().also { at += 4 }
                    else -> e
                }
            }
            out.append(c)
        }
        at++
        return out.toString()
    }
}
