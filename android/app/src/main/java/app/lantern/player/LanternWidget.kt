package app.lantern.player

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.appwidget.AppWidgetManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.ColorFilter
import androidx.glance.layout.ContentScale
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The home screen widget (phones only). One responsive layout: small is the cover and a play or pause button; wide
 * adds the title, the author or chapter and a progress bar. What it shows comes from [WidgetSync.currentView], which
 * applies the sign-in and "Who's listening?" rules every time it draws, so a signed-out phone or a shared phone at the
 * picker shows no book, cover or progress of anyone.
 */
class LanternWidget : GlanceAppWidget() {
    companion object {
        private val SMALL = DpSize(110.dp, 56.dp)
        private val WIDE = DpSize(250.dp, 56.dp)
    }

    override val sizeMode = SizeMode.Responsive(setOf(SMALL, WIDE))

    /**
     * Glance keeps a drawing session alive for a while and does not run this again for an update in that time, so the
     * content follows [WidgetSync.drawing] instead of what was read here. Otherwise a pause, or a sign-out, would keep
     * showing the old book until the session ended.
     */
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        WidgetSync.reload(context)
        provideContent {
            val drawing by WidgetSync.drawing.collectAsState()
            WidgetContent(context, drawing.view, drawing.cover)
        }
    }
}

class LanternWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = LanternWidget()

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        WidgetSync.refresh()
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        WidgetSync.refresh()
    }
}

// ---- Look: the Lantern palette, light and dark ----

private val Light = lanternPaletteFor(AppThemeMode.LIGHT)
private val Dark = lanternPaletteFor(AppThemeMode.DARK)

private fun pick(day: Color, night: Color) = ColorProvider(day = day, night = night)

private val BgColor = pick(Light.bg, Dark.bg)
private val AltColor = pick(Light.alt, Dark.alt)
private val InkColor = pick(Light.ink, Dark.ink)
private val MutedColor = pick(Light.muted, Dark.muted)
private val AccentColor = pick(Light.accentFill, Dark.accentFill)
private val OnAccentColor = pick(Light.onAccent, Dark.onAccent)
private val TrackColor = pick(Light.meterTrack, Dark.meterTrack)
private val DangerColor = pick(Light.dangerInk, Dark.dangerInk)

private val CoverSize = 56.dp
/** The least size of anything tapped: 48 dp. */
private val Target = 48.dp

private fun openAppIntent(context: Context): Intent = appLaunchIntent(context, television = false)

private fun openBookIntent(context: Context, slug: String): Intent =
    Intent(context, MainActivity::class.java)
        .setAction(ACTION_OPEN_BOOK)
        .putExtra(EXTRA_WIDGET_SLUG, slug)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

@Composable
private fun WidgetContent(context: Context, view: WidgetView, cover: Bitmap?) {
    val wide = LocalSize.current.width >= 200.dp
    val root = GlanceModifier.fillMaxSize().appWidgetBackground().background(BgColor).cornerRadius(24.dp).padding(8.dp)
    Box(modifier = root, contentAlignment = Alignment.Center) {
        when (view) {
            WidgetView.Choose -> Notice(context, WIDGET_CHOOSE_TEXT)
            is WidgetView.Pick -> Notice(context, view.message ?: WIDGET_PICK_TEXT)
            is WidgetView.Book -> BookRow(context, view, cover, wide)
        }
    }
}

/** Text only; a tap opens the app. */
@Composable
private fun Notice(context: Context, text: String) {
    Box(
        modifier = GlanceModifier.fillMaxSize().clickable(actionStartActivity(openAppIntent(context))).semantics { contentDescription = "$text. Opens Lantern." },
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = TextStyle(color = InkColor, fontSize = 14.sp, fontWeight = FontWeight.Bold), maxLines = 2)
    }
}

