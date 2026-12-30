package app.iptvcast

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Opens Google's own dialog to pick or disconnect a Chromecast. */
val LocalCastDialog = staticCompositionLocalOf<() -> Unit> { {} }

@Composable
fun Line(text: String, style: TextStyle, modifier: Modifier = Modifier, color: Color = Color.Unspecified) =
    Text(text, modifier, color = color, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)

@Composable
fun RoundButton(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current, iconSize: Dp = 24.dp) =
    IconButton(onClick, modifier.size(48.dp)) { Icon(icon, label, Modifier.size(iconSize), tint) }

/** Goes to the remote while the TV plays something, and otherwise to the list of TVs. */
@Composable
fun CastButton(model: AppModel, modifier: Modifier = Modifier) {
    if (!model.castAvailable) return
    val device = model.castDevice
    val openDialog = LocalCastDialog.current
    val playing = device != null && (model.nowOnTv != null || model.tvStarting != null)
    val label = if (device == null) "Choose a TV" else "Connected to ${device.name}"
    RoundButton(Icons.cast, label, { if (playing) model.openRemote() else openDialog() }, modifier, if (device == null) Ink.text else Ink.amber)
}

@Composable
fun Star(model: AppModel, entry: Entry) =
    StarButton(model.isFavourite(entry), "${entry.name} to favourites", "${entry.name} from favourites") { model.toggleFavourite(entry) }

@Composable
fun StarButton(on: Boolean, add: String, remove: String, onClick: () -> Unit) =
    RoundButton(if (on) Icons.starred else Icons.star, if (on) "Remove $remove" else "Add $add", onClick, iconSize = 22.dp)

@Composable
fun BigButton(text: String, icon: ImageVector?, onClick: () -> Unit, modifier: Modifier = Modifier, color: Color = Ink.raised, enabled: Boolean = true) {
    val onColor = if (color.luminance() > 0.3f) Ink.onAmber else Ink.text
    Button(
        onClick, modifier.fillMaxWidth().heightIn(min = 54.dp), enabled,
        colors = ButtonDefaults.buttonColors(color, onColor, Ink.raised, Ink.muted),
    ) {
        if (icon != null) Icon(icon, null, Modifier.padding(end = 10.dp).size(22.dp))
        Text(text, style = Type.strong, textAlign = TextAlign.Center)
    }
}

@Composable
fun Pill(text: String, selected: Boolean, onClick: () -> Unit) = Surface(
    selected, onClick, Modifier.height(44.dp), shape = CircleShape,
    color = if (selected) Ink.text else Color.Transparent, contentColor = if (selected) Ink.ground else Ink.text,
    border = BorderStroke(1.dp, if (selected) Ink.text else Ink.line),
) { Box(Modifier.padding(horizontal = 16.dp), Alignment.Center) { Line(text, Type.label) } }

@Composable
fun SectionTitle(text: String, action: String? = null, onAction: () -> Unit = {}) =
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Line(text, Type.section, Modifier.weight(1f).semantics { heading() })
        if (action != null) TextButton(onAction, Modifier.semantics { contentDescription = "$action: $text" }) { Text(action, color = Ink.muted, style = Type.label) }
    }

@Composable
fun Progress(fraction: Float, modifier: Modifier = Modifier, track: Color = Ink.line, height: Dp = 3.dp) =
    Box(modifier.fillMaxWidth().height(height).clip(CircleShape).background(track)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f)).background(Ink.text))
    }

private val tileColors = listOf(0xFFE4572E, 0xFFF2E3C6, 0xFF2F6FDE, 0xFF9CC2FF, 0xFF7A2E8E, 0xFFC9303E, 0xFF8CC63F, 0xFFF0A24B).map(::Color)

private fun withoutCountry(name: String) = name.split(':', *LanguageMarks.BARS.toCharArray()).last { it.isNotBlank() || it == name }.trim()

/** The name of a channel without the country in front, for narrow places. */
val Entry.shortName get() = withoutCountry(name)

/** Up to two letters for a channel without a logo. Skips a country in front, such as "NL┃". */
fun initials(name: String): String {
    val words = withoutCountry(name).split(' ', '-').filter { word -> word.any(Char::isLetterOrDigit) }
    return words.take(2).joinToString("") { word -> word.first(Char::isLetterOrDigit).uppercase() }.ifEmpty { "TV" }
}

/** A channel logo, or its initials while there is none. */
@Composable
fun Logo(channel: Entry, size: Dp, modifier: Modifier = Modifier) {
    var loaded by remember(channel.image) { mutableStateOf(false) }
    val color = tileColors[Math.floorMod(channel.name.hashCode(), tileColors.size)]
    Box(modifier.size(size).clip(RoundedCornerShape(size / 4)).background(if (loaded) Ink.raised else color), Alignment.Center) {
        if (!loaded) {
            val textColor = if (color.luminance() > 0.3f) Ink.ground else Color.White
            Text(initials(channel.name), color = textColor, fontSize = (size.value * 0.38f).sp, fontWeight = FontWeight.ExtraBold, style = Type.strong)
        }
        if (channel.image != null) {
            AsyncImage(channel.image, null, Modifier.fillMaxSize().padding(size / 10), onSuccess = { loaded = true }, contentScale = ContentScale.Fit)
        }
    }
}

