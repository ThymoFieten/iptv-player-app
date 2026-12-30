package app.iptvcast

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import java.util.Locale

/** Movies and episodes always fill the screen. A channel does so when the phone is turned sideways. */
@Composable
fun isFullScreen(screen: Screen.Watch) = !screen.video.isLive || LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

/** The height of a line of subtitles in the small window, as a part of the picture. In the app it is about 0.05. */
private const val SMALL_WINDOW_TEXT = 0.09f

private data class Playing(val paused: Boolean, val positionMs: Long, val durationMs: Long)

/** What the phone plays, twice a second. */
@Composable
private fun playing(player: Player): Playing {
    fun read() = Playing(!player.playWhenReady, player.currentPosition, player.duration.coerceAtLeast(0))
    val state by produceState(read(), player) {
        while (true) {
            value = read()
            delay(500)
        }
    }
    return state
}

@OptIn(UnstableApi::class)
@Composable
private fun Picture(model: AppModel, modifier: Modifier) = AndroidView(
    factory = {
        PlayerView(it).apply {
            useController = false
            player = model.player
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
        }
    },
    modifier = modifier.onGloballyPositioned {
        // On the way back to the app, the video grows to where it came from.
        if (!model.inSmallWindow) model.phonePlace = it.boundsInWindow().run { Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt()) }
    },
    onRelease = { it.player = null },
    update = {
        val small = model.inSmallWindow
        // A paused video in a corner should not keep the phone on.
        it.keepScreenOn = !small || model.floating.plays
        // Subtitles shrink with the picture, until nobody can read them.
        if (small) it.subtitleView?.setFractionalTextSize(SMALL_WINDOW_TEXT) else it.subtitleView?.setUserDefaultTextSize()
    },
)

/** On a phone that is held sideways, [Activity.setRequestedOrientation] alone would jump straight back, so it leaves the video as well. */
private fun leaveFullScreen(activity: Activity?, model: AppModel, live: Boolean) {
    val asked = activity?.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    if (!live || !asked) model.back()
}

@Composable
private fun Modifier.overVideo() = clip(CircleShape).background(Ink.overVideo)

@Composable
private fun VideoButton(icon: ImageVector?, label: String, size: Dp, onClick: () -> Unit, text: String? = null) =
    Surface(onClick, Modifier.size(size), shape = CircleShape, color = Ink.overVideo, contentColor = Ink.text) {
        Box(Modifier.semantics(mergeDescendants = true) {}, Alignment.Center) {
            if (icon != null) Icon(icon, label, Modifier.size(size * 0.45f))
            if (text != null) Text(text, Modifier.semantics { contentDescription = label }, style = Type.strong)
        }
    }

@Composable
fun FullScreenVideo(model: AppModel, screen: Screen.Watch) {
    val video = screen.video
    val activity = LocalActivity.current
    BackHandler { leaveFullScreen(activity, model, video.isLive) }
    DisposableEffect(activity) {
        if (!video.isLive) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val bars = activity?.window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            bars?.show(WindowInsetsCompat.Type.systemBars())
            // Other screens, such as the remote, turn with the phone again.
            if (model.screen !is Screen.Watch) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    val state = playing(model.player)
    var controls by remember { mutableStateOf(true) }
    var touches by remember { mutableIntStateOf(0) }
    var choosing by remember { mutableStateOf(false) }
    val failed = model.playError != null
    LaunchedEffect(controls, touches, state.paused, choosing, failed) {
        if (controls && !state.paused && !choosing && !failed) {
            delay(4_000)
            controls = false
        }
    }
    fun touched(action: () -> Unit) = { touches++; action() }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Picture(model, Modifier.fillMaxSize())
        Box(
            Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null, onClickLabel = if (controls) "Hide the controls" else "Show the controls") {
                controls = !controls
            },
        )
        if (model.inSmallWindow) {
            // Buttons do not work in there. Android puts its own over the picture.
            model.playError?.let { Text(it, Modifier.align(Alignment.Center).background(Ink.overVideo).padding(8.dp), Ink.text, style = Type.tiny) }
            return@Box
        }
        val left = state.durationMs - state.positionMs
        if (!controls && video.episode != null && state.durationMs > 0 && left < 120_000 && model.neighbour(1) != null) {
            Surface(
                { model.zap(1) }, Modifier.align(Alignment.BottomEnd).windowInsetsPadding(WindowInsets.displayCutout).padding(28.dp),
                shape = CircleShape, color = Ink.text, contentColor = Ink.ground,
            ) { Text("Next episode", Modifier.padding(horizontal = 24.dp, vertical = 14.dp), style = Type.name) }
        }
        if (!controls) return@Box
        Row(
            Modifier.fillMaxWidth().background(Ink.overVideo).windowInsetsPadding(WindowInsets.displayCutout).padding(horizontal = 16.dp, vertical = 10.dp),
            Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
        ) {
            RoundButton(Icons.back, "Leave full screen", { leaveFullScreen(activity, model, video.isLive) }, tint = Ink.text)
            Column(Modifier.weight(1f)) {
                val now = currentSeconds()
                val programme = if (video.isLive) upcoming(model, video, now).firstOrNull()?.takeIf { it.isOn(now) } else null
                Line(programme?.title ?: video.heading, Type.section, color = Ink.text)
                val detail = if (programme != null) video.name else video.episode?.let { it.full }
                if (detail != null) Line(detail, Type.label, color = Ink.muted)
            }
            RoundButton(Icons.subtitles, "Sound and subtitles", touched { choosing = true }, tint = Ink.text)
            TvPill(model, video, screen.siblings)
        }
        Column(Modifier.align(Alignment.Center), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
            model.playError?.let { Text(it, Modifier.overVideo().padding(horizontal = 20.dp, vertical = 10.dp), Ink.text) }
            Row(horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
                val player = model.player
                if (video.isLive) {
                    if (model.neighbour(-1) != null) VideoButton(Icons.back, "Previous channel", 60.dp, touched { model.zap(-1) })
                } else {
                    VideoButton(null, "Back 30 seconds", 60.dp, touched { player.seekTo((state.positionMs - 30_000).coerceAtLeast(0)) }, "-30")
                }
                val stopped = state.paused || failed || model.phoneVideo == null
                VideoButton(if (stopped) Icons.play else Icons.pause, if (stopped) "Play" else "Pause", 80.dp, touched {
                    if (failed || model.phoneVideo == null) model.playOnPhone(video) else player.playWhenReady = state.paused
                })
                if (video.isLive) {
                    if (model.neighbour(1) != null) VideoButton(Icons.forward, "Next channel", 60.dp, touched { model.zap(1) })
                } else {
                    VideoButton(null, "Forward 30 seconds", 60.dp, touched { player.seekTo(state.positionMs + 30_000) }, "+30")
                }
            }
        }
        if (!video.isLive) {
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Ink.overVideo).windowInsetsPadding(WindowInsets.displayCutout).padding(horizontal = 28.dp, vertical = 8.dp)) {
                Seek(state.positionMs, state.durationMs, Ink.text, Color(0xFF5A6B63), onDrag = { touches++ }) { model.player.seekTo(it) }
                if (video.episode != null && model.neighbour(1) != null) {
                    TextButton(touched { model.zap(1) }, Modifier.align(Alignment.End)) { Text("Next episode", color = Ink.text) }
                }
            }
        }
    }
    if (choosing && !model.inSmallWindow) TrackDialog(model.player) { choosing = false }
}

