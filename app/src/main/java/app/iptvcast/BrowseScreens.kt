package app.iptvcast

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.LocalTime

@Composable
private fun TabHeader(model: AppModel, title: String, actions: @Composable () -> Unit = {}) =
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, top = 12.dp, end = 8.dp, bottom = 8.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Line(title, Type.screen, Modifier.weight(1f).semantics { heading() })
        actions()
        CastButton(model)
    }

private val listPadding = PaddingValues(bottom = 20.dp)
private val rowPadding = PaddingValues(horizontal = 20.dp)

/** Stands in for a list that is not there yet. Returns true once it is. */
@Composable
private fun ready(model: AppModel, section: Section): Boolean {
    if (section in model.catalogs) return true
    if (model.isLoading(section)) {
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp), color = Ink.text, trackColor = Ink.line)
        Note("Loading ${section.title.replaceFirstChar(Char::lowercase)}…")
    } else {
        Note("This list did not load.")
        BigButton("Try again", null, { model.load(section) }, Modifier.padding(horizontal = 20.dp))
    }
    return false
}

// Home

@Composable
fun HomeTab(model: AppModel) {
    val hour = LocalTime.now().hour
    TabHeader(model, if (hour < 5) "Good night" else if (hour < 12) "Good morning" else if (hour < 18) "Good afternoon" else "Good evening") { HomeMenu(model) }
    val now = currentSeconds()
    val favourites = model.favourites(Section.LIVE).filterIsInstance<Video>()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding, verticalArrangement = Arrangement.spacedBy(20.dp)) {
        val unfinished = model.continueWatching
        if (unfinished.isNotEmpty()) {
            item {
                SectionTitle("Continue watching")
                LazyRow(contentPadding = rowPadding, horizontalArrangement = Arrangement.spacedBy(12.dp)) { items(unfinished) { ContinueCard(model, it) } }
            }
        }
        if (model.downloads.items.isNotEmpty()) item { DownloadsCard(model, Modifier.padding(horizontal = 20.dp)) }
        if (Section.LIVE in model.catalogs) item {
            SectionTitle("Favourites on now", "See all".takeIf { favourites.isNotEmpty() }) {
                model.choose(Section.LIVE, Group.Favourites)
                model.openTab(Tab.LIVE)
            }
            if (favourites.isEmpty()) {
                Note("Tap the star next to a channel, and it shows up here.")
                BigButton("Choose channels", Icons.live, { model.openTab(Tab.LIVE) }, Modifier.padding(horizontal = 20.dp))
            }
            Column(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(10.dp)) {
                for (pair in favourites.take(6).chunked(2)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (channel in pair) ChannelCard(model, channel, favourites, now, Modifier.weight(1f))
                        if (pair.size == 1) Box(Modifier.weight(1f))
                    }
                }
            }
        }
        // Movies and series take turns, so that both are in view.
        val picks = listOf(Section.MOVIES, Section.SERIES).map { model.entries(it, Group.Recommended) }
        val mixed = (0 until picks.maxOf { it.size }).flatMap { place -> picks.mapNotNull { it.getOrNull(place) } }
        if (mixed.isNotEmpty()) item { PosterRow(model, model.suggestionsTitle, mixed) }
        for ((section, title) in listOf(Section.MOVIES to "New movies", Section.SERIES to "New series")) {
            val newest = model.entries(section, Group.Newest)
            if (newest.isNotEmpty()) item { PosterRow(model, title, newest) { showAll(model, section, Group.Newest) } }
        }
    }
}

private fun showAll(model: AppModel, section: Section, group: Group) {
    model.choose(section, group)
    model.openTab(Tab.entries.first { it.section == section })
}

