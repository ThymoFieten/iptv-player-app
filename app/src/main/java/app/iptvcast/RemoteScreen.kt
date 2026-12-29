package app.iptvcast

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.iptvcast.convert.Offer

private val ink = Ink.onAmber

@Composable
private fun Centered(text: String, style: TextStyle, modifier: Modifier = Modifier) = Text(text, modifier.fillMaxWidth(), ink, style = style, textAlign = TextAlign.Center)

/** Everything about the TV, on amber. It also works for something that another phone started. */
@Composable
fun RemoteScreen(model: AppModel) {
    val video = model.tvVideo
    val starting = model.tvStarting != null
    val now = model.nowOnTv.takeUnless { starting }
    val openDialog = LocalCastDialog.current
    BoxWithConstraints(Modifier.fillMaxSize().background(Ink.amber).statusBarsPadding().navigationBarsPadding()) {
        val space = maxHeight
        Column(Modifier.verticalScroll(rememberScrollState()).heightIn(min = space), Arrangement.SpaceBetween) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                RoundButton(Icons.down, "Close the remote", model::back, tint = ink)
                Text(model.castDevice?.name.orEmpty(), Modifier.weight(1f), ink, style = Type.name, textAlign = TextAlign.Center)
                RoundButton(Icons.cast, "Disconnect or choose another TV", openDialog, tint = ink)
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
                if (video != null) {
                    if (video.isLive) Logo(video, 148.dp) else Poster(video.heading, video.image, Modifier.width(196.dp), 14.dp)
                }
                Titles(model, video, now)
                if (starting) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(0.6f), color = ink, trackColor = Color(0x331F1500))
                    Centered("Starting. This can take a moment.", Type.label)
                } else if (now == null) {
                    Centered(model.playError ?: "Nothing is playing.", Type.strong)
                }
            }
            Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 24.dp), Arrangement.spacedBy(20.dp)) {
                if (now == null && !starting && video != null) DarkButton("Play again", Icons.play, { model.playOnTv(video) })
                if (now != null && now.durationMs > 0) MovieControls(model, now)
                if (now != null && video?.isLive == false) LanguageButton(model)
                if (video?.isLive == true) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        DarkButton("Previous channel", Icons.up, { model.zap(-1) }, model.neighbour(-1) != null)
                        DarkButton("Next channel", Icons.down, { model.zap(1) }, model.neighbour(1) != null)
                    }
                }
                if (video?.episode != null && model.neighbour(1) != null) DarkButton("Next episode", Icons.forward, { model.zap(1) })
                if (video?.episode != null) {
                    AutoplaySwitch(model, ink, Ink.amber)
                    if (model.autoplay) Credits(model, video)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (video != null) OutlineButton("To phone", Icons.phone, Modifier.weight(1f), model::moveToPhone)
                    OutlineButton("Stop TV", Icons.stop, Modifier.weight(1f)) {
                        model.stopTv()
                        model.back()
                    }
                }
                if (video != null && !video.isLive) Centered("You can use other apps while this plays. Just don't close this one.", Type.small)
            }
        }
    }
}

/** Tells which subtitles are on, and opens the choice. */
@Composable
private fun LanguageButton(model: AppModel) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    var open by remember { mutableStateOf(false) }
    val chosen = model.tvOffer?.let { it.subtitles.getOrNull(it.subtitle) }
    OutlineButton(if (chosen == null) "Subtitles and sound" else "Subtitles: ${chosen.name}", Icons.subtitles, Modifier.fillMaxWidth()) { open = true }
    model.subtitleProblem?.let { Centered(it, Type.small) }
    if (open) TvLanguageDialog(model) { open = false }
}

/** Why there are no subtitles to choose, in words for someone who may be looking at some. */
fun noSubtitlesForTv(offer: Offer) = if (offer.pictures > 0) "The subtitles in this video are pictures, which the TV cannot show. They do work on your phone." else NO_SUBTITLES

