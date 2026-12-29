package app.iptvcast

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
fun LoginScreen(model: AppModel) {
    val saved = model.savedLogin
    val busy = model.busy
    if (busy && saved.password.isNotEmpty()) {
        Column(Modifier.fillMaxSize(), Arrangement.spacedBy(24.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
            AppBadge()
            CircularProgressIndicator(color = Ink.text)
            Text("Loading channels…", style = Type.strong)
            DownloadsCard(model, Modifier.padding(horizontal = 24.dp)) // Also there without internet.
        }
        return
    }
    var server by rememberSaveable { mutableStateOf(saved.server) }
    var username by rememberSaveable { mutableStateOf(saved.username) }
    var password by rememberSaveable { mutableStateOf(saved.password) }
    var showPassword by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 32.dp),
        Arrangement.spacedBy(16.dp),
    ) {
        AppBadge()
        Text("Connect your TV subscription", Modifier.semantics { heading() }, style = Type.screen)
        Text("Fill in the Xtream details from your provider.", color = Ink.muted, style = Type.body)
        model.error?.let { Text(it, color = Ink.error, style = Type.label) }
        DownloadsCard(model)
        Field(server, { server = it }, "Server address", placeholder = "http://example.com:8080", keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri))
        Field(username, { username = it }, "Username", keyboard = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false))
        Field(
            password, { password = it }, "Password", keyboard = KeyboardOptions(keyboardType = KeyboardType.Password),
            visual = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            trailing = { RoundButton(Icons.eye, if (showPassword) "Hide password" else "Show password", { showPassword = !showPassword }, tint = if (showPassword) Ink.text else Ink.muted) },
        )
        BigButton(
            if (busy) "Loading channels…" else "Connect", null, { model.login(Login(server, username, password)) }, color = Ink.text,
            enabled = !busy && server.isNotBlank() && username.isNotBlank() && password.isNotBlank(),
        )
        TextButton({ model.open(Screen.Feedback(model.error)) }) { Text("Report a problem or idea") }
        Text("Your details stay on this phone. They are only sent to your provider and your Chromecast.", color = Ink.muted, style = Type.small)
    }
}

@Composable
private fun AppBadge() = Box(Modifier.size(64.dp).clip(RoundedCornerShape(20.dp)).background(Ink.amber), Alignment.Center) {
    Icon(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(112.dp), Ink.onAmber)
}

/** The two ways to watch something, the TV first. */
@Composable
private fun PlayButtons(model: AppModel, video: Video, siblings: List<Entry>, what: String) {
    val device = model.castDevice
    val openDialog = LocalCastDialog.current
    if (model.castAvailable) {
        BigButton("$what on ${device?.name ?: "TV"}", Icons.cast, {
            if (device != null) {
                model.sendToTv(video, siblings)
            } else {
                model.playWhenConnected(video, siblings)
                openDialog()
            }
        }, color = Ink.amber)
    }
    BigButton(if (what == "Play") "Watch on this phone" else "$what on this phone", Icons.phone, { model.watchOnPhone(video, siblings) })
}

@Composable
private fun Picture(model: AppModel, image: String?, height: Int) = Box {
    Still(image, Modifier.fillMaxWidth().height(height.dp))
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(8.dp), Arrangement.SpaceBetween) {
        RoundButton(Icons.back, "Back", model::back, Modifier.clip(CircleShape).background(Ink.overVideo), Ink.text)
        CastButton(model, Modifier.clip(CircleShape).background(Ink.overVideo))
    }
}

@Composable
private fun Heading(model: AppModel, entry: Entry, facts: String) = Row {
    Column(Modifier.weight(1f)) {
        Text(entry.name, Modifier.semantics { heading() }, style = Type.screen)
        if (facts.isNotEmpty()) Text(facts, Modifier.padding(top = 6.dp), Ink.muted, style = Type.label)
    }
    Star(model, entry)
}

@Composable
fun MovieScreen(model: AppModel, movie: Video) {
    LaunchedEffect(movie) { model.loadMovie(movie) }
    val info = model.movies[movie.key]
    val alone = listOf(movie)
    LazyColumn(Modifier.fillMaxSize()) {
        item { Picture(model, info?.backdrop ?: movie.image, 300) }
        item {
            Column(Modifier.padding(20.dp), Arrangement.spacedBy(16.dp)) {
                val facts = listOfNotNull(info?.year, info?.genre, info?.minutes?.takeIf { it > 0 }?.let(::minutes)).filter { it.isNotBlank() }
                // Many providers put the year in the name already.
                Heading(model, movie, facts.filterNot { it == info?.year && it in movie.name }.joinToString(", "))
                val watched = model.watched(movie)?.takeIf { !it.done }
                val started = movie.key in model.positions
                if (started && watched != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Progress(watched.fraction, height = 4.dp)
                        Text(watched.status, color = Ink.muted, style = Type.small)
                    }
                }
                PlayButtons(model, movie, alone, if (started) "Continue" else "Play")
                DownloadButton(model, movie)
                if (started) TextButton({ model.startOver(movie, alone) }) { Text("Start over from the beginning", color = Ink.text) }
                info?.plot?.takeIf { it.isNotBlank() }?.let { Text(it, style = Type.body) }
                QualityCheck(model, movie)
            }
        }
        val more = model.catalogs[Section.MOVIES]?.byCategory?.get(movie.categoryId).orEmpty().filter { it.key != movie.key }.take(20)
        if (more.isNotEmpty()) {
            item {
                SectionTitle("More like this")
                LazyRow(Modifier.padding(bottom = 20.dp), contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(more) { Poster(it.name, it.image, Modifier.width(112.dp).clickable { model.openEntry(it, more) }) }
                }
            }
        }
    }
}

