package app.lantern.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

val RecapPillBrush = Brush.linearGradient(listOf(Color(0xFFE9611C), Color(0xFFF25C2A), Color(0xFFFFB13D)))

private fun slideBrush(id: String): Brush = Brush.linearGradient(
    when (id) {
        "minutes" -> listOf(Color(0xFFF59E0B), Color(0xFFEA580C), Color(0xFF7C2D12))
        "topBook" -> listOf(Color(0xFFDB2777), Color(0xFF9D174D), Color(0xFF4A1626))
        "timeOfDay" -> listOf(Color(0xFF0F766E), Color(0xFF123B37))
        "streak" -> listOf(Color(0xFF0D9488), Color(0xFF115E59), Color(0xFF0F2E2A))
        "listenerType" -> listOf(Color(0xFFB45309), Color(0xFFBE185D), Color(0xFFF25C2A))
        "outro" -> listOf(Color(0xFFF25C2A), Color(0xFFFFB13D))
        else -> listOf(Color(0xFFE9611C), Color(0xFFC2410C), Color(0xFF5A1E0A))
    },
)

/** Loads the recap once; shows a loading or error message until it arrives. */
@Composable
private fun rememberRecap(api: LanternApi): Pair<Recap?, String?> {
    var recap by remember { mutableStateOf<Recap?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        api.fetchRecap().onSuccess { recap = it }.onFailure { error = "Your Recap is not ready yet." }
    }
    return recap to error
}

@Composable
private fun SlideBody(slide: RecapSlide, big: TextUnit, scale: Float = 1f, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy((10 * scale).dp, Alignment.CenterVertically),
    ) {
        Text(slide.title.uppercase(), color = Color.White.copy(alpha = 0.85f), fontWeight = FontWeight.ExtraBold, fontSize = (15 * scale).sp, letterSpacing = 1.sp)
        Text(
            slide.big,
            color = Color.White,
            fontWeight = FontWeight.Black,
            fontSize = if (slide.big.length > 14) big * 0.5f else big,
            lineHeight = if (slide.big.length > 14) big * 0.58f else big * 1.05f,
        )
        Text(slide.sub, color = Color.White.copy(alpha = 0.9f), fontWeight = FontWeight.Bold, fontSize = (17 * scale).sp)
        slide.books.forEachIndexed { i, b ->
            Row(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.18f)).padding(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("${i + 1}", color = Color.White, fontWeight = FontWeight.Black, fontSize = (15 * scale).sp, modifier = Modifier.width((18 * scale).dp))
                AsyncImage(
                    model = b.coverUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size((44 * scale).dp).clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = 0.2f)),
                )
                Column(Modifier.weight(1f)) {
                    Text(b.title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = (14 * scale).sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOf(b.author, "${b.minutes} min").filter { it.isNotBlank() }.joinToString(" · "), color = Color.White.copy(alpha = 0.8f), fontSize = (12 * scale).sp, maxLines = 1)
                }
            }
        }
        slide.facts.forEach { Text("• $it", color = Color.White, fontWeight = FontWeight.Bold, fontSize = (15 * scale).sp) }
        Spacer(Modifier.height((4 * scale).dp))
        Text(slide.line, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = (19 * scale).sp, lineHeight = (25 * scale).sp)
    }
}

@Composable
private fun Dots(count: Int, current: Int, modifier: Modifier = Modifier) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(count) { i ->
            Box(
                Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(4.dp))
                    .background(if (i <= current) Color.White else Color.White.copy(alpha = 0.3f)),
            )
        }
    }
}

/** Phone: full-screen pager of the recap slides. */
@Composable
fun RecapScreen(api: LanternApi, onClose: () -> Unit, onHide: () -> Unit) {
    val (recap, error) = rememberRecap(api)
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onClose)
    val slides = recap?.slides.orEmpty()
    val pager = rememberPagerState { slides.size }
    val id = slides.getOrNull(pager.currentPage)?.id ?: "intro"
    Box(Modifier.fillMaxSize().background(slideBrush(id)).systemBarsPadding()) {
        if (recap == null) {
            Text(error ?: "Loading your Recap...", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Center))
        } else {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
                SlideBody(
                    slides[page],
                    big = 64.sp,
                    modifier = Modifier.fillMaxSize()
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                            if (page < slides.size - 1) scope.launch { pager.animateScrollToPage(page + 1) } else onClose()
                        }
                        .padding(start = 24.dp, end = 24.dp, top = 64.dp, bottom = 96.dp),
                )
            }
            Dots(slides.size, pager.currentPage, Modifier.fillMaxWidth().padding(start = 20.dp, end = 68.dp, top = 22.dp))
            Row(
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(20.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onHide) { Text("Hide Recap button", color = Color.White.copy(alpha = 0.85f)) }
                Button(
                    onClick = { if (pager.currentPage < slides.size - 1) scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } else onClose() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF1F1B16)),
                ) { Text(if (pager.currentPage < slides.size - 1) "Next" else "Done", fontWeight = FontWeight.ExtraBold) }
            }
        }
        IconButton(
            onClick = onClose,
            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.22f)),
        ) { Icon(Icons.Default.Close, contentDescription = "Close Recap", tint = Color.White) }
    }
}

/** Phone top bar: gradient "Recap" pill. */
@Composable
fun RecapPill(onClick: () -> Unit) {
    Box(
        Modifier.padding(horizontal = 4.dp).clip(RoundedCornerShape(999.dp)).background(RecapPillBrush)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text("✦ Recap", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
    }
}

/** TV: one slide at a time; left/right moves, back closes. */
@Composable
fun TvRecapScreen(api: LanternApi, palette: LanternPalette, onClose: () -> Unit) {
    val (recap, error) = rememberRecap(api)
    var index by remember { mutableIntStateOf(0) }
    val slides = recap?.slides.orEmpty()
    val focus = remember { FocusRequester() }
    BackHandler(onBack = onClose)
    LaunchedEffect(recap) { runCatching { focus.requestFocus() } }
    val id = slides.getOrNull(index)?.id ?: "intro"
    Box(
        Modifier.fillMaxSize().background(slideBrush(id))
            .focusRequester(focus)
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (e.key) {
                    Key.DirectionRight, Key.DirectionCenter, Key.Enter -> {
                        if (index < slides.size - 1) index++ else if (e.key != Key.DirectionRight) onClose()
                        true
                    }
                    Key.DirectionLeft -> { if (index > 0) index--; true }
                    else -> false
                }
            }
            .focusable()
            .padding(horizontal = 96.dp, vertical = 48.dp),
    ) {
        if (recap == null) {
            Text(error ?: "Loading your Recap...", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Center))
        } else {
            Dots(slides.size, index, Modifier.fillMaxWidth())
            AnimatedContent(targetState = index, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "recap") { i ->
                SlideBody(slides[i], big = 96.sp, scale = 1.4f, modifier = Modifier.fillMaxSize().padding(top = 32.dp, bottom = 48.dp).widthIn(max = 900.dp))
            }
            Text(
                "◀ ▶ to move  ·  Back to close",
                color = Color.White.copy(alpha = 0.75f),
                fontSize = 16.sp,
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }
    }
}