@Composable
private fun HomeMenu(model: AppModel) {
    var open by remember { mutableStateOf(false) }
    Box {
        RoundButton(Icons.more, "Menu", { open = true })
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text("Reload lists") }, onClick = { open = false; model.reload() })
            DropdownMenuItem({ Text("Languages") }, onClick = { open = false; model.open(Screen.Languages) })
            DropdownMenuItem({ Text("Downloads") }, onClick = { open = false; model.open(Screen.Downloads) })
            DropdownMenuItem({ Text("Report a problem or idea") }, onClick = { open = false; model.open(Screen.Feedback(model.error ?: model.playError)) })
            DropdownMenuItem({ Text("Playback report") }, onClick = { open = false; model.open(Screen.Report) })
            val app = LocalContext.current.applicationContext as? App
            if (app != null) DropdownMenuItem({ Text("Check for updates") }, onClick = { open = false; app.updater.check() })
            DropdownMenuItem({ Text("Log out") }, onClick = { open = false; model.logout() })
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ContinueCard(model: AppModel, item: Watched) {
    var menu by remember { mutableStateOf(false) }
    val episode = item.video.episode
    val backdrop = if (episode != null) model.details[episode.show.key]?.backdrop else model.movies[item.video.key]?.backdrop
    Column(
        Modifier.width(216.dp).combinedClickable(
            onLongClickLabel = "Remove from this list",
            onLongClick = { menu = true },
            onClick = { model.openEntry(episode?.show ?: item.video, emptyList()) },
        ),
    ) {
        Box(Modifier.size(216.dp, 122.dp).clip(RoundedCornerShape(12.dp))) {
            Still(backdrop ?: item.video.image, Modifier.fillMaxSize())
            if (item.durationMs > 0) Progress(item.fraction, Modifier.align(Alignment.BottomCenter).padding(10.dp), Ink.overVideo, 4.dp)
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Remove from this list") }, onClick = { menu = false; model.forget(item) })
            }
        }
        Line(item.video.heading, Type.name, Modifier.padding(top = 8.dp))
        Line(episode?.label ?: item.status, Type.small, color = Ink.muted)
    }
}

@Composable
private fun ChannelCard(model: AppModel, channel: Video, siblings: List<Entry>, now: Long, modifier: Modifier) {
    val current = upcoming(model, channel, now).firstOrNull()?.takeIf { it.isOn(now) }
    Surface({ model.watch(channel, siblings) }, modifier, shape = RoundedCornerShape(16.dp), color = Ink.surface, contentColor = Ink.text) {
        Column(Modifier.padding(12.dp), Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Logo(channel, 36.dp)
                Line(channel.shortName, Type.smallStrong, color = Ink.muted)
            }
            Column {
                Line(current?.title ?: "Watch live", Type.name)
                Line(current?.let { "Until ${clock(it.stop)}" } ?: "No guide", Type.small, color = Ink.muted)
            }
            Progress(current?.fraction(now) ?: 0f)
        }
    }
}

@Composable
private fun PosterRow(model: AppModel, title: String, entries: List<Entry>, onAll: (() -> Unit)? = null) = Column {
    SectionTitle(title, "See all".takeIf { onAll != null }, onAll ?: {})
    LazyRow(contentPadding = rowPadding, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(entries.take(20)) { PosterCard(model, it, entries, Modifier.width(112.dp)) }
    }
}

@Composable
private fun PosterCard(model: AppModel, entry: Entry, siblings: List<Entry>, modifier: Modifier) = Column(modifier.clickable { model.openEntry(entry, siblings) }) {
    Poster(entry.name, entry.image)
    // The real covers do not always show a readable name.
    Line(entry.name, Type.small, Modifier.padding(top = 6.dp), Ink.muted)
}

// Groups

@Composable
private fun GroupPills(model: AppModel, section: Section) {
    val selected = model.group(section)
    val shown = model.quickGroups(section)
    LazyRow(Modifier.padding(vertical = 8.dp), contentPadding = rowPadding, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Surface({ model.open(Screen.Groups(section)) }, Modifier.size(44.dp), shape = CircleShape, color = Ink.raised, contentColor = Ink.text) {
                Box(contentAlignment = Alignment.Center) { Icon(Icons.list, "All groups", Modifier.size(20.dp)) }
            }
        }
        if (section != Section.LIVE) item { Pill("All", selected == Group.All) { model.choose(section, Group.All) } }
        // A group from the full list comes first, so that it is clear what the list shows.
        val other = (selected as? Group.Of)?.category?.takeIf { it !in shown }
        if (other != null) item { Pill(other.name, true) {} }
        if (selected == Group.Newest) item { Pill("Just added", true) {} }
        if (selected == Group.Recommended) item { Pill(model.suggestionsTitle, true) {} }
        item { Pill("Favourites", selected == Group.Favourites) { model.choose(section, Group.Favourites) } }
        items(shown) { Pill(it.name, selected == Group.Of(it)) { model.choose(section, Group.Of(it)) } }
    }
}