/** A movie or series cover, or its name while there is none. */
@Composable
fun Poster(name: String, image: String?, modifier: Modifier = Modifier, corner: Dp = 8.dp) {
    var loaded by remember(image) { mutableStateOf(false) }
    Box(modifier.aspectRatio(2f / 3f).clip(RoundedCornerShape(corner)).background(Ink.raised), Alignment.Center) {
        if (!loaded) Text(name, Modifier.padding(8.dp), Ink.text, style = Type.smallStrong, textAlign = TextAlign.Center, maxLines = 5, overflow = TextOverflow.Ellipsis)
        if (image != null) AsyncImage(image, null, Modifier.fillMaxSize(), onSuccess = { loaded = true }, contentScale = ContentScale.Crop)
    }
}

/** Fills a wide box with a cover or a scene. */
@Composable
fun Still(image: String?, modifier: Modifier) = Box(modifier.background(Ink.raised)) {
    if (image != null) AsyncImage(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.Center)
}

@Composable
fun Field(
    value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier, placeholder: String? = null,
    keyboard: KeyboardOptions = KeyboardOptions.Default,
    visual: VisualTransformation = VisualTransformation.None,
    trailing: @Composable (() -> Unit)? = null,
) = OutlinedTextField(
    value, onChange, modifier.fillMaxWidth(), label = { Text(label) }, placeholder = placeholder?.let { { Text(it, color = Ink.muted) } },
    singleLine = true, shape = RoundedCornerShape(16.dp), keyboardOptions = keyboard, visualTransformation = visual, trailingIcon = trailing,
    colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Ink.surface, unfocusedContainerColor = Ink.surface),
)

@Composable
fun SearchField(value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier) =
    Field(value, onChange, label, modifier.padding(horizontal = 20.dp), trailing = {
        if (value.isEmpty()) Icon(Icons.search, null, tint = Ink.muted) else RoundButton(Icons.close, "Clear", { onChange("") })
    })

@Composable
fun Note(text: String) = Text(text, Modifier.padding(horizontal = 20.dp, vertical = 12.dp), Ink.muted, style = Type.body)

/** The heading of the screens behind the tabs. */
@Composable
fun BackHeader(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) =
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        RoundButton(Icons.back, "Back", onBack)
        Line(title, Type.title, Modifier.weight(1f).semantics { heading() })
        actions()
    }

/** Loads the guide of a channel once it is on screen for a moment, and gives what is still to come. */
@Composable
fun upcoming(model: AppModel, channel: Video, now: Long): List<Programme> {
    LaunchedEffect(channel.id, now) {
        delay(400) // Skips the channels that only scroll past.
        model.loadGuide(channel)
    }
    return model.guide(channel).filter { it.stop > now }
}

fun Programme.isOn(now: Long) = start <= now && now < stop

fun Programme.fraction(now: Long) = (now - start).toFloat() / (stop - start)

/** The current time in seconds, refreshed often enough for the guide. */
@Composable
fun currentSeconds(): Long {
    val now by produceState(System.currentTimeMillis() / 1000) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis() / 1000
        }
    }
    return now
}

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")

fun clock(seconds: Long): String = clockFormat.format(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()))

fun duration(ms: Long): String {
    val seconds = ms / 1000
    val minutesAndSeconds = "%02d:%02d".format(seconds / 60 % 60, seconds % 60)
    return if (seconds >= 3600) "${seconds / 3600}:$minutesAndSeconds" else minutesAndSeconds
}

fun minutes(total: Int): String = if (total < 60) "$total min" else "${total / 60} h" + if (total % 60 > 0) " ${total % 60} min" else ""

fun timeLeft(positionMs: Long, durationMs: Long) = "${minutes(((durationMs - positionMs) / 60_000).toInt().coerceAtLeast(1))} left"

val Watched.status get() = if (durationMs > 0) timeLeft(positionMs, durationMs) else "Continue at ${duration(positionMs)}"

val Episode.label get() = "Season $season, episode $number"

val Episode.shortTitle get() = title.ifEmpty { "Episode $number" }

val Episode.full get() = if (title.isEmpty()) label else "$label, $title"

/** How the player and the remote name a video. */
val Video.heading get() = episode?.show?.name ?: name

/** Uses only [color] and [ground], because amber is for the TV. */
@Composable
fun AutoplaySwitch(model: AppModel, color: Color, ground: Color) = Row(
    Modifier.fillMaxWidth().toggleable(model.autoplay, role = Role.Switch, onValueChange = model::changeAutoplay).heightIn(min = 48.dp),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    Text("Play the next episode automatically", Modifier.weight(1f), color, style = Type.name)
    Switch(
        model.autoplay, null,
        colors = SwitchDefaults.colors(
            checkedThumbColor = ground, checkedTrackColor = color, checkedBorderColor = color,
            uncheckedThumbColor = color, uncheckedTrackColor = Color.Transparent, uncheckedBorderColor = color,
        ),
    )
}
