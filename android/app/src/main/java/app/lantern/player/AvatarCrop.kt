package app.lantern.player

import android.net.Uri
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val CropStateSaver = listSaver<CropState?, Float>(
    save = { s -> if (s == null) emptyList() else listOf(s.zoom, s.cx, s.cy) },
    restore = { l -> if (l.size == 3) CropState(l[0], l[1], l[2]) else null },
)

/**
 * Full-screen crop step after a profile photo is picked: the upright picture under a fixed round window.
 * Drag to move, pinch (or the slider) to zoom; the picture always covers the circle. "Use photo" hands
 * [onDone] the cropped JPEG; Cancel and Back call [onCancel]. [uriString] is the picked picture.
 */
@Composable
fun AvatarCropDialog(uriString: String, palette: LanternPalette, onCancel: () -> Unit, onDone: (ByteArray) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var bitmap by remember(uriString) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var loadError by remember(uriString) { mutableStateOf<String?>(null) }
    var crop by rememberSaveable(uriString, stateSaver = CropStateSaver) { mutableStateOf<CropState?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf("") }

    LaunchedEffect(uriString) {
        if (bitmap != null) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            // Throwable: a huge picture can run out of memory, which must not crash the app.
            runCatching { loadUprightBitmap(context, Uri.parse(uriString)) }
                .onSuccess { bitmap = it }
                .onFailure { loadError = if (it is OutOfMemoryError) "That picture is too big to open." else friendlyError(it, "Couldn't read that picture.") }
        }
    }
    LaunchedEffect(bitmap) {
        val b = bitmap ?: return@LaunchedEffect
        crop = clampCrop(crop ?: initialCrop(b.width, b.height), b.width, b.height)
    }

    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        FullScreenDialogWindow()
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().background(palette.bg).windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            val landscape = maxWidth > maxHeight
            val b = bitmap
            val c = crop
            val controls: @Composable (Modifier) -> Unit = { mod ->
                Column(mod.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "Position the photo", color = palette.ink, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold, fontSize = 22.sp,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text("Drag to move, pinch to zoom", color = palette.muted, fontSize = 14.sp)
                    if (b != null && c != null) {
                        Slider(
                            value = c.zoom,
                            onValueChange = { crop = zoomCrop(c, b.width, b.height, it, 0f, 0f, 1f) },
                            valueRange = 1f..CROP_MAX_ZOOM,
                            enabled = !saving,
                            colors = SliderDefaults.colors(thumbColor = palette.accent, activeTrackColor = palette.accent, inactiveTrackColor = palette.border),
                            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Zoom" },
                        )
                    }
                    if (saveError.isNotEmpty()) Text(saveError, color = palette.dangerInk, fontSize = 13.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = onCancel, enabled = !saving, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Cancel") }
                        Button(
                            enabled = b != null && c != null && !saving,
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accentFill, contentColor = palette.onAccent),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            onClick = {
                                if (b == null || c == null) return@Button
                                saving = true
                                saveError = ""
                                scope.launch {
                                    val result = withContext(Dispatchers.Default) {
                                        runCatching { cropAvatarJpeg(b, cropSquare(c, b.width, b.height)) }
                                    }
                                    saving = false
                                    result.onSuccess(onDone).onFailure { saveError = "Couldn't prepare that picture." }
                                }
                            },
                        ) { Text(if (saving) "Working…" else "Use photo", fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
            val area: @Composable (Modifier) -> Unit = { mod ->
                Box(mod, contentAlignment = Alignment.Center) {
                    when {
                        loadError != null -> Text(loadError!!, color = palette.dangerInk, fontSize = 15.sp, modifier = Modifier.padding(24.dp))
                        b == null || c == null -> CircularProgressIndicator(color = palette.accent)
                        else -> CropCanvas(b, c, palette, onChange = { crop = it })
                    }
                }
            }
            if (landscape) {
                Row(Modifier.fillMaxSize()) {
                    area(Modifier.weight(1f).fillMaxSize())
                    controls(Modifier.width(300.dp).fillMaxSize().padding(vertical = 8.dp))
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    area(Modifier.weight(1f).fillMaxWidth())
                    controls(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

/** The picture under a dimmed screen with a round window; reports every drag and pinch through [onChange]. */
@Composable
private fun CropCanvas(bitmap: android.graphics.Bitmap, crop: CropState, palette: LanternPalette, onChange: (CropState) -> Unit) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    val ringWidth = 2.dp
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val widthPx = constraints.maxWidth.toFloat()
        val heightPx = constraints.maxHeight.toFloat()
        val margin = with(LocalDensity.current) { 16.dp.toPx() }
        val circle = (minOf(widthPx, heightPx) - 2 * margin).coerceAtLeast(1f)
        val currentCrop by rememberUpdatedState(crop)
        Canvas(
            Modifier
                .fillMaxSize()
                .semantics { contentDescription = "Photo. Drag to move, pinch to zoom." }
                .pointerInput(bitmap, circle) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val cur = currentCrop
                        val focus = Offset(centroid.x - widthPx / 2f, centroid.y - heightPx / 2f)
                        val zoomed = zoomCrop(cur, bitmap.width, bitmap.height, cur.zoom * zoom, focus.x, focus.y, circle)
                        onChange(panCrop(zoomed, bitmap.width, bitmap.height, pan.x, pan.y, circle))
                    }
                },
        ) {
            val s = cropScale(bitmap.width, bitmap.height, crop.zoom, circle)
            val left = size.width / 2f - crop.cx * s
            val top = size.height / 2f - crop.cy * s
            drawImage(
                image,
                dstOffset = IntOffset(Math.round(left), Math.round(top)),
                dstSize = IntSize(Math.round(bitmap.width * s).coerceAtLeast(1), Math.round(bitmap.height * s).coerceAtLeast(1)),
                filterQuality = FilterQuality.Medium,
            )
            val center = Offset(size.width / 2f, size.height / 2f)
            val dim = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height))
                addOval(androidx.compose.ui.geometry.Rect(center, circle / 2f))
            }
            drawPath(dim, Color.Black.copy(alpha = 0.6f))
            drawCircle(Color.White.copy(alpha = 0.9f), radius = circle / 2f, center = center, style = Stroke(width = ringWidth.toPx()))
        }
    }
}