@Composable
fun GroupsScreen(model: AppModel, section: Section) = Column(Modifier.fillMaxSize().statusBarsPadding()) {
    var filter by rememberSaveable { mutableStateOf("") }
    BackHeader("Groups", model::back)
    SearchField(filter, { filter = it }, "Find a group")
    Text(
        "Starred groups come first in ${section.title}, so you can skip the ones you never watch.",
        Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp), Ink.muted, style = Type.small,
    )
    HiddenNote(model, listOf(section))
    val catalog = model.catalogs[section] ?: return@Column
    val unit = if (section == Section.LIVE) "channels" else section.title.lowercase()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding) {
        items(catalog.categories.filter { it.name.contains(filter.trim(), ignoreCase = true) }) { category ->
            Row(Modifier.padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(
                    Modifier.weight(1f).clickable {
                        model.choose(section, Group.Of(category))
                        model.back()
                    }.padding(start = 20.dp, top = 8.dp, bottom = 8.dp),
                ) {
                    Text(category.name, style = Type.strong)
                    val size = catalog.byCategory[category.id].orEmpty().size
                    Text(if (size == 1 && section != Section.SERIES) "1 ${unit.removeSuffix("s")}" else "$size $unit", color = Ink.muted, style = Type.small)
                }
                StarButton(model.isStarred(section, category), "${category.name} to the starred groups", "${category.name} from the starred groups") {
                    model.toggleStarred(section, category)
                }
            }
        }
    }
}

// Live

@Composable
fun LiveTab(model: AppModel) {
    var guide by rememberSaveable { mutableStateOf(false) }
    TabHeader(model, "Live")
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).clip(RoundedCornerShape(14.dp)).background(Ink.surface).padding(4.dp)) {
        for ((label, value) in listOf("Channels" to false, "TV guide" to true)) {
            val selected = guide == value
            Box(
                Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp)).background(if (selected) Ink.raised else Ink.surface)
                    .selectable(selected, role = Role.Tab) { guide = value },
                Alignment.Center,
            ) { Line(label, Type.name, color = if (selected) Ink.text else Ink.muted) }
        }
    }
    if (!ready(model, Section.LIVE)) return
    GroupPills(model, Section.LIVE)
    val channels = model.entries(Section.LIVE, model.group(Section.LIVE)).filterIsInstance<Video>()
    if (channels.isEmpty()) Note("Tap the star next to a channel to add it here.")
    // A new list starts at the top.
    key(model.group(Section.LIVE)) {
        if (guide) GuideGrid(model, channels) else ChannelList(model, channels)
    }
}

@Composable
private fun ChannelList(model: AppModel, channels: List<Video>) {
    val now = currentSeconds()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding) { items(channels) { ChannelRow(model, it, channels, now) } }
}

@Composable
private fun ChannelRow(model: AppModel, channel: Video, siblings: List<Entry>, now: Long) {
    val programmes = upcoming(model, channel, now)
    val current = programmes.firstOrNull()?.takeIf { it.isOn(now) }
    val next = programmes.firstOrNull { it.start > now }
    Row(Modifier.padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).clickable { model.watch(channel, siblings) }.padding(start = 20.dp, top = 10.dp, bottom = 10.dp),
            Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
        ) {
            Logo(channel, 52.dp)
            Column(Modifier.weight(1f)) {
                if (current == null) {
                    Line(channel.name, Type.strong)
                } else {
                    Line(channel.name, Type.smallStrong, color = Ink.muted)
                    Line(current.title, Type.strong)
                    Progress(current.fraction(now), Modifier.padding(vertical = 5.dp))
                }
                if (next != null) Line("${clock(next.start)} ${next.title}", Type.small, color = Ink.muted)
            }
        }
        Star(model, channel)
    }
}