/** A slider for the position, with the times below it. */
@Composable
fun Seek(positionMs: Long, durationMs: Long, color: Color, track: Color, onDrag: () -> Unit = {}, onSeek: (Long) -> Unit) {
    // While a finger is on the slider, it follows the finger and not the video.
    var dragged by remember { mutableStateOf<Float?>(null) }
    if (durationMs <= 0) return
    val position = dragged ?: positionMs.toFloat()
    Slider(
        position.coerceIn(0f, durationMs.toFloat()),
        onValueChange = { dragged = it; onDrag() },
        onValueChangeFinished = { dragged?.let { onSeek(it.toLong()) }; dragged = null },
        modifier = Modifier.semantics { contentDescription = "Position" },
        valueRange = 0f..durationMs.toFloat(),
        colors = SliderDefaults.colors(thumbColor = color, activeTrackColor = color, inactiveTrackColor = track),
    )
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        Text(duration(position.toLong()), color = color, style = Type.label)
        Text(timeLeft(position.toLong(), durationMs), color = color, style = Type.label)
        Text(duration(durationMs), color = color, style = Type.label)
    }
}

@Composable
private fun TvPill(model: AppModel, video: Video, siblings: List<Entry>) {
    if (!model.castAvailable) return
    val openDialog = LocalCastDialog.current
    Surface({ model.playWhenConnected(video, siblings); openDialog() }, shape = CircleShape, color = Ink.amber, contentColor = Ink.onAmber) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 20.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Icon(Icons.cast, null, Modifier.size(20.dp))
            Text("Play on TV", style = Type.name)
        }
    }
}

/** Many videos have subtitles drawn into the picture. The app cannot see those, so it must not claim that there are none. */
const val NO_SUBTITLES = "No separate subtitles in this video. If you do see some, they are part of the picture and can't be turned off."