@Composable
private fun TvLanguageDialog(model: AppModel, onClose: () -> Unit) {
    val offer = model.tvOffer
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Subtitles and sound") },
        confirmButton = { TextButton(onClose) { Text("Done") } },
        dismissButton = { if (offer == null) TextButton({ model.findLanguages(); onClose() }) { Text("Look for languages") } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (offer == null) {
                    Text("The TV plays this file directly, so your phone has not seen which languages are in it. To look, the video starts again at the same place and then goes through your phone.")
                    return@Column
                }
                Text("Subtitles", style = Type.strong)
                if (offer.subtitles.isEmpty()) {
                    Text(noSubtitlesForTv(offer), color = Ink.muted, style = Type.small)
                } else {
                    Option("Off", offer.subtitle < 0) { model.chooseSubtitles(-1) }
                    offer.subtitles.forEachIndexed { i, choice -> Option(choice.name, offer.subtitle == i) { model.chooseSubtitles(i) } }
                }
                Text("Sound", Modifier.padding(top = 12.dp), style = Type.strong)
                if (offer.sounds.size > 1) Text("Another language starts the video again at the same place.", color = Ink.muted, style = Type.small)
                offer.sounds.forEachIndexed { i, choice ->
                    Option(choice.name, offer.sound == i) {
                        if (i != offer.sound) {
                            model.chooseSound(i)
                            onClose()
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun Titles(model: AppModel, video: Video?, now: NowOnTv?) = Column(horizontalAlignment = Alignment.CenterHorizontally) {
    val title = Modifier.semantics { heading() }.padding(vertical = 4.dp)
    if (video?.isLive == true) {
        val time = currentSeconds()
        val programmes = upcoming(model, video, time)
        val current = programmes.firstOrNull()?.takeIf { it.isOn(time) }
        if (current != null) Centered(video.name, Type.strong)
        Centered(current?.title ?: video.name, Type.screen, title)
        if (current != null) Centered("Until ${clock(current.stop)}", Type.name)
        programmes.firstOrNull { it.start > time }?.let { Centered("Next: ${clock(it.start)} ${it.title}", Type.name, Modifier.padding(top = 12.dp)) }
    } else {
        Centered(video?.heading ?: now?.title.orEmpty(), Type.screen, title)
        video?.episode?.let { Centered(it.full, Type.name) }
    }
}

/** The files do not say where the credits start, so the user shows it once for every show. */
@Composable
private fun Credits(model: AppModel, video: Video) {
    val length = model.creditsMs(video)
    if (length == 0L) {
        Text("Tap Next episode when the credits start. From then on, this show skips its credits by itself.", color = ink, style = Type.small)
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Skips the credits, ${duration(length)} before the end.", Modifier.weight(1f), ink, style = Type.small)
            TextButton({ model.forgetCredits(video) }) { Text("Don't skip", color = ink, style = Type.name) }
        }
    }
}

@Composable
private fun MovieControls(model: AppModel, now: NowOnTv) {
    Column { Seek(now.positionMs, now.durationMs, ink, Color(0x551F1500)) { model.seekTv(it) } }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        SkipButton("-30", "Back 30 seconds") { model.seekTv((now.positionMs - 30_000).coerceAtLeast(0)) }
        Surface(model::toggleTvPause, Modifier.size(88.dp), shape = CircleShape, color = ink, contentColor = Ink.amber) {
            Box(contentAlignment = Alignment.Center) { Icon(if (now.paused) Icons.play else Icons.pause, if (now.paused) "Resume" else "Pause", Modifier.size(36.dp)) }
        }
        SkipButton("+30", "Forward 30 seconds") { model.seekTv(now.positionMs + 30_000) }
    }
}

@Composable
private fun SkipButton(text: String, label: String, onClick: () -> Unit) =
    Surface(onClick, Modifier.size(72.dp).semantics { contentDescription = label }, shape = CircleShape, color = Color.Transparent, contentColor = ink, border = BorderStroke(2.dp, ink)) {
        Box(contentAlignment = Alignment.Center) { Text(text, style = Type.strong) }
    }

@Composable
private fun DarkButton(text: String, icon: ImageVector, onClick: () -> Unit, enabled: Boolean = true) = Surface(
    onClick, Modifier.fillMaxWidth(), enabled, shape = RoundedCornerShape(22.dp),
    color = if (enabled) ink else Color(0x331F1500), contentColor = if (enabled) Ink.amber else ink,
) {
    Row(Modifier.heightIn(min = 72.dp), Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(26.dp))
        Text(text, style = Type.section)
    }
}

@Composable
private fun OutlineButton(text: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) =
    Surface(onClick, modifier, shape = CircleShape, color = Color.Transparent, contentColor = ink, border = BorderStroke(2.dp, ink)) {
        Row(Modifier.heightIn(min = 52.dp), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(20.dp))
            Text(text, style = Type.name)
        }
    }