private const val MINUTE_WIDTH = 3
private const val GUIDE_HOURS = 6

@Composable
private fun GuideGrid(model: AppModel, channels: List<Video>) {
    val now = currentSeconds()
    val start = now - now % 1800
    val end = start + GUIDE_HOURS * 3600
    val scroll = rememberScrollState() // One for all rows, so that they move together.
    var asked by remember { mutableStateOf<Pair<Video, Programme>?>(null) }
    fun width(seconds: Long) = (seconds / 60f * MINUTE_WIDTH).dp

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Today", Modifier.width(72.dp), style = Type.smallStrong, textAlign = TextAlign.Center)
        Box(Modifier.weight(1f).horizontalScroll(scroll)) {
            Row(Modifier.padding(vertical = 8.dp)) {
                for (time in start until end step 1800) Line(clock(time), Type.smallStrong, Modifier.width(width(1800)).padding(start = 10.dp), Ink.muted)
            }
            Box(Modifier.align(Alignment.BottomStart).offset(x = width(now - start) - 5.dp).size(10.dp, 4.dp).clip(CircleShape).background(Ink.text))
        }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(channels) { channel ->
            val programmes = upcoming(model, channel, now).filter { it.start < end }
            Row(Modifier.height(64.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.width(72.dp).height(64.dp).clickable(onClickLabel = "Watch ${channel.name}") { model.watch(channel, channels) }
                        .semantics(mergeDescendants = true) { },
                    Alignment.Center,
                ) { Logo(channel, 44.dp) }
                Box(Modifier.weight(1f).horizontalScroll(scroll)) {
                    Box(Modifier.width(width(end - start)).height(64.dp)) {
                        if (programmes.isEmpty()) Text(channel.name, Modifier.align(Alignment.CenterStart).padding(start = 10.dp), Ink.muted, style = Type.small)
                        for (programme in programmes) {
                            val from = maxOf(programme.start, start)
                            val on = programme.isOn(now)
                            val passed = width(now - from)
                            Column(
                                Modifier.offset(x = width(from - start)).width(width(minOf(programme.stop, end) - from)).height(64.dp).padding(end = 4.dp)
                                    .clip(RoundedCornerShape(10.dp)).background(if (on) Ink.raised else Ink.surface)
                                    .drawBehind { if (on) drawRect(Ink.passed, size = Size(passed.toPx(), size.height)) }
                                    .clickable { if (on) model.watch(channel, channels) else asked = channel to programme }
                                    .padding(horizontal = 10.dp),
                                Arrangement.Center,
                            ) {
                                Line(programme.title, if (on) Type.label else Type.small)
                                Line("${clock(programme.start)} to ${clock(programme.stop)}", Type.tiny, color = Ink.muted)
                            }
                        }
                    }
                }
            }
        }
    }
    asked?.let { (channel, programme) ->
        AlertDialog(
            onDismissRequest = { asked = null },
            title = { Text(programme.title) },
            text = { Text("${clock(programme.start)} to ${clock(programme.stop)} on ${channel.name}" + programme.description.let { if (it.isBlank()) "" else "\n\n$it" }) },
            confirmButton = { TextButton({ asked = null }) { Text("Close") } },
            dismissButton = { TextButton({ asked = null; model.watch(channel, channels) }) { Text("Watch channel now") } },
        )
    }
}

// Movies and series

