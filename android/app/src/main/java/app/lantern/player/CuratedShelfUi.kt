package app.lantern.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One row per child with a curated shelf, checked when the book is already on it. */
@Composable
fun CuratedChildItems(children: List<CuratedChild>, slug: String, onPick: (String) -> Unit) {
    children.forEach { child ->
        DropdownMenuItem(
            text = { Text(child.username, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = {
                AvatarView(child.username, child.avatar, child.color, child.avatarUrl, 32.dp, description = null)
            },
            trailingIcon = if (slug in child.slugs) {
                { Icon(Icons.Default.Check, contentDescription = "On the shelf") }
            } else {
                null
            },
            onClick = { onPick(child.id) },
            modifier = Modifier.heightIn(min = 48.dp),
        )
    }
}

/** The same list as a dialog, for the long-press options and the details sheet, which have no button to hang it on. */
@Composable
fun CuratedShelfDialog(card: LanternCard, children: List<CuratedChild>, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to a child's shelf", fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                CuratedChildItems(children, card.slug) { onDismiss(); onPick(it) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