@Composable
fun SeriesScreen(model: AppModel, series: Series) {
    val details = model.details[series.key]
    val seasons = details?.seasons.orEmpty()
    val episodes = seasons.flatMap { it.episodes }
    val next = model.nextEpisode(series)
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val season = seasons.firstOrNull { it.number == (chosen ?: next?.episode?.season) } ?: seasons.firstOrNull()
    LazyColumn(Modifier.fillMaxSize()) {
        item { Picture(model, details?.backdrop ?: series.image, 230) }
        item {
            Column(Modifier.padding(20.dp), Arrangement.spacedBy(14.dp)) {
                Heading(model, series, listOfNotNull(details?.genre?.takeIf { it.isNotBlank() }, "${seasons.size} seasons".takeIf { seasons.size > 1 }).joinToString(", "))
                model.error?.let { Text(it, color = Ink.error, style = Type.label) }
                if (details == null) {
                    if (model.busy) CircularProgressIndicator(color = Ink.text) else BigButton("Try again", null, { model.back(); model.openSeries(series) })
                } else if (episodes.isEmpty()) {
                    Text("No episodes here.", color = Ink.muted)
                }
                val first = next ?: episodes.firstOrNull()
                if (first != null) PlayButtons(model, first, episodes, if (next == null) "Play episode ${first.episode?.number}" else "Continue episode ${next.episode?.number}")
                if (first != null) AutoplaySwitch(model, Ink.text, Ink.ground)
                details?.plot?.takeIf { it.isNotBlank() }?.let { Text(it, style = Type.body) }
            }
        }
        if (seasons.size > 1) {
            item {
                LazyRow(Modifier.padding(bottom = 12.dp), contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(seasons) { Pill("Season ${it.number}", it == season) { chosen = it.number } }
                }
            }
        }
        items(season?.episodes.orEmpty()) { EpisodeRow(model, it, episodes, it.key == next?.key) }
        item { Box(Modifier.height(20.dp)) }
    }
}

@Composable
private fun EpisodeRow(model: AppModel, video: Video, siblings: List<Entry>, next: Boolean) {
    val episode = video.episode ?: return
    val watched = model.watched(video)
    Row(
        Modifier.fillMaxWidth().background(if (next) Ink.surface else Ink.ground).clickable { model.watch(video, siblings) }.padding(start = 20.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
    ) {
        Text(episode.number, Modifier.width(36.dp), if (next) Ink.text else Ink.muted, style = Type.title, textAlign = TextAlign.Center)
        Column(Modifier.weight(1f)) {
            Text(episode.shortTitle, style = Type.strong, maxLines = 2)
            if (watched != null) Text(if (watched.done) "Watched" else watched.status, color = Ink.muted, style = Type.small)
            if (watched != null && !watched.done) Progress(watched.fraction, Modifier.padding(top = 6.dp))
        }
        DownloadIcon(model, video)
    }
}

@Composable
fun QualityCheck(model: AppModel, video: Video) = Column {
    TextButton({ model.checkQuality(video) }, enabled = !model.busy) { Text("Check picture quality", color = Ink.muted) }
    model.quality(video)?.let { Text(it, Modifier.padding(horizontal = 12.dp), Ink.muted, style = Type.small) }
}

@Composable
fun ReportScreen(model: AppModel) = Column(Modifier.fillMaxSize().statusBarsPadding()) {
    val context = LocalContext.current
    val report = model.report()
    BackHeader("Playback report", model::back)
    Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 20.dp), Arrangement.spacedBy(12.dp)) {
        Text("Everything you play is listed here. This text does not contain your server address, username or password.", color = Ink.muted)
        BigButton("Share or copy report", null, {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
            context.startActivity(Intent.createChooser(send, "Share report"))
        }, color = Ink.text)
        if (model.castDevice != null) {
            BigButton(if (model.checkingTv == null) "Check what this TV can play" else "Checking the TV", null, model::checkTv, enabled = model.checkingTv == null)
            Text(model.checkingTv ?: "Shows short test clips on the TV for a minute or two. The result goes into the report.", color = Ink.muted)
        }
        TextButton(model::clearReport) { Text("Clear played videos") }
        SelectionContainer { Text(report, style = Type.small) }
    }
}
