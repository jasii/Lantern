package app.lantern.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.AutofillNode
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalAutofill
import androidx.compose.ui.platform.LocalAutofillTree

/**
 * Tells the system what a text field holds, so a password manager can offer to fill the current password or
 * save a new one. [onFill] receives what the manager picked.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Modifier.autofillAs(type: AutofillType, onFill: (String) -> Unit): Modifier {
    val autofill = LocalAutofill.current
    val tree = LocalAutofillTree.current
    val node = remember(type) { AutofillNode(onFill = onFill, autofillTypes = listOf(type)) }
    tree += node
    return this
        .onGloballyPositioned { node.boundingBox = it.boundsInWindow() }
        .onFocusChanged { state ->
            if (state.isFocused) autofill?.requestAutofillForNode(node) else autofill?.cancelAutofillForNode(node)
        }
}
