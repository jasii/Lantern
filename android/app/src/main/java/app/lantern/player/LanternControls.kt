package app.lantern.player

import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CheckboxColors
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.Brush
import kotlinx.coroutines.launch

// The shared buttons, chips, tabs, text boxes and switches. Colours come from the theme's colour scheme (see Theme.kt).

internal val LanternButtonShape = RoundedCornerShape(14.dp)

/** The main action of a panel: accent fill. */
@Composable
internal fun LanternButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    Button(onClick = onClick, modifier = modifier.heightIn(min = 44.dp), enabled = enabled, shape = LanternButtonShape, content = content)
}

/** A secondary action: warm fill with accent text, or red text for something that removes. */
@Composable
internal fun LanternTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    FilledTonalButton(
        onClick = onClick, modifier = modifier.heightIn(min = 44.dp), enabled = enabled, shape = LanternButtonShape,
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = scheme.surfaceVariant,
            contentColor = if (danger) scheme.error else scheme.secondary,
        ),
        content = content,
    )
}

/** One choice of a few (a filter, a sort, a range): a round pill, tinted with a tick when chosen. */
@Composable
internal fun LanternChip(label: String, selected: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = if (selected) scheme.secondaryContainer else scheme.surface,
        contentColor = if (selected) scheme.secondary else scheme.onSurface,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) scheme.primary else scheme.outlineVariant),
        modifier = modifier.alpha(if (enabled) 1f else 0.5f).semantics { role = Role.RadioButton },
    ) {
        Row(
            modifier = Modifier.heightIn(min = 36.dp).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (selected) Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(15.dp))
            Text(label, fontSize = 14.sp, letterSpacing = 0.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/**
 * The pages of a screen as a row of pills that scrolls sideways; the open one is filled and kept in view. An end with
 * more pills past it fades out under an arrow, which scrolls that way when tapped.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun <T> LanternTabs(tabs: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    // Wide enough to clear the arrow at the edge.
    val peek = with(LocalDensity.current) { 72.dp.toPx() }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    fun page(direction: Int) {
        scope.launch { scroll.animateScrollBy(direction * scroll.viewportSize * 0.6f) }
    }
    Box {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            tabs.forEach { tab ->
                val on = tab == selected
                val view = remember { BringIntoViewRequester() }
                var size by remember { mutableStateOf(IntSize.Zero) }
                // Scrolls a little past the open pill, so the next one peeks out and shows there is more.
                LaunchedEffect(on, size) {
                    if (on && size != IntSize.Zero) view.bringIntoView(Rect(-peek, 0f, size.width + peek, size.height.toFloat()))
                }
                Surface(
                    selected = on,
                    onClick = { onSelect(tab) },
                    shape = CircleShape,
                    color = if (on) scheme.primary else scheme.surfaceVariant,
                    contentColor = if (on) scheme.onPrimary else scheme.secondary,
                    modifier = Modifier.bringIntoViewRequester(view).onSizeChanged { size = it }.semantics { role = Role.Tab },
                ) {
                    Box(Modifier.heightIn(min = 42.dp).padding(horizontal = 18.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
                        Text(label(tab), fontFamily = HeadingFont, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1)
                    }
                }
            }
        }
        if (scroll.canScrollBackward) MoreTabs(forward = false, modifier = Modifier.align(Alignment.CenterStart)) { page(-1) }
        if (scroll.canScrollForward) MoreTabs(forward = true, modifier = Modifier.align(Alignment.CenterEnd)) { page(1) }
    }
}

/** The end of a [LanternTabs] row that has more tabs past it: a fade to the page colour and an arrow. */
@Composable
private fun MoreTabs(forward: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val page = scheme.background
    val fade = listOf(page.copy(alpha = 0f), page, page)
    Box(
        modifier = modifier.size(width = 64.dp, height = 48.dp).background(Brush.horizontalGradient(if (forward) fade else fade.reversed())),
        contentAlignment = if (forward) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) {
            Icon(
                if (forward) Icons.AutoMirrored.Filled.KeyboardArrowRight else Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                contentDescription = if (forward) "More tabs" else "Previous tabs",
                tint = scheme.secondary,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

/** A text box: round corners, a warm fill and border, accent when focused. Takes the same arguments as the stock one. */
@Composable
internal fun LanternField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    shape: Shape = LanternButtonShape,
    container: Color = MaterialTheme.colorScheme.background,
) {
    val scheme = MaterialTheme.colorScheme
    OutlinedTextField(
        value = value, onValueChange = onValueChange, modifier = modifier, enabled = enabled, readOnly = readOnly,
        label = label, placeholder = placeholder, leadingIcon = leadingIcon, trailingIcon = trailingIcon,
        supportingText = supportingText, isError = isError, visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions, keyboardActions = keyboardActions,
        singleLine = singleLine, maxLines = maxLines, minLines = minLines, shape = shape,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = scheme.primary, unfocusedBorderColor = scheme.outlineVariant, disabledBorderColor = scheme.outlineVariant,
            focusedLabelColor = scheme.secondary, unfocusedLabelColor = scheme.onSurfaceVariant, disabledLabelColor = scheme.onSurfaceVariant,
            focusedTextColor = scheme.onSurface, unfocusedTextColor = scheme.onSurface, disabledTextColor = scheme.onSurfaceVariant,
            focusedPlaceholderColor = scheme.onSurfaceVariant, unfocusedPlaceholderColor = scheme.onSurfaceVariant,
            focusedLeadingIconColor = scheme.onSurfaceVariant, unfocusedLeadingIconColor = scheme.onSurfaceVariant,
            focusedSupportingTextColor = scheme.onSurfaceVariant, unfocusedSupportingTextColor = scheme.onSurfaceVariant,
            cursorColor = scheme.primary,
            focusedContainerColor = container, unfocusedContainerColor = container, disabledContainerColor = container, errorContainerColor = container,
        ),
    )
}

/** A search box with its magnifier, and a clear button once something is typed. Sits on the page, so it is filled like a panel. */
@Composable
internal fun LanternSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    container: Color = MaterialTheme.colorScheme.surface,
) {
    LanternField(
        value = value, onValueChange = onValueChange, singleLine = true, container = container,
        placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = if (value.isEmpty()) null else {
            { IconButton(onClick = { onValueChange("") }) { Icon(Icons.Default.Close, contentDescription = "Clear search") } }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        modifier = modifier.fillMaxWidth().semantics { contentDescription = placeholder },
    )
}

/** A switch whose off state is still easy to see on the cream panels. */
@Composable
internal fun LanternSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val scheme = MaterialTheme.colorScheme
    Switch(
        checked = checked, onCheckedChange = onCheckedChange, modifier = modifier, enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedTrackColor = scheme.primary, checkedThumbColor = scheme.onPrimary,
            uncheckedTrackColor = scheme.surfaceVariant, uncheckedThumbColor = scheme.onSurfaceVariant, uncheckedBorderColor = scheme.onSurfaceVariant,
        ),
    )
}

/**
 * A tick box with its label as one control: the whole row toggles, reads out as a checkbox with its state, and is at
 * least 48dp tall. Put the label (and any extra text) in [content]; never add a second tap target inside it.
 */
@Composable
internal fun LanternCheckRow(
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: CheckboxColors = CheckboxDefaults.colors(),
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier.heightIn(min = 48.dp).toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled, colors = colors)
        content()
    }
}

/** An on/off setting: what it does on the left, its switch on the right. The whole row can be tapped. */
@Composable
internal fun LanternToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit, hint: String? = null, enabled: Boolean = true) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = scheme.onSurface, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            if (hint != null) Text(hint, color = scheme.onSurfaceVariant, fontSize = 13.sp)
        }
        LanternSwitch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/**
 * Call first inside a full-screen `Dialog` that has `decorFitsSystemWindows = false`. Without it the dialog starts under the
 * status bar but is as tall as the screen, so its bottom falls off, and the clock stays white on the cream theme.
 */
@Composable
internal fun FullScreenDialogWindow() {
    val view = LocalView.current
    val page = MaterialTheme.colorScheme.background
    val lightBars = page.luminance() > 0.5f
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        // Without this the system paints a black strip behind the clock.
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        // Centred by default, which measures from below the status bar and leaves the bottom of the screen uncovered.
        window.setGravity(Gravity.TOP or Gravity.START)
        // Fills the thin strips by the system bars, so the screen underneath doesn't show there.
        window.setBackgroundDrawable(ColorDrawable(page.toArgb()))
        WindowCompat.getInsetsController(window, window.decorView).run {
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }
    }
}
