package app.lantern.player

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Knows which AI features are set up, and opens the settings that set one up. Only the server admin has AI tools. */
@Stable
class AiTools {
    var admin by mutableStateOf(false)
    var status by mutableStateOf<AiStatus>(AiStatus.Loading)
    /** Goes up when the settings changed, so the status is asked for again. */
    var version by mutableIntStateOf(0)
        private set
    /** The settings page someone asked for, until Admin > System has opened it. */
    var wanted by mutableStateOf<AiSetupPage?>(null)

    fun reload() { version++ }

    fun of(feature: AiFeature): Ai = aiFor(feature, admin, status)
}

val LocalAiTools = staticCompositionLocalOf { AiTools() }

/** The way to the settings that set an AI feature up. */
@Composable
internal fun AiSetupLink(ai: Ai, palette: LanternPalette, modifier: Modifier = Modifier, text: String = ai.linkText) {
    val tools = LocalAiTools.current
    TextButton(onClick = { tools.wanted = ai.page }, modifier = modifier.heightIn(min = 48.dp)) {
        Text(text, color = palette.accentInk, fontWeight = FontWeight.Bold)
    }
}
