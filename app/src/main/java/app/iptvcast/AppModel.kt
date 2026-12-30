package app.iptvcast

import android.app.Application
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import app.iptvcast.convert.Languages
import app.iptvcast.convert.Offer
import app.iptvcast.convert.QualityCheck
import app.iptvcast.convert.StreamConverter
import app.iptvcast.convert.UnsupportedVideo
import app.iptvcast.convert.Way
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow

sealed interface Screen {
    data object LoginForm : Screen
    data object Home : Screen
    data class Groups(val section: Section) : Screen
    data class MovieDetails(val movie: Video) : Screen
    data class ShowDetails(val series: Series) : Screen
    /** [siblings] is the list the video was opened from, for next and previous. */
    data class Watch(val video: Video, val siblings: List<Entry>) : Screen
    /** The controls of what the TV plays. */
    data object Remote : Screen
    data object Report : Screen
    /** [problem] is the error that was on screen. */
    data class Feedback(val problem: String?) : Screen
    data object Downloads : Screen
    data object Languages : Screen
}

enum class Tab(val title: String, val section: Section? = null) {
    HOME("Home"), LIVE("Live", Section.LIVE), MOVIES("Movies", Section.MOVIES), SERIES("Series", Section.SERIES), SEARCH("Search")
}

/** What a list of channels, movies or series shows. */
sealed interface Group {
    /** Rows with something from every group. Not for live channels. */
    data object All : Group
    data object Favourites : Group
    data object Newest : Group
    data object Recommended : Group
    data class Of(val category: Category) : Group
}

data class Found(val programmes: List<Pair<Video, Programme>>, val channels: List<Entry>, val movies: List<Entry>, val series: List<Entry>) {
    val isEmpty get() = programmes.isEmpty() && channels.isEmpty() && movies.isEmpty() && series.isEmpty()
}

/** One way to fetch a video. With [convert], this phone repackages the file for the Chromecast. */
data class Attempt(val extension: String, val castType: String, val convert: Boolean = false)

// HLS is tried twice, because a provider can need a moment to notice that the previous stream stopped.
private val hls = Attempt("m3u8", MimeTypes.APPLICATION_M3U8)
private val liveAttempts = listOf(hls, hls, Attempt("ts", MimeTypes.VIDEO_MP2T))

fun phoneAttempts(video: Video): List<Attempt> {
    if (video.isLive) return liveAttempts
    val file = Attempt(video.extension, MimeTypes.VIDEO_MP4)
    return listOf(file, file)
}

/** With [convertOnly] the TV cannot or should not fetch the file itself. */
fun tvAttempts(video: Video, convertOnly: Boolean = false): List<Attempt> {
    if (video.isLive) return liveAttempts
    val file = Attempt(video.extension, MimeTypes.VIDEO_MP4)
    val converted = Attempt(video.extension, MimeTypes.APPLICATION_M3U8, convert = true)
    // Only mp4 files are worth trying as they are: a Chromecast refuses mkv.
    return if (!convertOnly && video.extension in listOf("mp4", "m4v", "mov")) listOf(file, converted, converted) else listOf(converted, converted, converted)
}

private class TvCheck(val label: String, val clip: String, val way: Way)

private const val CHECK_MS = 30_000L
private val TV_CHECKS = listOf(
    TvCheck("HEVC HD", "check-hevc-hd.mkv", Way.DASH),
    TvCheck("HEVC HD", "check-hevc-hd.mkv", Way.FILE),
    TvCheck("HEVC 4K", "check-hevc-4k.mkv", Way.DASH),
    TvCheck("HEVC 4K", "check-hevc-4k.mkv", Way.DASH_MODEST),
    TvCheck("HEVC 4K HDR", "check-hevc-4k-hdr.mkv", Way.DASH),
    TvCheck("HEVC 4K HDR", "check-hevc-4k-hdr.mkv", Way.DASH_MODEST),
    TvCheck("HEVC 4K HDR", "check-hevc-4k-hdr.mkv", Way.HLS_MODEST),
    TvCheck("HEVC 4K HDR", "check-hevc-4k-hdr.mkv", Way.FILE),
)

/** What we learned about playing one video. */
data class PlayResult(val name: String, val codecs: String? = null, val phone: String? = null, val tv: String? = null, val quality: String? = null, val subtitles: String? = null) {
    fun toJson(): String = JSONObject().put("name", name).put("codecs", codecs).put("phone", phone).put("tv", tv).put("quality", quality).put("subtitles", subtitles).toString()

    companion object {
        fun fromJson(text: String): PlayResult {
            val json = JSONObject(text)
            fun field(name: String) = json.optString(name).ifEmpty { null }
            return PlayResult(json.getString("name"), field("codecs"), field("phone"), field("tv"), field("quality"), field("subtitles"))
        }
    }
}

/** How far a movie or episode was watched. [durationMs] is 0 if unknown. */
data class Watched(
    val video: Video, val positionMs: Long, val durationMs: Long, val done: Boolean = false,
    /** The episode after this one, if there is one. */
    val next: Video? = null,
) {
    val fraction get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    companion object {
        fun listToJson(list: List<Watched>): String = JSONArray(list.map { it.toJson() }).toString()

        fun listFromJson(text: String): List<Watched> {
            val json = try {
                JSONArray(text)
            } catch (_: JSONException) {
                return emptyList()
            }
            return (0 until json.length()).map { fromJson(json.getJSONObject(it)) }
        }

        private fun Watched.toJson() = video.toJson()
            .put("position", positionMs).put("duration", durationMs).put("done", done).put("next", next?.toJson())

        private fun fromJson(json: JSONObject) =
            Watched(videoFromJson(json), json.getLong("position"), json.getLong("duration"), json.getBoolean("done"), json.optJSONObject("next")?.let(::videoFromJson))
    }
}

internal fun Video.toJson(): JSONObject = JSONObject()
    .put("kind", kind.name).put("id", id).put("name", name).put("category", categoryId)
    .put("image", image).put("extension", extension)
    .put("episode", episode?.let {
        JSONObject().put("show", it.show.id).put("name", it.show.name).put("category", it.show.categoryId).put("image", it.show.image)
            .put("season", it.season).put("number", it.number).put("title", it.title)
    })

internal fun videoFromJson(json: JSONObject): Video {
    fun JSONObject.image() = optString("image").ifEmpty { null }
    val episode = json.optJSONObject("episode")?.let {
        val show = Series(it.getString("show"), it.getString("name"), it.getString("category"), it.image())
        Episode(show, it.getString("season"), it.getString("number"), it.getString("title"))
    }
    return Video(
        Kind.valueOf(json.getString("kind")), json.getString("id"), json.getString("name"), json.getString("category"),
        json.image(), json.getString("extension"), episode = episode,
    )
}

/** Compares keys, because a video from the history lacks some of the details of one from a list. */
fun List<Entry>.indexOfKey(entry: Entry) = indexOfFirst { it.key == entry.key }