@Composable
private fun BookRow(context: Context, view: WidgetView.Book, cover: Bitmap?, wide: Boolean) {
    val book = view.book
    val openBook: Action = actionStartActivity(openBookIntent(context, book.slug))
    Row(modifier = GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        // A small widget has no room for both: a refusal takes the cover's place there.
        if (wide || view.message == null) {
            val coverModifier = GlanceModifier.size(CoverSize).cornerRadius(12.dp).clickable(openBook)
            if (cover != null) {
                Image(
                    provider = ImageProvider(cover),
                    contentDescription = "Cover of ${book.title}. Opens the book.",
                    contentScale = ContentScale.Crop,
                    modifier = coverModifier,
                )
            } else {
                Box(modifier = coverModifier.background(AltColor).semantics { contentDescription = "${book.title}. Opens the book." }) {}
            }
            Spacer(GlanceModifier.width(10.dp))
        }
        if (wide || view.message != null) {
            Column(modifier = GlanceModifier.defaultWeight().clickable(openBook), verticalAlignment = Alignment.CenterVertically) {
                if (view.message != null) {
                    Text(view.message, style = TextStyle(color = DangerColor, fontSize = 13.sp, fontWeight = FontWeight.Bold), maxLines = 3)
                } else {
                    Text(book.title, style = TextStyle(color = InkColor, fontSize = 14.sp, fontWeight = FontWeight.Bold), maxLines = 1)
                    if (book.subtitle.isNotBlank()) {
                        Text(book.subtitle, style = TextStyle(color = MutedColor, fontSize = 12.sp), maxLines = 1)
                    }
                    Spacer(GlanceModifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = book.fraction,
                        modifier = GlanceModifier.fillMaxWidth().height(6.dp)
                            .semantics { contentDescription = "Listened ${(book.fraction * 100).toInt()} percent" },
                        color = AccentColor,
                        backgroundColor = TrackColor,
                    )
                }
            }
        } else {
            Spacer(GlanceModifier.defaultWeight())
        }
        Spacer(GlanceModifier.width(8.dp))
        PlayButton(book.playing)
    }
}

/** A 48 dp round button. The tap runs [WidgetButtonCallback], which decides again from the live state. */
@Composable
private fun PlayButton(playing: Boolean) {
    val label = if (playing) "Pause" else "Play"
    Box(
        modifier = GlanceModifier.size(Target).cornerRadius(Target / 2).background(AccentColor)
            .clickable(actionRunCallback<WidgetButtonCallback>())
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            provider = ImageProvider(if (playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play),
            contentDescription = null,
            colorFilter = ColorFilter.tint(OnAccentColor),
            modifier = GlanceModifier.size(24.dp),
        )
    }
}

// ---- The button ----

/**
 * Play or pause from the widget, with the app process alive or not.
 *
 * Android 12 and later stop an app in the background from starting a foreground service, which playback needs. A
 * tap on a widget is one of the user actions that lifts that for a short while: the system sends this callback's
 * broadcast with a temporary allowance. So this does everything inside that one callback, with no trampoline
 * activity, no job and no second hop: the launcher checks (rest, shelf, story lock, offline) and the start of the
 * playback service run one after the other, and the whole thing gives up after [WIDGET_START_TIMEOUT_MS], before the
 * allowance is gone, with a short "try again". Pausing needs none of this.
 *
 * Nothing about the tap is trusted: the button decides from the stored view and the live sign-in and picker rules,
 * not from anything in an intent, and the launcher checks the book's rights again.
 */
class WidgetButtonCallback : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val app = context.applicationContext
        val api = LanternApi.shared(app)
        val person = api.signedInUserId
        val view = WidgetSync.currentView(app)
        when (val button = widgetButton(view)) {
            WidgetButton.OpenApp -> if (person != null) WidgetSync.showMessage(person, WIDGET_CHOOSE_TEXT)
            WidgetButton.Pause -> runCatching { PlaybackLauncher.pause(app) }
            is WidgetButton.Play -> {
                val slug = widgetSlugFrom(button.slug)
                val result = if (slug == null || person == null || !CarSource.shared(app).accessOpen()) {
                    LaunchResult.SignedOut
                } else {
                    withTimeoutOrNull(WIDGET_START_TIMEOUT_MS) { PlaybackLauncher.playOrResume(app, slug) }
                }
                // The person may have changed while this ran: nothing is said to or about the next one.
                val text = if (result == null) WIDGET_TRY_AGAIN_TEXT else widgetRefusalText(result)
                if (api.signedInUserId == person) WidgetSync.showMessage(person, text)
            }
        }
        WidgetSync.refresh()
    }
}