@Composable
fun LibraryTab(model: AppModel, tab: Tab, section: Section) {
    TabHeader(model, tab.title)
    if (!ready(model, section)) return
    GroupPills(model, section)
    val group = model.group(section)
    if (group != Group.All) {
        val entries = model.entries(section, group)
        if (entries.isEmpty()) Note("Open something and tap the star to add it here.")
        key(group) {
            LazyVerticalGrid(
                GridCells.Adaptive(100.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
            ) { items(entries) { PosterCard(model, it, entries, Modifier) } }
        }
        return
    }
    val last = model.continueWatching.firstOrNull { if (section == Section.SERIES) it.video.episode != null else it.video.kind == Kind.MOVIE }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding, verticalArrangement = Arrangement.spacedBy(20.dp)) {
        if (last != null) item { ContinueHero(model, last) }
        val picks = model.entries(section, Group.Recommended)
        if (picks.isNotEmpty()) item { PosterRow(model, model.suggestionsTitle, picks) { model.choose(section, Group.Recommended) } }
        val newest = model.entries(section, Group.Newest)
        if (newest.isNotEmpty()) item { PosterRow(model, "Just added", newest) { model.choose(section, Group.Newest) } }
        items(model.quickGroups(section)) { category ->
            PosterRow(model, category.name, model.entries(section, Group.Of(category))) { model.choose(section, Group.Of(category)) }
        }
        item { BigButton("All groups", Icons.list, { model.open(Screen.Groups(section)) }, Modifier.padding(horizontal = 20.dp)) }
    }
}

@Composable
private fun ContinueHero(model: AppModel, item: Watched) {
    val episode = item.video.episode
    val backdrop = if (episode != null) model.details[episode.show.key]?.backdrop else model.movies[item.video.key]?.backdrop
    Surface(
        { model.openEntry(episode?.show ?: item.video, emptyList()) }, Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        shape = RoundedCornerShape(20.dp), color = Ink.surface, contentColor = Ink.text,
    ) {
        Column {
            Still(backdrop ?: item.video.image, Modifier.fillMaxWidth().height(190.dp))
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Line(item.video.heading, Type.title)
                Line("Continue" + (episode?.let { " season ${it.season}, episode ${it.number}" } ?: if (item.durationMs > 0) ", ${item.status}" else ""), Type.small, color = Ink.muted)
                if (item.durationMs > 0) Progress(item.fraction, Modifier.padding(top = 8.dp))
            }
        }
    }
}

// Search

@Composable
fun SearchTab(model: AppModel) {
    TabHeader(model, "Search")
    SearchField(model.query, model::search, "Channels, programmes, movies, series")
    val missing = Section.entries.filter { it !in model.catalogs }
    if (missing.any(model::isLoading)) Note("Still loading ${missing.joinToString(" and ") { it.title.replaceFirstChar(Char::lowercase) }}…")
    val found = model.found ?: return
    if (found.isEmpty) {
        Note("Nothing matches “${model.query.trim()}”.")
        HiddenNote(model, Section.entries)
    }
    val now = currentSeconds()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 8.dp, bottom = 20.dp)) {
        if (found.channels.isNotEmpty()) {
            item { SectionTitle("Channels") }
            items(found.channels) { ChannelRow(model, it as Video, found.channels, now) }
        }
        if (found.programmes.isNotEmpty()) {
            item { SectionTitle("On TV") }
            items(found.programmes) { (channel, programme) ->
                val time = if (programme.isOn(now)) "On now" else "At ${clock(programme.start)}"
                ResultRow(programme.title, "$time, ${channel.name}", { model.watch(channel, listOf(channel)) }) { Logo(channel, 52.dp) }
            }
        }
        for ((title, entries) in listOf("Movies" to found.movies, "Series" to found.series)) {
            if (entries.isEmpty()) continue
            item { SectionTitle(title) }
            items(entries) { entry -> ResultRow(entry.name, null, { model.openEntry(entry, entries) }) { Poster("", entry.image, Modifier.width(52.dp), 6.dp) } }
        }
    }
}

@Composable
private fun ResultRow(title: String, detail: String?, onClick: () -> Unit, picture: @Composable () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 8.dp),
    Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
) {
    picture()
    Column(Modifier.weight(1f)) {
        Text(title, style = Type.strong, maxLines = 2)
        if (detail != null) Line(detail, Type.small, color = Ink.muted)
    }
}