/** Chooses between the languages and subtitles that the video itself contains. */
@OptIn(UnstableApi::class)
@Composable
private fun TrackDialog(player: Player, onClose: () -> Unit) {
    val groups = player.currentTracks.groups
    var changes by remember { mutableIntStateOf(0) }
    fun name(group: Tracks.Group, track: Int, fallback: String): String {
        val format = group.getTrackFormat(track)
        val language = format.language?.takeIf { it != "und" }?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH) }
        return listOfNotNull(language, format.label?.takeIf { it != language }).joinToString(", ").ifEmpty { fallback }
    }
    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClose) { Text("Done") } },
        title = { Text("Sound and subtitles") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                changes // Reads the choice again after a tap.
                val parameters = player.trackSelectionParameters
                fun choose(change: androidx.media3.common.TrackSelectionParameters.Builder.() -> Unit) {
                    player.trackSelectionParameters = parameters.buildUpon().apply(change).build()
                    changes++
                }
                for ((type, title) in listOf(C.TRACK_TYPE_AUDIO to "Sound", C.TRACK_TYPE_TEXT to "Subtitles")) {
                    val options = groups.filter { it.type == type }.flatMap { group -> (0 until group.length).filter(group::isTrackSupported).map { group to it } }
                    Text(title, Modifier.padding(top = 8.dp), style = Type.strong)
                    if (options.isEmpty()) Text(if (type == C.TRACK_TYPE_TEXT) NO_SUBTITLES else "None in this video.", color = Ink.muted, style = Type.small)
                    val off = type == C.TRACK_TYPE_TEXT && (C.TRACK_TYPE_TEXT in parameters.disabledTrackTypes || options.none { (group, track) -> chosen(parameters, group, track) })
                    if (type == C.TRACK_TYPE_TEXT && options.isNotEmpty()) Option("Off", off) { choose { setTrackTypeDisabled(type, true) } }
                    options.forEachIndexed { index, (group, track) ->
                        Option(name(group, track, "$title ${index + 1}"), !off && chosen(parameters, group, track)) {
                            choose {
                                setTrackTypeDisabled(type, false)
                                setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, track))
                            }
                        }
                    }
                }
            }
        },
    )
}

@OptIn(UnstableApi::class)
private fun chosen(parameters: androidx.media3.common.TrackSelectionParameters, group: Tracks.Group, track: Int): Boolean {
    val override = parameters.overrides.values.firstOrNull { it.type == group.type }
    return if (override != null) override.mediaTrackGroup == group.mediaTrackGroup && track in override.trackIndices else group.isTrackSelected(track)
}

@Composable
fun Option(text: String, selected: Boolean, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, null, Modifier.padding(end = 12.dp))
        Text(text)
    }

/** A live channel on the phone, held upright. */
@Composable
fun WatchScreen(model: AppModel, screen: Screen.Watch) = Column(Modifier.fillMaxSize().statusBarsPadding()) {
    val channel = screen.video
    val activity = LocalActivity.current
    val now = currentSeconds()
    val programmes = upcoming(model, channel, now)
    val current = programmes.firstOrNull()?.takeIf { it.isOn(now) }
    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
        Picture(model, Modifier.fillMaxSize())
        if (model.phoneVideo == null || model.playError != null) {
            Box(Modifier.align(Alignment.Center)) { VideoButton(Icons.play, "Play on this phone", 72.dp, { model.playOnPhone(channel) }) }
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), Arrangement.SpaceBetween) {
            RoundButton(Icons.back, "Back", model::back, Modifier.overVideo(), Ink.text)
            RoundButton(Icons.fullScreen, "Full screen", { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }, Modifier.overVideo(), Ink.text)
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Column(Modifier.padding(20.dp), Arrangement.spacedBy(16.dp)) {
            model.playError?.let { Text(it, color = Ink.error, style = Type.label) }
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Logo(channel, 52.dp)
                Column(Modifier.weight(1f)) {
                    if (current != null) Line(channel.name, Type.label, color = Ink.muted)
                    Text(current?.title ?: channel.name, Modifier.semantics { heading() }, style = Type.title)
                }
                Star(model, channel)
            }
            if (current != null) {
                Column {
                    Progress(current.fraction(now), height = 4.dp)
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), Arrangement.SpaceBetween) {
                        Text(clock(current.start), color = Ink.muted, style = Type.small)
                        Text(timeLeft(now * 1000, current.stop * 1000), color = Ink.muted, style = Type.small)
                        Text(clock(current.stop), color = Ink.muted, style = Type.small)
                    }
                }
            }
            if (model.castAvailable) {
                val openDialog = LocalCastDialog.current
                BigButton("Play on TV", Icons.cast, { model.playWhenConnected(channel, screen.siblings); openDialog() }, color = Ink.amber)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for ((label, step) in listOf("Previous" to -1, "Next" to 1)) {
                    val other = model.neighbour(step)
                    if (other == null) Box(Modifier.weight(1f)) else NeighbourCard(label, other, Modifier.weight(1f)) { model.zap(step) }
                }
            }
            if (current != null && current.description.isNotBlank()) Text(current.description, style = Type.body)
        }
        val later = programmes.filter { it.start > now }
        if (later.isNotEmpty()) SectionTitle("Later on ${channel.shortName}")
        for (programme in later) {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 10.dp)) {
                Text(clock(programme.start), Modifier.width(60.dp), Ink.muted, style = Type.label)
                Text(programme.title, style = Type.strong)
            }
        }
        Box(Modifier.padding(horizontal = 8.dp, vertical = 12.dp)) { QualityCheck(model, channel) }
    }
}

@Composable
private fun NeighbourCard(label: String, channel: Video, modifier: Modifier, onClick: () -> Unit) =
    Surface(onClick, modifier, shape = RoundedCornerShape(16.dp), color = Ink.surface, contentColor = Ink.text) {
        Row(Modifier.padding(12.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Logo(channel, 36.dp)
            Column {
                Text(label, color = Ink.muted, style = Type.tiny)
                Line(channel.shortName, Type.label)
            }
        }
    }
