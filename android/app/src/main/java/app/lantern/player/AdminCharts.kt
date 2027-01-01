package app.lantern.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

/** Simple building blocks for the admin statistics tabs. Charts are drawn on a Compose Canvas, mirroring the web `charts.tsx`. */

/** A titled panel, like the web `Panel`. [action] sits at the end of the heading row. */
@Composable
internal fun StatPanel(title: String, palette: LanternPalette, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = palette.surface),
        border = BorderStroke(1.dp, palette.alt),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (action == null) SectionTitle(title, palette)
            else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                SectionTitle(title, palette)
                action()
            }
            content()
        }
    }
}

@Composable
internal fun EmptyNote(text: String, palette: LanternPalette) {
    Text(text, color = palette.muted, fontSize = 13.sp)
}

/** A load that failed: the reason in plain words and a button that asks again. */
@Composable
internal fun LoadError(error: String, palette: LanternPalette, onRetry: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(error, color = palette.dangerInk, fontSize = 13.sp)
        LanternTonalButton(onClick = onRetry, modifier = Modifier.heightIn(min = 48.dp)) { Text("Try again") }
    }
}

/** Summary tiles, two to a row. */
@Composable
internal fun StatTiles(items: List<StatTile>, palette: LanternPalette) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max)) {
                pair.forEach { t ->
                    Column(
                        modifier = Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(12.dp)).background(palette.surface)
                            .padding(12.dp),
                    ) {
                        Text(t.label, color = palette.muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(t.value, color = palette.ink, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, fontFamily = HeadingFont)
                        if (t.note.isNotBlank()) Text(t.note, color = palette.muted, fontSize = 12.sp)
                    }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** Horizontal bars with a label and a value at the right. */
@Composable
internal fun MeterList(rows: List<MeterRow>, palette: LanternPalette) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { r ->
            Column {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        if (r.hint.isBlank()) r.label else "${r.label}  ${r.hint}",
                        color = palette.ink, fontSize = 13.sp, modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(r.text, color = palette.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
                Box(modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(palette.meterTrack)) {
                    Box(modifier = Modifier.fillMaxWidth(meterFraction(r, rows)).fillMaxHeight().background(palette.accent))
                }
            }
        }
    }
}

/**
 * A column chart on a Canvas. Tap a column to read its value; with none picked the highest one is named.
 * Shows [emptyText] when nothing was played.
 */
@Composable
internal fun ColumnChart(columns: List<ChartColumn>, metric: Metric, palette: LanternPalette, emptyText: String) {
    val scale = columnScale(columns, metric)
    if (scale == null) {
        EmptyNote(emptyText, palette)
        return
    }
    var picked by remember(columns, metric) { mutableStateOf<Int?>(null) }
    val shown = columns[picked ?: scale.peak]
    Text(
        (if (picked == null) "Highest: " else "") + "${shown.tip}, ${metricText(shown.plays, shown.listenSec, metric)}",
        color = palette.muted, fontSize = 12.sp,
    )
    val measurer = rememberTextMeasurer()
    val labelStyle = TextStyle(color = palette.muted, fontSize = 12.sp)
    val density = LocalDensity.current
    // The axis labels are in sp, so the room around the plot grows with the system font size.
    val textScale = density.fontScale.coerceAtLeast(1f)
    val leftPx = with(density) { (34.dp * textScale).toPx() }
    Canvas(
        modifier = Modifier.fillMaxWidth().height(150.dp * textScale).pointerInput(columns, leftPx) {
            detectTapGestures { at ->
                val slot = (size.width - leftPx) / columns.size
                val i = ((at.x - leftPx) / slot).toInt()
                picked = if (at.x >= leftPx && i in columns.indices && picked != i) i else null
            }
        },
    ) {
        val bottomPx = (16.dp * textScale).toPx()
        val plotH = size.height - bottomPx
        val slot = (size.width - leftPx) / columns.size
        // Gridlines and axis numbers at the top, middle and bottom.
        listOf(scale.max, scale.max / 2, 0.0).forEach { t ->
            val y = plotH - (t / scale.max).toFloat() * plotH
            drawLine(palette.meterTrack, Offset(leftPx, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
            val text = tickText(t, scale.unit)
            val w = measurer.measure(text, labelStyle).size
            drawText(measurer, text, Offset(leftPx - 4.dp.toPx() - w.width, (y - w.height / 2f).coerceIn(0f, plotH - w.height / 2f)), labelStyle)
        }
        columns.forEachIndexed { i, c ->
            val h = (scale.values[i] / scale.max).toFloat() * plotH
            if (h > 0f) {
                drawRoundRect(
                    color = if (i == (picked ?: scale.peak)) palette.accentInk else palette.accent,
                    topLeft = Offset(leftPx + slot * i + slot * 0.15f, plotH - h),
                    size = Size(slot * 0.7f, h),
                    cornerRadius = CornerRadius(2.dp.toPx()),
                )
            }
            if (c.label.isNotBlank()) {
                val w = measurer.measure(c.label, labelStyle).size.width
                val x = (leftPx + slot * i + slot / 2 - w / 2f).coerceIn(leftPx, size.width - w)
                drawText(measurer, c.label, Offset(x, plotH + 3.dp.toPx()), labelStyle)
            }
        }
    }
}

/** A tiny trend line for one person. */
@Composable
internal fun Sparkline(values: List<Double>, palette: LanternPalette, modifier: Modifier = Modifier.width(72.dp).height(24.dp)) {
    val points = sparkline(values)
    if (points == null) {
        Text("No plays", color = palette.muted, fontSize = 12.sp)
        return
    }
    Canvas(modifier = modifier) {
        val path = Path()
        points.forEachIndexed { i, (fx, fy) ->
            val x = 2.dp.toPx() + fx * (size.width - 4.dp.toPx())
            val y = size.height - 2.dp.toPx() - fy * (size.height - 4.dp.toPx())
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, palette.accentInk, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
    }
}

@Composable
internal fun CoverThumb(url: String?, palette: LanternPalette, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(6.dp)
    if (url == null) Box(modifier.size(width = 32.dp, height = 48.dp).clip(shape).background(palette.alt))
    else AsyncImage(
        model = url, contentDescription = null, contentScale = ContentScale.Crop,
        modifier = modifier.size(width = 32.dp, height = 48.dp).clip(shape).background(palette.alt),
    )
}