@OptIn(UnstableApi::class)
class AppModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("login", Context.MODE_PRIVATE)
    private val store = ListStore(File(app.noBackupFilesDir, "lists"))
    /** One at a time, in the order in which they were asked. */
    private val storing = Dispatchers.IO.limitedParallelism(1)
    private var api: Xtream? = null
    /** The login that [api] uses. */
    private var apiLogin: Login? = null
    private var accountCheck: Job? = null
    private var startedWithLists = false
    private var tvJob: Job? = null
    private var phoneRetry: Job? = null
    private var pausedVideo: Video? = null
    private var stayPaused = false
    private var phoneAttempt = 0
    private var phoneHasPlayed = false

    private val stack = mutableStateListOf<Screen>(Screen.LoginForm)
    val screen: Screen get() = stack.last()

    private val working = mutableStateListOf<Any>()
    val busy get() = working.isNotEmpty()
    var error by mutableStateOf<String?>(null)
        private set
    var account by mutableStateOf<Account?>(null)
        private set
    var tab by mutableStateOf(Tab.HOME)
        private set
    /** Everything that the provider has. */
    private val lists = mutableStateMapOf<Section, Catalog>()
    /** What the app shows of [lists]: without what is marked as a language that the user did not choose. */
    val catalogs = mutableStateMapOf<Section, Catalog>()
    /** The languages that the user wants to see, such as "nl". Empty for everything. */
    var chosenLanguages by mutableStateOf(prefs.getStringSet("languages", emptySet()).orEmpty().toSet())
        private set
    private var filtering: Job? = null
    private val chosenGroups = mutableStateMapOf<Section, Group>()
    /** By [Entry.key]. */
    val details = mutableStateMapOf<String, SeriesDetails>()
    private val detailsLoadedAt = HashMap<String, Long>()
    val movies = mutableStateMapOf<String, MovieInfo>()
    private val guides = mutableStateMapOf<String, List<Programme>>()
    private val guideLoadedAt = HashMap<String, Long>()
    private val listSlot = Semaphore(1)
    private val guideSlots = Semaphore(2) // Goes easy on the provider while someone scrolls.
    var query by mutableStateOf("")
        private set
    /** The results for [query], or null while there are none yet. */
    var found by mutableStateOf<Found?>(null)
        private set
    private var searching: Job? = null
    /** What this phone is playing or trying to play. */
    var phoneVideo by mutableStateOf<Video?>(null)
        private set
    /** Whether the video of this phone goes on by itself: not paused and not at its end. */
    private var phoneRuns by mutableStateOf(false)
    /** Width divided by height of what this phone shows. */
    private var phoneShape by mutableFloatStateOf(16f / 9)
    /** Where the player is in the app. */
    var phonePlace by mutableStateOf<Rect?>(null)
    /** Whether Android shows only the video, in a small window over other apps. */
    var inSmallWindow by mutableStateOf(false)
    /** A paused video stops when someone leaves the app: it would only be in the way. */
    val floating: Floating
        get() {
            val plays = phoneRuns && phoneVideo != null && playError == null
            return Floating(plays && screen is Screen.Watch, plays, phoneShape, phonePlace)
        }
    var castDevice by mutableStateOf<CastDevice?>(null)
        private set
    var castAvailable by mutableStateOf(true)
        private set
    var nowOnTv by mutableStateOf<NowOnTv?>(null)
        private set
    /** What is being started on the TV, until it plays or fails. */
    var tvStarting by mutableStateOf<Video?>(null)
        private set
    /** The last video that this app sent to the TV, and the list it came from. */
    var tvVideo by mutableStateOf<Video?>(null)
        private set
    private var tvSiblings by mutableStateOf<List<Entry>>(emptyList())
    /** Whether [tvVideo] was seen playing, and nobody stopped it from here. */
    private var tvPlaying = false
    /** Whether the next episode starts by itself, on the TV and on the phone. */
    var autoplay by mutableStateOf(prefs.getBoolean("autoplay", true))
        private set
    val downloads = Downloads(app, viewModelScope) { video -> api?.url(video, video.extension) }
    /** Measuring the quality takes the stream as well. */
    private var measuring = false

    /** Where to play a video from: this phone if it is there, otherwise the provider. Null without a login. */
    private fun address(video: Video, extension: String = video.extension): String? =
        downloads.file(video)?.toUri()?.toString() ?: api?.url(video, extension)

    /** Gives the only stream of the account to what plays, or back to the downloads. Returns whether a download just had it. */
    private fun shareStream(): Boolean {
        fun provided(video: Video?) = video != null && downloads.file(video) == null
        val single = (account?.maxConnections?.toIntOrNull() ?: 1) == 1
        val playing = provided(phoneVideo) || (tvStarting != null || nowOnTv != null) && provided(tvStarting ?: tvVideo)
        val loading = downloads.isLoading
        downloads.hold(measuring || single && playing)
        downloads.tidy(setOfNotNull(phoneVideo?.key, tvVideo?.key.takeIf { tvActive }))
        return loading && downloads.isHeld
    }

    /** The languages of what the TV plays, or null if this phone does not know them. */
    var tvOffer by mutableStateOf<Offer?>(null)
        private set
    /** Why the chosen subtitles do not show, in words for the user. */
    var subtitleProblem by mutableStateOf<String?>(null)
        private set
    private var subtitleJob: Job? = null
    /** Shows and movies that go through this phone although the TV could fetch them, for their languages. */
    private val throughPhone = HashSet<String>()
    private val Video.group get() = episode?.show?.key ?: key

    private fun languages() = Languages(prefs.getString("sound", null), prefs.getString("subtitles", null))

    /** Shows subtitles number [index] of the offer on the TV, or none for -1. The language is remembered for everything after this. */
    fun chooseSubtitles(index: Int) {
        val offer = tvOffer ?: return
        prefs.edit { if (index < 0) remove("subtitles") else putString("subtitles", offer.subtitles[index].language) }
        dropPrepared() // It was made for the previous choice.
        tvOffer = offer.copy(subtitle = index)
        applySubtitles()
    }

    private fun applySubtitles() {
        val offer = tvOffer ?: return
        val video = tvVideo ?: return
        subtitleProblem = null
        subtitleJob?.cancel()
        subtitleJob = viewModelScope.launch {
            val failure = caster.showSubtitles(offer.subtitle, offer.subtitles.size)
            if (failure != null && offer.subtitle >= 0) subtitleProblem = "The TV does not show these subtitles."
            if (offer.subtitle >= 0) update(video) { copy(subtitles = failure ?: "shown (${offer.subtitles[offer.subtitle].name})") }
        }
    }

    /** Another spoken language needs a new stream, because the TV only gets one. It goes on at the same place. */
    fun chooseSound(index: Int) {
        val offer = tvOffer ?: return
        val video = tvVideo ?: return
        if (index == offer.sound) return
        prefs.edit { putString("sound", offer.sounds[index].language) }
        restartTv(video, index)
    }

    /** Sends an mp4 file through this phone, which then sees its languages. */
    fun findLanguages() {
        val video = tvVideo ?: return
        throughPhone += video.group
        restartTv(video)
    }

    private fun restartTv(video: Video, sound: Int? = null) {
        nowOnTv?.takeIf { it.shows(video) && it.durationMs > 0 }?.let { positions[video.key] = it.positionMs }
        dropPrepared()
        playOnTv(video, RETRY_DELAY_MS, sound = sound)
    }

    /** What to do once the user has picked a TV, or has disconnected it. */
    private var waitingForTv: Pair<Video, List<Entry>>? = null
    private var waitingForPhone: Pair<Video, List<Entry>>? = null
    /** Why the last video did not play, in words for the user. */
    var playError by mutableStateOf<String?>(null)
        private set
    private var favouriteKeys by mutableStateOf(prefs.getString("favourites", "").orEmpty().split(',').filter { it.isNotEmpty() })
    // Kept on the phone, so that the report is still there after a crash.
    private val resultPrefs = app.getSharedPreferences("results", Context.MODE_PRIVATE)
    private val results = mutableStateMapOf<String, PlayResult>().apply {
        resultPrefs.all.forEach { (key, value) -> put(key, PlayResult.fromJson(value as String)) }
    }

    private val positionPrefs = app.getSharedPreferences("positions", Context.MODE_PRIVATE)

    /** Where to continue a movie or episode, in milliseconds. */
    val positions = mutableStateMapOf<String, Long>().apply {
        positionPrefs.all.forEach { (key, value) -> if (value is Long) put(key, value) }
    }

    private val historyPrefs = app.getSharedPreferences("history", Context.MODE_PRIVATE)
    /** Movies and episodes that were played, latest first. */
    private var history by mutableStateOf(Watched.listFromJson(historyPrefs.getString("videos", "").orEmpty()))

    /** What to continue: a movie, or the latest episode of a show. */
    val continueWatching: List<Watched> by derivedStateOf {
        val known = history.mapTo(HashSet()) { it.video.key }
        // Versions before 0.8 saved a position only.
        val older = positions.keys.filter { it.startsWith("movie:") && it !in known }.mapNotNull { key ->
            (lists[Section.MOVIES]?.byKey?.get(key) as? Video)?.let { Watched(it, positions[key] ?: 0, 0) }
        }
        history.distinctBy { it.video.episode?.show?.key ?: it.video.key }.mapNotNull { item ->
            if (!item.done) item else (item.next ?: nextInList(item.video))?.let { Watched(it, positions[it.key] ?: 0, marks[it.key]?.durationMs ?: 0) }
        } + older
    }

    private data class Mark(val positionMs: Long, val durationMs: Long, val done: Boolean)

    private val markPrefs = app.getSharedPreferences("marks", Context.MODE_PRIVATE)
    /** How far every movie and episode was watched. Unlike [history] this is never cut short. */
    private val marks = mutableStateMapOf<String, Mark>().apply {
        history.forEach { put(it.video.key, Mark(it.positionMs, it.durationMs, it.done)) } // Version 0.8 had the history only.
        markPrefs.all.forEach { (key, value) ->
            val (position, duration, done) = (value as String).split(' ')
            put(key, Mark(position.toLong(), duration.toLong(), done == "1"))
        }
    }

    fun watched(video: Video): Watched? = marks[video.key]?.let { Watched(video, it.positionMs, it.durationMs, it.done) }

    /** The episode to go on with, or null if the show was never started. */
    fun nextEpisode(series: Series): Video? {
        val last = history.firstOrNull { it.video.episode?.show?.key == series.key } ?: return null
        val episodes = details[series.key]?.seasons.orEmpty().flatMap { it.episodes }
        val index = episodes.indexOfKey(last.video)
        if (index < 0) return null
        return if (last.done) episodes.getOrNull(index + 1) else episodes.getOrNull(index)
    }

    /** Takes a movie or a show off the list of things to continue. */
    fun forget(item: Watched) {
        val show = item.video.episode?.show?.key
        saveHistory(history.filter { it.video.key != item.video.key && (show == null || it.video.episode?.show?.key != show) })
        positions.remove(item.video.key)
        positionPrefs.edit { remove(item.video.key) }
        if (marks[item.video.key]?.done == false) {
            marks.remove(item.video.key)
            markPrefs.edit { remove(item.video.key) }
        }
    }

    private fun saveWatched(item: Watched) {
        if (item.done) downloads.markWatched(item.video)
        saveHistory(listOf(item) + history.filter { it.video.key != item.video.key })
        marks[item.video.key] = Mark(item.positionMs, item.durationMs, item.done)
        markPrefs.edit { putString(item.video.key, "${item.positionMs} ${item.durationMs} ${if (item.done) 1 else 0}") }
    }

    private fun saveHistory(videos: List<Watched>) {
        history = videos.take(MAX_HISTORY)
        historyPrefs.edit { putString("videos", Watched.listToJson(history)) }
    }

    /** Also those in a language that is hidden elsewhere, because someone chose them one by one. */
    fun favourites(section: Section): List<Entry> = lists[section]?.byKey.orEmpty().let { byKey -> favouriteKeys.mapNotNull { byKey[it] } }

    private var starredGroups by mutableStateOf(prefs.getStringSet("groups", emptySet()).orEmpty().toSet())

    fun isStarred(section: Section, category: Category) = "$section:${category.id}" in starredGroups

    fun toggleStarred(section: Section, category: Category) {
        val key = "$section:${category.id}"
        starredGroups = if (key in starredGroups) starredGroups - key else starredGroups + key
        prefs.edit { putStringSet("groups", starredGroups) }
    }

    /** The groups that are one tap away: the starred ones, or the first few if there are none. */
    fun quickGroups(section: Section): List<Category> {
        val all = catalogs[section]?.categories.orEmpty()
        return all.filter { isStarred(section, it) }.ifEmpty { all.take(8) }
    }

    fun group(section: Section): Group = chosenGroups[section] ?: when {
        section != Section.LIVE -> Group.All
        favourites(section).isNotEmpty() -> Group.Favourites
        else -> quickGroups(section).firstOrNull()?.let { Group.Of(it) } ?: Group.Favourites
    }

    fun choose(section: Section, group: Group) {
        chosenGroups[section] = group
    }

    fun entries(section: Section, group: Group): List<Entry> = when (group) {
        Group.All -> emptyList()
        Group.Favourites -> favourites(section)
        Group.Newest -> catalogs[section]?.newest.orEmpty()
        Group.Recommended -> suggestions[section]?.entries.orEmpty()
        is Group.Of -> catalogs[section]?.byCategory?.get(group.category.id).orEmpty()
    }

    /** What to watch next, for movies and series. */
    val suggestions = mutableStateMapOf<Section, Suggestions>()

    val suggestionsTitle get() = if (suggestions.values.any { it.personal }) "Recommended for you" else "Highly rated"

    /** What this user likes, from what was watched and starred. Recent titles count more. */
    private fun tastes(): List<Taste> {
        val weights = LinkedHashMap<String, Float>()
        history.groupBy { it.video.episode?.show?.key ?: it.video.key }.entries.forEachIndexed { index, (key, watched) ->
            val latest = watched.first()
            val isShow = latest.video.episode != null
            val opinion = when {
                if (isShow) watched.size >= 3 else latest.done || latest.fraction > 0.7f -> 1f
                // Started, hardly watched, and other things came after it.
                index >= 3 && watched.size == 1 && !latest.done && latest.durationMs > 0 && latest.fraction < 0.15f -> -0.3f
                else -> 0.5f
            }
            weights[key] = opinion * maxOf(0.4f, 0.97f.pow(index))
        }
        marks.forEach { (key, mark) -> if (key.startsWith("movie:") && mark.done && key !in weights) weights[key] = 0.4f }
        favouriteKeys.forEach { key -> if (key.startsWith("movie:") || key.startsWith("show:")) weights[key] = maxOf(1f, weights[key] ?: 0f) }
        return weights.map { (key, weight) -> Taste(key, weight) }
    }

    /** The codes that providers put in front of groups in the languages of this phone. English is the fallback. */
    private fun phoneLanguages(): Map<String, Float> = buildMap {
        for (code in listOf("EN", "UK", "US", "ENG")) put(code, 0.4f)
        val locales = LocaleList.getDefault()
        for (locale in (0 until locales.size()).map(locales::get)) {
            for (code in listOf(locale.language, locale.country)) if (code.isNotEmpty()) put(code.uppercase(Locale.ROOT), 0.8f)
        }
    }

    private val factPrefs = app.getSharedPreferences("facts", Context.MODE_PRIVATE)
    /** What was looked up about movies, by [Entry.key], also if that was nothing. */
    private val facts = HashMap<String, Facts>().apply {
        factPrefs.all.forEach { (key, value) -> if (key.startsWith("movie:")) put(key, Facts.fromText(value as String)) }
    }
    private var lookups = 0

    private val bornAt = SystemClock.elapsedRealtime()
    /** For the report: how long it took from opening the app until each list was there, and what the last search took. */
    private val readyAfter = sortedMapOf<Section, Long>()
    private var searchMs = -1L
    private fun speed() = "lists after " + readyAfter.entries.joinToString { (section, ms) -> "${section.title.lowercase()} $ms ms" }.ifEmpty { "nothing" } +
        (if (startedWithLists) ", kept on the phone" else ", from the provider") + if (searchMs >= 0) "; last search $searchMs ms" else ""

    /** When a list was last fetched, and what the automatic checks found since the login. */
    private class Freshness(val at: Long, val checks: Int = 0, val added: Int = 0, val seconds: Long = 0, val problem: String? = null)

    private val freshness = HashMap<Section, Freshness>()
    private var visible by mutableStateOf(false)
    /** Whether an update of the app would interrupt something. */
    val inUse get() = phoneVideo != null || tvStarting != null || nowOnTv != null || checkingTv != null || downloads.isLoading
    /** Whether nobody would notice that the app asks the provider something. */
    private val quiet get() = visible && !busy && phoneVideo == null && tvStarting == null && nowOnTv == null &&
        downloads.items.none { it.state == Download.State.LOADING }

    /** Another provider has other movies behind the same numbers. */
    private fun keepFactsOf(server: String) {
        if (factPrefs.getString("server", null) == server) return
        facts.clear()
        factPrefs.edit { clear().putString("server", server) }
    }

    private fun remember(movie: Entry, found: Facts) {
        if (facts[movie.key] == found || facts.size >= MAX_FACTS) return
        facts[movie.key] = found
        factPrefs.edit { putString(movie.key, found.toText()) }
    }

    /**
     * Asks the provider about a few movies, for a provider that has no genre or cast in its list. Returns whether that told anything.
     * Goes one by one, only while nothing plays, and stops for good at a provider that never has more to tell.
     */
    private suspend fun lookUp(movies: List<Entry>): Boolean {
        var learned = false
        var failures = 0
        for (movie in movies.filter { it.key !in facts }) {
            val pointless = facts.size >= ENOUGH_FACTS && facts.values.all { it.isEmpty }
            if (pointless || lookups >= MAX_LOOKUPS || facts.size >= MAX_FACTS) break
            delay(LOOKUP_PAUSE_MS)
            snapshotFlow { quiet }.first { it }
            val client = api ?: break
            lookups++
            val found = try {
                withContext(Dispatchers.IO) { client.movieInfo(movie as Video) }.facts
            } catch (_: XtreamException) {
                if (++failures == 3) break
                continue // Not remembered, so a later round tries again.
            }
            if (client !== api) break
            failures = 0
            remember(movie, found)
            if (!found.isEmpty) learned = true
        }
        return learned
    }

    private data class Wishes(val lists: Map<Section, Catalog>, val tastes: List<Taste>, val starred: Set<String>, val languages: Set<String>)

    /** Looks for suggestions again whenever a list, the history, the favourites, the starred groups or the languages change. */
    private suspend fun keepSuggesting() = snapshotFlow { Wishes(lists.filterKeys { it != Section.LIVE }, tastes(), starredGroups, chosenLanguages) }
        .distinctUntilChanged()
        .collectLatest { (lists, tastes, starred, languages) ->
            delay(300) // The lists come in one after the other.
            do {
                val known = facts.toMap()
                val found = withContext(Dispatchers.Default) {
                    val recommender = Recommender(lists, tastes, { section, category -> "$section:${category.id}" in starred }, phoneLanguages(), facts = known, chosenLanguages = languages)
                    lists.keys.associateWith { recommender.suggest(it) }
                }
                for (section in Section.entries) found[section]?.let { suggestions[section] = it } ?: suggestions.remove(section)
                // With more known, other movies come up, so this can take a few rounds.
            } while (lookUp(found[Section.MOVIES]?.unclear.orEmpty()))
        }

    val savedLogin
        get() = Login(
            prefs.getString("server", "").orEmpty(),
            prefs.getString("username", "").orEmpty(),
            prefs.getString("password", "").orEmpty(),
        )

    // Also opens downloaded files.
    private val sources = DefaultDataSource.Factory(app, DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true))
    private var converter: StreamConverter? = null

    val player: ExoPlayer = ExoPlayer.Builder(app)
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(sources),
        )
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            true,
        )
        .setHandleAudioBecomingNoisy(true)
        .build()

    private var lastResult: Pair<Kind, PlayResult>? = null

    // The device is remembered after disconnecting, so that the report still names it.
    private var lastCastDevice: CastDevice? = null
    private val caster = Caster(
        app,
        onDeviceChanged = { device ->
            castDevice = device
            if (device != null) {
                lastCastDevice = device
                // Connecting while watching means: show this on the TV.
                val watching = (screen as? Screen.Watch)?.takeIf { phoneVideo != null }?.let { it.video to it.siblings }
                (waitingForTv ?: watching)?.let { (video, siblings) -> sendToTv(video, siblings) }
                waitingForTv = null
            } else {
                leaveRemote()
            }
        },
        onNowPlaying = ::tvChanged,
        onUnavailable = { castAvailable = false },
    )

    init {
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                val text = describe(tracks)
                if (text.isNotEmpty()) record { copy(codecs = text) }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) return
                phoneHasPlayed = true
                record { copy(phone = "plays (${phoneAttempts(it)[phoneAttempt].extension})") }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && phoneHasPlayed) phoneFinished()
            }

            override fun onPlayerError(error: PlaybackException) = phoneFailed(error)

            override fun onEvents(player: Player, events: Player.Events) {
                phoneRuns = player.playWhenReady && player.playbackState != Player.STATE_ENDED
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                // Between two videos there is no size. The window then keeps its shape.
                if (videoSize.width > 0 && videoSize.height > 0) phoneShape = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            }
        })
        viewModelScope.launch {
            while (true) {
                delay(1_000)
                savePhonePosition()
                val left = player.duration - player.currentPosition
                if (player.isPlaying && player.duration > 0 && left <= creditsMs(phoneVideo) && phoneVideo?.let(::nextInList)?.let(::mayFollow) == true) phoneFinished()
            }
        }
        viewModelScope.launch { keepSuggesting() }
        viewModelScope.launch { keepFresh() }
        // What a converter left behind when Android ended the app halfway.
        val leftovers = app.cacheDir.listFiles { file -> file.name.startsWith("convert-") }.orEmpty()
        viewModelScope.launch(Dispatchers.IO) { leftovers.forEach { it.deleteRecursively() } }
        if (savedLogin.password.isNotEmpty() && !start(savedLogin)) login(savedLogin)
    }

    /** The TV shows something else, got further, or stopped. [finished] is true when a video played to its end. */
    internal fun tvChanged(now: NowOnTv?, finished: Boolean) {
        val before = nowOnTv != null
        nowOnTv = now
        if (before != (now != null)) shareStream()
        if (now == null) {
            if (tvStarting != null) return
            if (finished && tvPlaying) tvFinished() else releaseTv()
            return
        }
        if (tvVideo?.let(now::shows) != true) {
            if (tvStarting != null) return // Still the previous video.
            // After a restart of this app the TV can be playing something that this app knows. Otherwise something else took over.
            tvVideo = history.firstOrNull { now.shows(it.video) }?.video ?: now.key?.let { catalogs[Section.LIVE]?.byKey?.get(it) as? Video }
            tvSiblings = emptyList()
            tvOffer = null
            shareStream()
            loadTvEpisodes()
        }
        tvPlaying = tvVideo != null
        tvVideo?.let { savePosition(it, now.positionMs, now.durationMs) }
        showControls()
        if (now.durationMs > 0 && !now.paused) tvNearsEnd(now.durationMs - now.positionMs)
    }

    /**
     * Starts the next episode just before this one ends, or at the credits if it knows where those start.
     * The TV shows its empty page as soon as nothing plays, so waiting for the end would show that for a while.
     */
    private fun tvNearsEnd(leftMs: Long) {
        if (tvStarting != null || !autoplay) return
        val video = tvVideo ?: return
        val switchMs = maxOf(creditsMs(video), LAST_MOMENT_MS)
        if (leftMs > switchMs + 2 * PREPARE_MS) return dropPrepared() // Someone jumped back.
        val next = nextInList(video) ?: return
        if (leftMs <= switchMs) {
            markDone(video)
            val ready = prepared?.takeIf { it.video.key == next.key && it.url != null }
            // Without a prepared video, the provider first has to notice that the current stream stopped. The TV goes on with what it has in the meantime.
            playOnTv(next, if (ready == null && converter != null) RETRY_DELAY_MS else 0, automatic = true)
        } else if (leftMs <= switchMs + PREPARE_MS && prepared == null && castAttempts(next).first().convert && (converter?.complete == true || downloads.file(next) != null)) {
            prepare(next)
        }
    }

    /** The next episode, converted while the end of the current one still plays. [url] is null until it is ready, or if that failed. */
    private class Prepared(val video: Video, val converter: StreamConverter, var url: String? = null)

    private var prepared: Prepared? = null

    private fun prepare(video: Video) {
        val item = Prepared(video, newConverter(address(video) ?: return))
        prepared = item
        viewModelScope.launch {
            try {
                val host = caster.phoneAddress() ?: return@launch
                item.url = withContext(Dispatchers.IO) { item.converter.start(host, positions[video.key] ?: 0) }
            } catch (_: IOException) {
                // It gets the normal attempts once it is its turn.
            } catch (_: RuntimeException) {
            }
        }
    }

    private fun dropPrepared() {
        prepared?.converter?.close()
        prepared = null
    }

    private val creditPrefs = app.getSharedPreferences("credits", Context.MODE_PRIVATE)
    /** By show: how long before the end the user went on to the next episode. */
    private val credits = mutableStateMapOf<String, Long>().apply {
        creditPrefs.all.forEach { (key, value) -> if (value is Long) put(key, value) }
    }

    /** How long the credits of this show take, or 0 if unknown. */
    fun creditsMs(video: Video?): Long = if (autoplay) credits[video?.episode?.show?.key] ?: 0 else 0

    fun forgetCredits(video: Video) {
        val show = video.episode?.show?.key ?: return
        credits.remove(show)
        creditPrefs.edit { remove(show) }
    }

    /** Going on near the end means that the credits started. From then on this happens by itself for the show. */
    private fun leaving(video: Video, positionMs: Long, durationMs: Long) {
        val show = video.episode?.show?.key ?: return
        val left = durationMs - positionMs
        if (durationMs <= 0 || left > minOf(MAX_CREDITS_MS, durationMs / 4)) return
        markDone(video)
        if (left < MIN_CREDITS_MS) return
        credits[show] = left
        creditPrefs.edit { putLong(show, left) }
    }

    private fun leavingTv() {
        val video = tvVideo ?: return
        nowOnTv?.takeIf { it.shows(video) }?.let { leaving(video, it.positionMs, it.durationMs) }
    }

    /** So that the next episode is known, also after a restart of this app. */
    private fun loadTvEpisodes() {
        val video = tvVideo?.takeIf { it.episode != null } ?: return
        viewModelScope.launch { nextEpisodeAfter(video) }
    }

    /** Whether the TV plays or starts something. */
    val tvActive get() = tvStarting != null || nowOnTv != null

    /** Updates the player in the notifications and on the lock screen. */
    private fun showControls() {
        val starting = tvStarting
        val video = starting ?: tvVideo
        val now = nowOnTv.takeIf { starting == null }
        if (video == null && now == null) return
        val tv = castDevice?.name ?: "TV"
        TvService.show(
            getApplication(),
            TvControls(
                title = video?.heading ?: now?.title.orEmpty(),
                subtitle = video?.episode?.let { "${it.label}, on $tv" } ?: "On $tv",
                image = video?.image?.takeIf { it.startsWith("http") },
                starting = starting != null,
                paused = now?.paused == true,
                positionMs = now?.positionMs ?: positions[video?.key] ?: 0,
                durationMs = now?.durationMs ?: 0,
                hasPrevious = video?.isLive == true && tvNeighbour(-1) != null,
                hasNext = tvNeighbour(1) != null,
                volume = caster.volume,
                keepAwake = video?.isLive == false,
            ),
        )
    }

    private fun tvNeighbour(step: Int): Video? {
        val video = tvVideo ?: return null
        if (video.kind == Kind.MOVIE) return null
        val list = listAround(video, tvSiblings)
        val index = list.indexOfKey(video)
        return if (index < 0) null else list.getOrNull(index + step) as? Video
    }

    /** Like [zap], but leaves the screen of the app as it is. */
    fun skipTv(step: Int) {
        val next = tvNeighbour(step) ?: return
        if (step > 0) leavingTv()
        playOnTv(next)
    }

    fun skipTvSeconds(seconds: Int) {
        val now = nowOnTv ?: return
        caster.seekTo((now.positionMs + seconds * 1_000).coerceIn(0, maxOf(0, now.durationMs)))
    }

    fun setTvVolume(volume: Double) = caster.changeVolume(volume)

    private fun tvFinished() {
        tvPlaying = false
        stopConverter()
        val video = tvVideo ?: return releaseTv()
        markDone(video)
        if (!autoplay || video.episode == null) return releaseTv()
        tvJob?.cancel()
        tvJob = viewModelScope.launch {
            val next = nextEpisodeAfter(video)
            // The pause gives the provider time to notice that the previous stream stopped.
            if (next == null) releaseTv() else playOnTv(next, if (prepared?.url == null) RETRY_DELAY_MS else 0, automatic = true)
        }
    }

    internal fun phoneFinished() {
        val video = phoneVideo ?: return
        markDone(video)
        if (!autoplay || video.episode == null) return
        phoneRetry?.cancel()
        phoneRetry = viewModelScope.launch {
            val next = nextEpisodeAfter(video)?.takeIf(::mayFollow) ?: return@launch
            val watching = screen as? Screen.Watch ?: return@launch
            show(Screen.Watch(next, watching.siblings))
            playOnPhone(next)
        }
    }

    /** After a downloaded episode, the next one should not quietly use up mobile data. */
    private fun mayFollow(next: Video): Boolean {
        val current = phoneVideo ?: return true
        return downloads.file(current) == null || downloads.file(next) != null || !isMetered(getApplication())
    }

    fun changeAutoplay(on: Boolean) {
        autoplay = on
        prefs.edit { putBoolean("autoplay", on) }
    }

    /**
     * Opens the app with the lists of the last time, without waiting for the provider. [keepFresh] replaces them when they are old.
     * Returns false if there are none.
     */
    private fun start(login: Login): Boolean {
        if (!store.has(Section.LIVE)) return false
        val client = Xtream(login)
        api = client
        apiLogin = login
        keepFactsOf(Xtream.normalizeServer(login.server))
        stack[0] = Screen.Home
        startedWithLists = true
        for (section in Section.entries) work(section) {
            val list = withContext(Dispatchers.IO) { store.read(section, login)?.prepare() }
            if (client !== api) return@work
            if (list == null) fetch(section) else show(section, list, Freshness(SystemClock.elapsedRealtime() - store.age(section).coerceAtLeast(0)))
        }
        checkAccount()
        loadTvEpisodes()
        return true
    }

    /** Whether the provider still accepts the login, for an app that opened without asking. */
    private fun checkAccount() {
        val client = api ?: return
        if (account != null || accountCheck?.isActive == true) return
        accountCheck = viewModelScope.launch {
            try {
                val found = withContext(Dispatchers.IO) { client.account() }
                if (client !== api) return@launch
                account = found
                shareStream()
            } catch (e: LoginRefused) {
                if (client !== api) return@launch
                // The form shows the login, to correct it. What is on this phone still works without it.
                if (screen == Screen.Home) {
                    api = null
                    clearLists()
                    stack[0] = Screen.LoginForm
                }
                error = e.message
            } catch (e: XtreamException) {
                if (client === api) error = e.message
            }
        }
    }

    fun login(login: Login) = work("login") {
        val client = Xtream(login)
        val newAccount = withContext(Dispatchers.IO) { client.account() }
        val live = withContext(Dispatchers.IO) { client.catalog(Section.LIVE).prepare() }
        accountCheck?.cancel()
        api = client
        apiLogin = login
        account = newAccount
        clearLists()
        keepFactsOf(Xtream.normalizeServer(login.server))
        keep(Section.LIVE, live)
        show(Section.LIVE, live, Freshness(SystemClock.elapsedRealtime()))
        tab = Tab.HOME
        prefs.edit {
            putString("server", login.server)
            putString("username", login.username)
            putString("password", login.password)
        }
        stack[0] = Screen.Home
        loadTvEpisodes()
        load(Section.MOVIES)
        load(Section.SERIES)
    }

    /** Favourites stay, so that they are back after logging in again. */
    fun logout() {
        stopPhone()
        stopTv()
        prefs.edit { remove("password") }
        api = null
        account = null
        viewModelScope.launch(storing) { store.clear() }
        clearLists()
        stack.clear()
        stack.add(Screen.LoginForm)
    }

    private fun clearLists() {
        search("")
        chosenGroups.clear()
        lists.clear()
        catalogs.clear()
        suggestions.clear()
        freshness.clear()
        details.clear()
        detailsLoadedAt.clear()
        movies.clear()
        guides.clear()
        guideLoadedAt.clear()
    }

    fun openTab(target: Tab) {
        tab = target
        error = null
        waitingForTv = null
        if (target == Tab.SEARCH) prepareSearch()
        Section.entries.filter { it !in catalogs && (it == target.section || target == Tab.SEARCH) }.forEach(::load)
    }

    fun isLoading(section: Section) = section in working

    /** Fetches a list, also when it is there already. */
    fun load(section: Section) = work(section) { fetch(section) }

    private suspend fun fetch(section: Section) {
        val client = api ?: return
        // One at a time: these lists can be very large, and a reload holds the old one as well.
        listSlot.withPermit {
            val previous = lists[section]
            val list = withContext(Dispatchers.IO) { client.catalog(section, previous).prepare() }
            if (client !== api) return@withPermit
            keep(section, list)
            show(section, list, Freshness(SystemClock.elapsedRealtime()))
        }
    }

    /** For the next start of the app. */
    private fun keep(section: Section, list: Catalog) {
        val client = api
        val login = apiLogin ?: return
        val same = lists[section] === list
        viewModelScope.launch(storing) {
            if (client !== api) return@launch
            if (same && store.has(section)) store.touch(section) else store.write(section, login, list)
        }
    }

    private suspend fun show(section: Section, list: Catalog, fresh: Freshness) {
        freshness[section] = fresh
        if (lists[section] === list) return
        lists[section] = list
        // On its own, because the caller stops when a video starts. The new list would then never get on screen.
        viewModelScope.launch {
            filter(section, list)
            if (lists[section] !== list) return@launch // Logged out in the meantime.
            if (section !in readyAfter) readyAfter[section] = SystemClock.elapsedRealtime() - bornAt
            if (tab == Tab.SEARCH) prepareSearch()
            if (query.isNotBlank()) search(query)
        }.join()
    }

    /** Puts the part of [list] that is in the chosen languages on screen. */
    private suspend fun filter(section: Section, list: Catalog) {
        while (true) {
            val chosen = chosenLanguages
            val shown = if (chosen.isEmpty()) list else withContext(Dispatchers.Default) { list.only(chosen) }
            if (lists[section] !== list) return
            catalogs[section] = shown
            if (chosen == chosenLanguages) return
        }
    }

    /** Shows only what is in [languages], and what has no mark. Without any it shows everything. */
    fun chooseLanguages(languages: Set<String>) {
        chosenLanguages = languages
        prefs.edit { putStringSet("languages", languages) }
        filtering?.cancel()
        filtering = viewModelScope.launch {
            for ((section, list) in lists.toMap()) filter(section, list)
            // Suggestions follow a little later. Until then, the old ones should not show what was just hidden.
            for ((section, old) in suggestions.toMap()) {
                val categories = lists[section]?.categories ?: continue
                val shown = withContext(Dispatchers.Default) { ListLanguages(categories).let { marks -> old.entries.filter { marks.shows(it, languages) } } }
                if (suggestions[section] === old) suggestions[section] = old.copy(entries = shown)
            }
            // The group that was open may be gone.
            for ((section, group) in chosenGroups.toMap()) if (group is Group.Of && group.category !in catalogs[section]?.categories.orEmpty()) chosenGroups.remove(section)
            if (tab == Tab.SEARCH) prepareSearch()
            if (query.isNotBlank()) search(query)
        }
    }

    /** How many titles of the provider are in each language, for the choice of languages. */
    suspend fun countLanguages(): Map<String, Int> {
        val all = lists.values.toList()
        return withContext(Dispatchers.Default) {
            val counts = HashMap<String, Int>()
            for (list in all) {
                val languages = ListLanguages(list.categories)
                for (entry in list.entries) for (language in languages.of(entry)) counts.merge(language, 1, Int::plus)
            }
            counts
        }
    }

    /** How many titles of [section] do not show because of their language. */
    fun hiddenIn(section: Section): Int = catalogs[section]?.let { shown -> (lists[section]?.entries?.size ?: 0) - shown.entries.size } ?: 0

    /**
     * Looks for new movies and series while the app is open: at once when it was away for a while, and then every now and then.
     * A provider cannot tell the app that something is new, and only offers whole lists. So this stays out of the way of anything
     * that plays or downloads, and is careful with mobile data.
     */
    private suspend fun keepFresh() = snapshotFlow {
        visible && phoneVideo == null && tvStarting == null && downloads.items.none { it.state == Download.State.LOADING }
    }.distinctUntilChanged().collectLatest { free ->
        while (free) {
            // The lists of the last time come first, because the app is waiting for those.
            if (Section.entries.any(::isLoading)) {
                delay(2_000)
                continue
            }
            // With a converter, this phone is passing on what the TV plays.
            if (converter == null && !measuring) for (section in Section.entries) refresh(section)
            delay(60_000)
        }
    }

    /** Replaces a list by a newer one if it is old. Nobody asked for this, so a failure keeps the old list and tries again later. */
    private suspend fun refresh(section: Section) = listSlot.withPermit {
        val client = api ?: return@withPermit
        val previous = lists[section] ?: return@withPermit
        val last = freshness[section] ?: return@withPermit
        val maxAge = if (isMetered(getApplication())) LIST_MAX_AGE_METERED_MS else LIST_MAX_AGE_MS
        val start = SystemClock.elapsedRealtime()
        if (start - last.at < maxAge) return@withPermit
        fun failed(problem: String?) {
            if (client === api) freshness[section] = Freshness(start - maxAge + LIST_RETRY_MS, last.checks, last.added, last.seconds, problem)
        }
        try {
            val (list, added) = withContext(Dispatchers.IO) {
                val list = client.catalog(section, previous) { ensureActive() }.prepare()
                list to if (list === previous) 0 else list.byKey.keys.count { it !in previous.byKey }
            }
            if (client !== api) return@withPermit
            // A provider in trouble can send an empty or half list.
            if (list.entries.size < previous.entries.size / 2) return@withPermit failed("The provider sent only ${list.entries.size} titles.")
            val now = SystemClock.elapsedRealtime()
            keep(section, list)
            show(section, list, Freshness(now, last.checks + 1, last.added + added, (now - start) / 1000))
        } catch (e: XtreamException) {
            failed(e.message)
        }
    }

    fun reload() = Section.entries.forEach(::load)

    private fun prepareSearch() {
        val shown = catalogs.values.toList()
        viewModelScope.launch(Dispatchers.Default) { shown.forEach { it.names } }
    }

    fun search(text: String) {
        query = text
        searching?.cancel()
        val words = text.trim().split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) {
            found = null
            return
        }
        val shown = Section.entries.map { catalogs[it] }
        val programmes = guides.toMap()
        searching = viewModelScope.launch {
            delay(SEARCH_PAUSE_MS) // Waits for the next letter.
            val from = SystemClock.elapsedRealtime()
            found = withContext(Dispatchers.Default) {
                fun matches(name: String) = words.all { name.contains(it, ignoreCase = true) }
                fun named(list: Catalog?) = list?.names?.find(words, MAX_FOUND) { ensureActive() }.orEmpty()
                val now = System.currentTimeMillis() / 1000
                val channels = shown[0]?.byKey.orEmpty()
                Found(
                    programmes.flatMap { (id, list) ->
                        val channel = channels[id] as? Video ?: return@flatMap emptyList()
                        list.filter { it.stop > now && matches(it.title) }.map { channel to it }
                    }.sortedBy { it.second.start }.take(20),
                    named(shown[0]), named(shown[1]), named(shown[2]),
                )
            }
            searchMs = SystemClock.elapsedRealtime() - from
        }
    }

    fun openSeries(series: Series) {
        open(Screen.ShowDetails(series))
        // New episodes can come at any time. The known ones stay in view while this looks for more.
        val now = SystemClock.elapsedRealtime()
        if (series.key in details && detailsLoadedAt[series.key].let { it != null && now - it < DETAILS_MAX_AGE_MS }) return
        work(series) {
            val client = api ?: return@work
            try {
                val latest = withContext(Dispatchers.IO) { client.seriesDetails(series) }
                if (client !== api || latest.seasons.isEmpty() && series.key in details) return@work
                details[series.key] = latest
                detailsLoadedAt[series.key] = now
            } catch (e: XtreamException) {
                if (series.key !in details) throw e
            }
        }
    }

    /** Descriptions and the guide are extras, so a failure only leaves them out. */
    suspend fun loadMovie(movie: Video) {
        val client = api ?: return
        if (movie.key in movies) return
        try {
            movies[movie.key] = withContext(Dispatchers.IO) { client.movieInfo(movie) }.also { remember(movie, it.facts) }
        } catch (_: XtreamException) {
        }
    }

    fun guide(channel: Video): List<Programme> = guides[channel.id].orEmpty()

    suspend fun loadGuide(channel: Video) {
        val client = api ?: return
        val now = System.currentTimeMillis()
        if (now - (guideLoadedAt[channel.id] ?: 0) < GUIDE_MAX_AGE_MS) return
        guideSlots.withPermit {
            guideLoadedAt[channel.id] = now
            try {
                guides[channel.id] = withContext(Dispatchers.IO) { client.guide(channel) }
            } catch (_: XtreamException) {
            } catch (e: CancellationException) {
                guideLoadedAt.remove(channel.id)
                throw e
            }
        }
    }

    fun open(screen: Screen) {
        error = null
        waitingForTv = null
        stack.add(screen)
    }

    /** Live channels start at once. Movies and series first show what they are about. */
    fun openEntry(entry: Entry, siblings: List<Entry>) = when {
        entry is Series -> openSeries(entry)
        entry is Video && entry.kind == Kind.MOVIE -> open(Screen.MovieDetails(entry))
        else -> watch(entry as Video, siblings)
    }

    /** Plays on the TV if one is connected, otherwise on the phone. */
    fun watch(video: Video, siblings: List<Entry>) = if (castDevice != null) sendToTv(video, siblings) else watchOnPhone(video, siblings)

    fun watchOnPhone(video: Video, siblings: List<Entry>) {
        waitingForTv = null
        if (castDevice != null) {
            waitingForPhone = video to siblings
            caster.disconnect()
            return
        }
        show(Screen.Watch(video, siblings))
        playOnPhone(video)
    }

    /** Remembers what to play while the user picks a TV. */
    fun playWhenConnected(video: Video, siblings: List<Entry>) {
        waitingForTv = video to siblings
    }

    fun sendToTv(video: Video, siblings: List<Entry>) {
        tvSiblings = siblings
        if (nowOnTv?.shows(video) == true && tvStarting == null) {
            tvVideo = video
            playError = null
        } else {
            playOnTv(video)
        }
        show(Screen.Remote)
    }

    fun openRemote() = show(Screen.Remote)

    /** The player and the remote take each other's place, so that back leaves both. */
    private fun show(next: Screen) {
        if (screen is Screen.Watch || screen == Screen.Remote) stack[stack.lastIndex] = next else open(next)
    }

    /** The TV is disconnected: goes on with the video on the phone, but only if the user asked for that. */
    private fun leaveRemote() {
        val wanted = waitingForPhone
        waitingForPhone = null
        tvJob?.cancel()
        tvStarting = null
        if (wanted != null) {
            show(Screen.Watch(wanted.first, wanted.second))
            playOnPhone(wanted.first)
        } else if (screen == Screen.Remote) {
            stack.removeAt(stack.lastIndex)
        }
    }

    fun moveToPhone() {
        watchOnPhone(tvVideo ?: return, tvSiblings)
    }

    /** The list that [video] is in: all episodes of the show if they are known, otherwise [siblings]. */
    private fun listAround(video: Video, siblings: List<Entry>): List<Entry> =
        video.episode?.let { details[it.show.key] }?.seasons?.flatMap { it.episodes } ?: siblings

    private fun nextInList(video: Video): Video? {
        if (video.episode == null) return null
        val list = listAround(video, (screen as? Screen.Watch)?.siblings ?: tvSiblings)
        val index = list.indexOfKey(video)
        return if (index < 0) null else list.getOrNull(index + 1) as? Video
    }

    /** Fetches the list of episodes first if that is not there, such as after a restart of this app. */
    private suspend fun nextEpisodeAfter(video: Video): Video? {
        val show = video.episode?.show ?: return null
        val client = api
        if (show.key !in details && client != null) {
            try {
                details[show.key] = withContext(Dispatchers.IO) { client.seriesDetails(show) }
            } catch (_: XtreamException) {
            }
        }
        return nextInList(video)
    }

    /** What is [step] places further in the list that the phone or the TV is playing from. */
    fun neighbour(step: Int): Video? {
        val (video, siblings) = (screen as? Screen.Watch)?.let { it.video to it.siblings } ?: ((tvVideo ?: return null) to tvSiblings)
        val list = listAround(video, siblings)
        val index = list.indexOfKey(video)
        return if (index < 0) null else list.getOrNull(index + step) as? Video
    }

    fun zap(step: Int) {
        val siblings = (screen as? Screen.Watch)?.siblings ?: tvSiblings
        val next = neighbour(step) ?: return
        val onPhone = (screen as? Screen.Watch)?.video
        if (step > 0 && onPhone == null) leavingTv()
        if (step > 0 && onPhone != null && phoneHasPlayed) leaving(onPhone, player.currentPosition, player.duration)
        watch(next, siblings)
    }

    fun back() {
        error = null
        waitingForTv = null
        if (screen is Screen.Watch) stopPhone()
        if (stack.size > 1) stack.removeAt(stack.lastIndex) else tab = Tab.HOME
    }

    fun isFavourite(entry: Entry) = entry.key in favouriteKeys

    fun toggleFavourite(entry: Entry) {
        favouriteKeys = if (isFavourite(entry)) favouriteKeys - entry.key else favouriteKeys + entry.key
        prefs.edit { putString("favourites", favouriteKeys.joinToString(",")) }
    }

    /** Without [play] it gets ready but stays paused, and leaves the sound to other apps. */
    fun playOnPhone(video: Video, play: Boolean = true) {
        // Many accounts allow a single stream, so the TV has to stop first.
        stopTv()
        playError = null
        stopPhone()
        startOnPhone(video, 0, play)
    }

    /** The button in the small window. After the end or a failure it starts the video again. */
    fun togglePhone() {
        val video = (screen as? Screen.Watch)?.video ?: return
        if (phoneVideo == null || playError != null || player.playbackState == Player.STATE_ENDED) playOnPhone(video) else player.playWhenReady = !player.playWhenReady
    }

    private fun startOnPhone(video: Video, attempt: Int, play: Boolean) {
        val source = phoneAttempts(video)[attempt]
        val address = address(video, source.extension)
        if (address == null) {
            playError = "This is not on your phone, and there is no connection to your provider."
            return
        }
        phoneVideo = video
        shareStream()
        phoneAttempt = attempt
        phoneHasPlayed = false
        val item = MediaItem.Builder()
            .setUri(address)
            .setMimeType(source.castType.takeIf { it == MimeTypes.APPLICATION_M3U8 })
            .build()
        val start = positions[video.key]
        if (start == null) player.setMediaItem(item) else player.setMediaItem(item, start)
        player.playWhenReady = play
        player.prepare()
    }

    private fun phoneFailed(error: PlaybackException) {
        val video = phoneVideo ?: return
        // A stream that did play only had a hiccup, so it starts again in the same way.
        val next = if (phoneHasPlayed) phoneAttempt else phoneAttempt + 1
        if (next < phoneAttempts(video).size) {
            phoneRetry = viewModelScope.launch {
                delay(RETRY_DELAY_MS)
                startOnPhone(video, next, player.playWhenReady)
            }
        } else {
            record { copy(phone = "fails: ${error.errorCodeName}") }
            playError = "This does not play right now. It may be offline."
        }
    }

    fun stopPhone() {
        savePhonePosition()
        phoneRetry?.cancel()
        phoneVideo = null
        player.stop()
        player.clearMediaItems()
        shareStream()
    }

    private fun savePhonePosition() {
        if (phoneHasPlayed && player.playbackState == Player.STATE_READY) {
            phoneVideo?.let { savePosition(it, player.currentPosition, player.duration) }
        }
    }

    /** Forgets the position of a video that is nearly finished, so that it starts from the beginning next time. */
    private fun savePosition(video: Video, positionMs: Long, durationMs: Long) {
        if (video.isLive || durationMs <= 0 || positionMs < MIN_RESUME_MS) return
        val done = positionMs > durationMs * 0.95 || durationMs - positionMs <= (credits[video.episode?.show?.key] ?: 0)
        val last = history.firstOrNull()
        if (last?.video?.key != video.key || last.done != done || abs(positionMs - last.positionMs) >= 5_000) {
            saveWatched(Watched(video, positionMs, durationMs, done, nextInList(video)))
        }
        if (done) {
            if (positions.remove(video.key) != null) positionPrefs.edit { remove(video.key) }
        } else if (abs(positionMs - (positions[video.key] ?: 0)) >= 5_000) {
            positions[video.key] = positionMs
            positionPrefs.edit { putLong(video.key, positionMs) }
        }
    }

    /** The video played to its end, whatever the last known position was. */
    private fun markDone(video: Video) {
        if (video.isLive) return
        val duration = marks[video.key]?.durationMs ?: 0
        saveWatched(Watched(video, duration, duration, done = true, nextInList(video)))
        positions.remove(video.key)
        positionPrefs.edit { remove(video.key) }
    }

    fun startOver(video: Video, siblings: List<Entry>) {
        positions.remove(video.key)
        positionPrefs.edit { remove(video.key) }
        if (castDevice != null && nowOnTv?.shows(video) == true) caster.seekTo(0)
        watch(video, siblings)
    }

    fun toggleTvPause() = caster.togglePause()

    fun seekTv(positionMs: Long) = caster.seekTo(positionMs)

    /**
     * Leaving the app frees the provider's stream. Coming back starts the video again.
     * The small window also comes back by itself, when the phone is unlocked. Then nothing should start that was not playing.
     */
    fun onHidden() {
        visible = false
        stayPaused = inSmallWindow && !floating.plays
        pausedVideo = phoneVideo?.takeUnless { stayPaused && player.playbackState == Player.STATE_ENDED }
        stopPhone()
    }

    fun onVisible() {
        visible = true
        // It may have started without internet.
        if (api != null) checkAccount() else if (savedLogin.password.isNotEmpty()) login(savedLogin)
        downloads.schedule()
        pausedVideo?.let { if (castDevice == null) playOnPhone(it, play = !stayPaused) }
        pausedVideo = null
    }

    /** With [automatic] this follows another video, so the provider may refuse the first attempt because the previous stream just stopped. */
    fun playOnTv(video: Video, waitMs: Long = 0, automatic: Boolean = false, sound: Int? = null) {
        if (address(video) == null) return
        val ready = prepared?.takeIf { it.video.key == video.key && it.url != null }
        if (ready == null) dropPrepared()
        prepared = null
        stopPhone()
        tvJob?.cancel()
        stopConverter()
        playError = null
        tvPlaying = false
        tvStarting = video
        tvVideo = video
        converter = ready?.converter
        tvOffer = null
        subtitleProblem = null
        subtitleJob?.cancel()
        val waitMs = if (shareStream()) maxOf(waitMs, RETRY_DELAY_MS) else waitMs
        showControls()
        tvJob = viewModelScope.launch {
            delay(waitMs)
            val failures = mutableListOf<String>()
            var unsupported: UnsupportedVideo? = null
            val attempts = castAttempts(video)
            var withSubtitles = true
            // Every refusal of HEVC moves on to another way to send it, starting with what worked on this TV before.
            var refusals = 0
            val normal = if (automatic && !attempts[0].convert) attempts.take(1) + attempts else attempts
            // HEVC gets as many tries as there are ways to send it.
            val extra = attempts.last().takeIf { it.convert }?.let { last -> List(Way.entries.size) { last } }.orEmpty()
            for ((attempt, source) in (normal + extra).withIndex()) {
                if (source.convert && (unsupported != null || refusals == Way.entries.size)) continue
                if (attempt >= normal.size && refusals == 0) break
                if (attempt > 0) delay(RETRY_DELAY_MS)
                val label = if (source.convert) "${source.extension} converted" else source.extension
                update(video) { copy(tv = "started ($label), no result yet") }
                val failure = try {
                    val address = address(video, source.extension) ?: throw IOException("no login")
                    val url = if (attempt == 0 && ready != null) ready.url!! else if (source.convert) convert(address, positions[video.key] ?: 0, sound, withSubtitles, refusals) else address
                    val converted = converter?.takeIf { source.convert }
                    caster.play(url, video, converted?.castType ?: source.castType, positions[video.key] ?: 0, mp4Segments = converted?.isMp4 == true && !converted.isFile)
                } catch (e: UnsupportedVideo) {
                    unsupported = e
                    e.message
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) { // Whatever goes wrong with one video should not close the app.
                    "error ${e.javaClass.simpleName}"
                }
                val hevc = converter?.takeIf { source.convert && it.offerOrNull != null && it.isHevc }
                val label2 = if (hevc != null) "$label, ${hevc.summary()}" else label
                if (failure == null) {
                    if (hevc != null) prefs.edit { putString(wayKey(hevc.isUhd), hevc.way.name) }
                    val before = if (failures.isEmpty()) "" else "; before that: ${failures.joinToString("; ")}"
                    update(video) { copy(tv = "plays ($label2)${caster.pictureSize()?.let { size -> " at $size" }.orEmpty()}$before") }
                    if (source.convert) {
                        tvOffer = converter?.offer
                        if (converter?.hasTexts != true && tvOffer?.subtitles?.isNotEmpty() == true) {
                            subtitleProblem = "The TV only plays this video without subtitles."
                            update(video) { copy(subtitles = "refused, plays without") }
                        } else if (tvOffer?.subtitle?.let { it >= 0 } == true) {
                            applySubtitles()
                        }
                    }
                    tvStarting = null
                    tvPlaying = true
                    if (nowOnTv != null) showControls() else releaseTv()
                    return@launch
                }
                converter?.problem?.let { unsupported = it }
                // The TV got the stream and refused it. The next try leaves out everything it can do without.
                if (hevc != null) refusals++
                if (source.convert && converter?.offerOrNull?.subtitles?.isNotEmpty() == true && hevc == null) withSubtitles = false
                stopConverter()
                failures += "$label2 ${unsupported?.message ?: failure}"
                if (castDevice == null) break
            }
            update(video) { copy(tv = "fails: ${failures.joinToString("; ")}") }
            tvStarting = null
            releaseTv()
            playError = when {
                castDevice == null -> "The Chromecast disconnected."
                unsupported != null -> "This video uses ${unsupported.what}, which cannot play on this Chromecast. Disconnect to watch it on the phone."
                refusals > 0 -> "This video uses HEVC, and this Chromecast did not play it. If there is a version without 4K in its name, try that one."
                else -> "This does not play on the TV. Disconnect to watch it on the phone."
            }
        }
    }

    /** A file on this phone always goes through the converter, because the TV cannot fetch it from here otherwise. */
    private fun castAttempts(video: Video) = tvAttempts(video, convertOnly = downloads.file(video) != null || video.group in throughPhone)

    private fun newConverter(url: String, sound: Int? = null, withSubtitles: Boolean = true, refusals: Int = 0) =
        StreamConverter(url.toUri(), sources, File(getApplication<Application>().cacheDir, "convert-${System.nanoTime()}"), languages().copy(soundNumber = sound), withSubtitles, chooseWay = { isUhd -> waysFor(isUhd).let { it[refusals.coerceAtMost(it.lastIndex)] } })

    private suspend fun convert(url: String, fromMs: Long, sound: Int?, withSubtitles: Boolean, refusals: Int): String {
        val host = caster.phoneAddress() ?: throw IOException("no shared network")
        val converting = newConverter(url, sound, withSubtitles, refusals)
        converter = converting
        return withContext(Dispatchers.IO) { converting.start(host, fromMs) }
    }

    /** A TV can refuse 4K in a way that works for HD. */
    private fun wayKey(isUhd: Boolean) = "way:${if (isUhd) "4k" else "hd"}:${castDevice?.name}"

    private fun waysFor(isUhd: Boolean): List<Way> {
        val known = prefs.getString(wayKey(isUhd), null)?.let { name -> Way.entries.firstOrNull { it.name == name } }
        return listOfNotNull(known) + (Way.entries - setOfNotNull(known))
    }

    /** What the TV check found, for the report. */
    var tvCheck by mutableStateOf(prefs.getString("tvCheck", null))
        private set

    /** What the TV check is doing now. */
    var checkingTv by mutableStateOf<String?>(null)
        private set

    /** Plays short clips on the TV in different ways, so that one report tells what it can and cannot do. */
    fun checkTv() {
        val device = castDevice ?: return
        dropPrepared()
        stopPhone()
        tvJob?.cancel()
        subtitleJob?.cancel()
        stopConverter()
        playError = null
        tvPlaying = false
        tvOffer = null
        val clip = Video(Kind.MOVIE, "tv-check", "TV check", "", null, "mkv")
        tvStarting = clip
        tvVideo = clip
        tvSiblings = emptyList()
        showControls()
        tvJob = viewModelScope.launch {
            val found = mutableListOf("${device.name} (${device.model})")
            try {
                for ((i, check) in TV_CHECKS.withIndex()) {
                    checkingTv = "Checking ${i + 1} of ${TV_CHECKS.size}: ${check.label}, ${check.way.label}"
                    val result = try {
                        val host = caster.phoneAddress() ?: throw IOException("no shared network")
                        val converting = StreamConverter("asset:///${check.clip}".toUri(), sources, File(getApplication<Application>().cacheDir, "convert-${System.nanoTime()}"), chooseWay = { check.way }, mp4Always = true)
                        converter = converting
                        val url = withContext(Dispatchers.IO) { converting.start(host) }
                        val failure = withTimeoutOrNull(CHECK_MS) { caster.play(url, clip, converting.castType, 0, mp4Segments = !converting.isFile) ?: "plays${caster.pictureSize()?.let { " at $it" }.orEmpty()}" }
                        "${failure ?: "no answer in time"} [${converting.summary().substringAfter("TV ")}]"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "error ${e.javaClass.simpleName} ${e.message.orEmpty()}"
                    }
                    stopConverter()
                    found += "${check.label}, ${check.way.label}: $result"
                    if (castDevice == null) break
                    delay(1_500)
                }
            } finally {
                checkingTv = null
            }
            tvCheck = found.joinToString("\n  ")
            prefs.edit { putString("tvCheck", tvCheck) }
            stopTv()
        }
    }

    private fun stopConverter() {
        val running = converter ?: return
        converter = null
        running.close()
    }

    /** Nothing plays on the TV any more, so this phone may sleep. */
    private fun releaseTv() {
        dropPrepared()
        stopConverter()
        TvService.stop(getApplication())
        shareStream()
    }

    fun quality(video: Video): String? = results[video.key]?.quality

    /** Measures what the provider sends. That takes the only stream of the account, so everything else stops. */
    fun checkQuality(video: Video) = work("quality") {
        val client = api ?: return@work
        stopTv()
        stopPhone()
        playError = null
        measuring = true
        shareStream()
        val check = QualityCheck(sources)
        val sizes = mutableListOf<String>()
        suspend fun measure(label: String, block: () -> String) {
            update(video) { copy(quality = (sizes + "measuring $label…").joinToString("; ")) }
            delay(RETRY_DELAY_MS) // Gives the provider time to notice that the previous stream stopped.
            sizes += try {
                "$label ${withContext(Dispatchers.IO) { block() }}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { // Any failure is a result here.
                "$label failed (${e.javaClass.simpleName})"
            }
            update(video) { copy(quality = sizes.joinToString("; ")) }
        }
        if (video.isLive) {
            measure("HLS") { check.hls(client.url(video, "m3u8").toUri()) }
            measure("TS") { check.file(client.url(video, "ts").toUri()) }
        } else {
            measure(video.extension) { check.file(client.url(video, video.extension).toUri()) }
        }
        measuring = false
        shareStream()
    }

    fun stopTv() {
        tvJob?.cancel()
        tvStarting = null
        tvPlaying = false
        caster.stop()
        releaseTv()
    }

    fun clearReport() {
        lastResult = null
        results.clear()
        tvCheck = null
        prefs.edit { remove("tvCheck") }
        resultPrefs.edit { clear() }
    }

    private fun languageLine() = if (chosenLanguages.isEmpty()) "" else
        "Languages: ${chosenLanguages.sorted().joinToString()}, hidden: ${Section.entries.joinToString { "${it.title.lowercase()} ${hiddenIn(it)}" }}\n"

    /** Safe to share: it has no server address, username or password. */
    fun report(): String = buildString {
        appendLine("${getApplication<Application>().getString(R.string.app_name)} ${BuildConfig.VERSION_NAME}")
        appendLine("Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        appendLine("Chromecast: ${lastCastDevice?.let { "${it.name} (${it.model})" } ?: "not connected yet"}")
        appendLine("Speed: ${speed()}")
        appendLine("Player outside the app: ${TvService.status(getApplication())}")
        account?.let {
            appendLine("Provider: formats ${it.formats.joinToString().ifEmpty { "unknown" }}, max streams ${it.maxConnections}, status ${it.status}")
        }
        append(languageLine())
        lists.forEach { (section, catalog) -> appendLine("${section.title}: ${catalog.entries.size}" + if (section == Section.LIVE) "" else " (${catalog.traits.summary()})") }
        freshness.toSortedMap().forEach { (section, it) ->
            if (section == Section.LIVE) return@forEach
            val minutes = (SystemClock.elapsedRealtime() - it.at) / 60_000
            appendLine(
                "New ${section.title.lowercase()}: " + (it.problem?.let { problem -> "last check failed ($problem)" } ?: "list is $minutes min old") +
                    ", ${it.checks} automatic checks, ${it.added} added" + if (it.checks > 0) ", took ${it.seconds} s" else "",
            )
        }
        if (facts.isNotEmpty()) appendLine("Looked up: ${facts.size} movies, ${facts.values.count { !it.isEmpty }} with details")
        tvCheck?.let { appendLine("TV check: $it") }
        val crashes = CrashLog.read(getApplication())
        if (crashes.isNotEmpty()) append("\nThe app closed unexpectedly:\n$crashes")
        results.values.sortedBy { it.name }.forEach {
            appendLine()
            appendLine(it.name)
            appendLine("  Video: ${it.codecs ?: "unknown, not played on phone"}")
            if (it.quality != null) appendLine("  Quality: ${it.quality}")
            appendLine("  Phone: ${it.phone ?: "not tested"}")
            appendLine("  TV: ${it.tv ?: "not tested"}")
            if (it.subtitles != null) appendLine("  Subtitles on TV: ${it.subtitles}")
        }
    }

    /** What goes along with a report to the makers of the app. Leaves out names of videos, because other people can read it. */
    fun feedbackDetails(problem: String?): String {
        val text = buildString {
            appendLine("App ${BuildConfig.VERSION_NAME}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
            appendLine("Chromecast: ${lastCastDevice?.model ?: "not connected yet"}")
            appendLine("Speed: ${speed()}")
            problem?.let { appendLine("Error on screen: $it") }
            lastResult?.let { (kind, result) ->
                appendLine("Last played: ${kind.name.lowercase()}, ${result.codecs ?: "unknown format"}")
                appendLine("  Phone: ${result.phone ?: "not tried"}".take(150))
                appendLine("  TV: ${result.tv ?: "not tried"}".take(250))
            }
            CrashLog.recent(getApplication())?.let { append("Last crash: $it") }
        }
        return Feedback.clean(text, savedLogin).trim()
    }

    private fun record(change: PlayResult.(Video) -> PlayResult) {
        phoneVideo?.let { video -> update(video) { change(video) } }
    }

    private fun update(video: Video, change: PlayResult.() -> PlayResult) {
        val result = (results[video.key] ?: PlayResult(video.name)).change()
        results[video.key] = result
        lastResult = video.kind to result
        resultPrefs.edit { putString(video.key, result.toJson()) }
    }

    /** Runs [block] unless the same work, named by [key], is already running. */
    private fun work(key: Any, block: suspend () -> Unit) {
        if (key in working) return
        working += key
        error = null
        viewModelScope.launch {
            try {
                block()
            } catch (e: XtreamException) {
                error = e.message
            } finally {
                working -= key
            }
        }
    }

    private companion object {
        const val RETRY_DELAY_MS = 2_500L
        /** When to switch to the next episode if nothing is known about the credits. */
        const val LAST_MOMENT_MS = 2_000L
        const val PREPARE_MS = 30_000L
        const val MIN_CREDITS_MS = 5_000L
        const val MAX_CREDITS_MS = 4 * 60_000L
        const val MIN_RESUME_MS = 30_000L
        const val GUIDE_MAX_AGE_MS = 15 * 60_000L
        const val DETAILS_MAX_AGE_MS = 10 * 60_000L
        /** The lists of a large provider are tens of megabytes. */
        const val LIST_MAX_AGE_MS = 30 * 60_000L
        const val LIST_MAX_AGE_METERED_MS = 6 * 60 * 60_000L
        const val LIST_RETRY_MS = 5 * 60_000L
        const val MAX_HISTORY = 100
        const val MAX_FOUND = 40
        const val SEARCH_PAUSE_MS = 60L
        const val LOOKUP_PAUSE_MS = 700L
        /** Per start of the app. */
        const val MAX_LOOKUPS = 150
        const val MAX_FACTS = 3_000
        const val ENOUGH_FACTS = 15
    }
}

@OptIn(UnstableApi::class)
private fun describe(tracks: Tracks): String = tracks.groups
    .filter { it.type == C.TRACK_TYPE_VIDEO || it.type == C.TRACK_TYPE_AUDIO }
    .map { group ->
        val format = group.getTrackFormat(0)
        val codec = format.sampleMimeType?.substringAfter('/') ?: "unknown"
        if (group.type == C.TRACK_TYPE_VIDEO) {
            codec + (if (format.height > 0) " ${format.width}x${format.height}" else "") + (if (format.frameRate > 0) " ${format.frameRate.toInt()}fps" else "")
        } else {
            codec + if (format.channelCount > 0) " ${format.channelCount}ch" else ""
        }
    }
    .distinct()
    .joinToString(" + ")
