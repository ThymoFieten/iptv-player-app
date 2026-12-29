package app.iptvcast

import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import android.util.MalformedJsonException
import java.io.IOException
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CancellationException
import org.json.JSONException
import org.json.JSONObject

data class Login(val server: String, val username: String, val password: String)
data class Account(val status: String, val formats: List<String>, val maxConnections: String)
data class Category(val id: String, val name: String)

/** Something in a category list. [key] identifies it in favourites and saved positions. */
sealed interface Entry {
    val key: String
    val name: String
    val categoryId: String
    val image: String?
    /** When the provider added it, in seconds. 0 if unknown. */
    val added: Long
}

enum class Kind(val path: String) { LIVE("live"), MOVIE("movie"), EPISODE("series") }

/** Where an episode belongs. [title] can be empty. */
data class Episode(val show: Series, val season: String, val number: String, val title: String)

/** Something that plays: a live channel, a movie or an episode. */
data class Video(
    val kind: Kind,
    val id: String,
    override val name: String,
    override val categoryId: String,
    override val image: String?,
    /** File type of a movie or episode, such as mkv. Live channels come in several formats. */
    val extension: String = "",
    override val added: Long = 0,
    val episode: Episode? = null,
) : Entry {
    // Live channels use the bare id, as version 0.3 saved its favourites that way.
    override val key get() = if (kind == Kind.LIVE) id else "${kind.path}:$id"
    val isLive get() = kind == Kind.LIVE
}

data class Series(
    val id: String,
    override val name: String,
    override val categoryId: String,
    override val image: String?,
    override val added: Long = 0,
) : Entry {
    override val key get() = "show:$id"
}

data class Season(val number: String, val episodes: List<Video>)
data class SeriesDetails(val plot: String, val seasons: List<Season>, val genre: String = "", val backdrop: String? = null)
data class MovieInfo(val plot: String, val year: String, val genre: String, val minutes: Int, val backdrop: String?, val cast: String = "", val director: String = "") {
    val facts get() = Facts(genre, cast, director, year)
}
data class Programme(val title: String, val description: String, val start: Long, val stop: Long)

enum class Section(val title: String, val categoriesAction: String, val entriesAction: String) {
    LIVE("Live TV", "get_live_categories", "get_live_streams"),
    MOVIES("Movies", "get_vod_categories", "get_vod_streams"),
    SERIES("Series", "get_series_categories", "get_series"),
}

/** Not a data class: comparing two lists title by title takes long, and the main thread does it for everything on screen. */
class Catalog(val categories: List<Category>, val entries: List<Entry>, val traits: Traits = Traits.NONE) {
    val byKey: Map<String, Entry> by lazy { entries.associateBy { it.key } }
    val byCategory: Map<String, List<Entry>> by lazy { entries.groupBy { it.categoryId } }

    /** The ids of the adult groups. Those are left out of anything that is shown without asking for it. */
    val adult: Set<String> by lazy { categories.filter { ADULT.containsMatchIn(it.name) }.mapTo(HashSet()) { it.id } }

    /** The latest additions. */
    val newest: List<Entry> by lazy {
        entries.filter { it.added > 0 && it.categoryId !in adult }.sortedByDescending { it.added }.take(60)
    }

    /** For [search]. Made when someone starts to search. */
    val names by lazy { Names(entries) }

    /** Does the slow work up front. Call it off the main thread. */
    fun prepare() = apply { byKey; byCategory; newest }

    private companion object {
        val ADULT = Regex("""(?i)\b(adults?|xxx|porn|erotic|erotiek)\b|18\s?\+|\+\s?18"""")
    }
}

/**
 * All names of a list after each other in one piece of memory. Looking through that is many times faster than through
 * hundreds of thousands of separate texts, and search does it for every letter.
 */
class Names(private val entries: List<Entry>) {
    private val starts = IntArray(entries.size + 1)
    private val letters: CharArray

    init {
        for (index in entries.indices) starts[index + 1] = starts[index] + entries[index].name.length + 1
        letters = CharArray(starts[entries.size])
        for (index in entries.indices) {
            val name = entries[index].name
            val start = starts[index]
            for (at in name.indices) letters[start + at] = fold(name[at])
            letters[start + name.length] = END
        }
    }

    /** The first [most] entries with all [words] in their name, in any order. [check] can throw to stop halfway. */
    fun find(words: List<String>, most: Int, check: () -> Unit = {}): List<Entry> {
        val wanted = words.map { word -> CharArray(word.length) { fold(word[it]) } }
        // The longest word is in the fewest names.
        val first = wanted.maxByOrNull { it.size }?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val others = wanted.filter { it !== first }
        val found = ArrayList<Entry>()
        var index = 0
        var from = 0
        var checked = 0
        while (found.size < most) {
            val until = minOf(letters.size, checked + STEP)
            val at = indexOf(first, from, until)
            if (at < 0) {
                if (until == letters.size) break
                check()
                // A word can lie across the border.
                from = maxOf(from, until - first.size + 1)
                checked = until
                continue
            }
            index = entryAt(at, index)
            if (others.all { indexOf(it, starts[index], starts[index + 1]) >= 0 }) found += entries[index]
            from = starts[index + 1]
        }
        return found
    }

    private fun entryAt(place: Int, from: Int): Int {
        val found = starts.binarySearch(place, from, starts.size)
        return if (found >= 0) found else -found - 2
    }

    private fun indexOf(word: CharArray, from: Int, until: Int): Int {
        val letters = letters
        val start = word[0]
        for (at in from..until - word.size) {
            if (letters[at] != start) continue
            var same = 1
            while (same < word.size && letters[at + same] == word[same]) same++
            if (same == word.size) return at
        }
        return -1
    }

    private companion object {
        const val END = '\n'
        const val STEP = 1 shl 18

        /** The same for a capital and a small letter, as in String.contains with ignoreCase. */
        fun fold(letter: Char): Char = if (letter < '\u0080') (if (letter in 'A'..'Z') letter + 32 else letter) else letter.uppercaseChar().lowercaseChar()
    }
}

/** The message is shown to the user, so it must never contain a URL: those carry the password. */
open class XtreamException(message: String) : IOException(message)

/** The provider does not know this login, or does not accept it any more. */
class LoginRefused(message: String) : XtreamException(message)

/** Blocking client for the Xtream player API. */
class Xtream(login: Login) {
    private val base = normalizeServer(login.server)
    private val user = encode(login.username.trim())
    private val pass = encode(login.password.trim())

    fun account(): Account {
        val info = call(null) { JSONObject(it.readText()) }.optJSONObject("user_info")
            ?: throw notXtream()
        if (info.optString("auth") != "1") throw LoginRefused("Username or password is not accepted.")
        val status = info.optString("status", "unknown")
        val formats = info.optJSONArray("allowed_output_formats")
        return Account(
            status = status,
            formats = (0 until (formats?.length() ?: 0)).map { formats!!.optString(it) },
            maxConnections = info.optString("max_connections", "unknown"),
        )
    }

    /**
     * Fetches a whole list, because Xtream has no way to ask for only what is new.
     * Titles that are the same as in [previous] are shared with it, so that two versions of a very large list fit in memory.
     * Returns [previous] itself if nothing changed. [onItem] can throw to stop halfway.
     */
    fun catalog(section: Section, previous: Catalog? = null, onItem: () -> Unit = {}): Catalog {
        val traits = Traits.Builder()
        val entries = list(section.entriesAction) { fields ->
            onItem()
            val entry = entry(section, fields)
            if (section != Section.LIVE) traits.add(entry.name, fields)
            previous?.byKey?.get(entry.key)?.takeIf { it == entry } ?: entry
        }
        val filled = entries.mapTo(HashSet()) { it.categoryId }
        val categories = list(section.categoriesAction) { Category(it["category_id"].orEmpty(), it["category_name"].orEmpty()) }
            .filter { it.id in filled }
        if (previous != null && entries == previous.entries && categories == previous.categories) return previous
        return Catalog(categories, entries, traits.build())
    }

    /** Providers differ in what they put in their lists, and in how they call it. */
    private fun Traits.Builder.add(name: String, fields: Map<String, String?>) {
        fun first(vararg names: String) = names.firstNotNullOfOrNull { field -> fields[field]?.takeIf { it.isNotBlank() && it != "0" } }
        val rating = first("rating") ?: first("rating_5based")?.toFloatOrNull()?.let { "${it * 2}" }
        add(name, first("genre"), first("cast", "actors"), first("director"), rating, first("year", "releaseDate", "release_date", "releasedate"))
    }

    private fun entry(section: Section, fields: Map<String, String?>): Entry {
        val name = fields["name"].orEmpty()
        val category = fields["category_id"].orEmpty()
        fun image(field: String) = fields[field]?.takeIf(String::isNotBlank)
        fun time(field: String) = fields[field]?.toLongOrNull() ?: 0
        return when (section) {
            Section.LIVE -> Video(Kind.LIVE, fields["stream_id"].orEmpty(), name, category, image("stream_icon"))
            Section.MOVIES ->
                Video(Kind.MOVIE, fields["stream_id"].orEmpty(), name, category, image("stream_icon"), fields["container_extension"] ?: "mp4", time("added"))
            Section.SERIES -> Series(fields["series_id"].orEmpty(), name, category, image("cover"), time("last_modified"))
        }
    }

    fun seriesDetails(series: Series): SeriesDetails = call("get_series_info&series_id=${encode(series.id)}") { text ->
        val json = JSONObject(text.readText())
        // Seasons come as an object keyed by season number, or on some servers as a plain list.
        val lists = json.optJSONObject("episodes")?.let { byNumber -> byNumber.keys().asSequence().mapNotNull(byNumber::optJSONArray).toList() }
            ?: json.optJSONArray("episodes")?.let { all -> (0 until all.length()).mapNotNull(all::optJSONArray) }
            ?: emptyList()
        val seasons = lists.filter { it.length() > 0 }.mapIndexed { index, list ->
            val number = list.optJSONObject(0)?.optString("season").orEmpty().ifEmpty { "${index + 1}" }
            Season(number, (0 until list.length()).mapNotNull(list::optJSONObject).map { episode(series, number, it) })
        }
        val info = json.optJSONObject("info")
        SeriesDetails(info.text("plot"), seasons.sortedBy { it.number.toIntOrNull() ?: Int.MAX_VALUE }, info.text("genre"), backdrop(info))
    }

    private fun episode(series: Series, season: String, json: JSONObject): Video {
        val number = json.optString("episode_num")
        val title = json.text("title")
        // Many titles already say which show and episode it is.
        val name = if (EPISODE_CODE.containsMatchIn(title)) title else "${series.name} S${season.padStart(2, '0')}E${number.padStart(2, '0')} $title".trim()
        val shortTitle = EPISODE_CODE.find(title)?.let { title.substring(it.range.last + 1).trim(' ', '-', ':', '.') } ?: title
        return Video(
            Kind.EPISODE, json.optString("id"), name, "", series.image, json.text("container_extension").ifEmpty { "mp4" },
            episode = Episode(series, season, number, shortTitle),
        )
    }

    fun movieInfo(movie: Video): MovieInfo = call("get_vod_info&vod_id=${encode(movie.id)}") {
        val info = JSONObject(it.readText()).optJSONObject("info")
        MovieInfo(
            plot = info.text("plot").ifEmpty { info.text("description") },
            year = YEAR.find(info.text("releasedate").ifEmpty { info.text("release_date") })?.value.orEmpty(),
            genre = info.text("genre"),
            minutes = (info?.optInt("duration_secs") ?: 0) / 60,
            backdrop = backdrop(info),
            cast = info.text("cast").ifEmpty { info.text("actors") },
            director = info.text("director"),
        )
    }

    /** A wide picture. It comes as a list or as a single address. */
    private fun backdrop(info: JSONObject?): String? =
        (info?.optJSONArray("backdrop_path")?.optString(0) ?: info.text("backdrop_path")).takeIf { it.startsWith("http") }

    /** What is on now and next on a live channel, oldest first. */
    fun guide(channel: Video): List<Programme> = call("get_short_epg&stream_id=${encode(channel.id)}&limit=12") { text ->
        val listings = JSONObject(text.readText()).optJSONArray("epg_listings")
        (0 until (listings?.length() ?: 0)).mapNotNull { listings!!.optJSONObject(it) }
            .map { Programme(decode(it.text("title")), decode(it.text("description")), it.optLong("start_timestamp"), it.optLong("stop_timestamp")) }
            .filter { it.stop > it.start }
            .sortedBy { it.start }
    }

    fun url(video: Video, extension: String) = "$base/${video.kind.path}/$user/$pass/${video.id}.$extension"

    /** Reads item by item, because a provider can have tens of thousands of channels. */
    private fun <T> list(action: String, create: (Map<String, String?>) -> T): List<T> = call(action) { text ->
        val reader = JsonReader(text)
        val items = mutableListOf<T>()
        // A list can have hundreds of thousands of items, and values such as a category come back in many of them.
        val same = HashMap<String, String>()
        reader.beginArray()
        while (reader.hasNext()) {
            val fields = HashMap<String, String?>()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                when (reader.peek()) {
                    JsonToken.STRING, JsonToken.NUMBER ->
                        if (name in wanted) fields[name] = reader.nextString().let { if (name in repeated) same.getOrPut(it) { it } else it } else reader.skipValue()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            items += create(fields)
        }
        items
    }

    private fun <T> call(action: String?, read: (Reader) -> T): T {
        val query = "username=$user&password=$pass" + if (action == null) "" else "&action=$action"
        var url = URL("$base/player_api.php?$query")
        try {
            // HttpURLConnection does not follow redirects between http and https by itself.
            repeat(5) {
                val connection = url.openConnection() as HttpURLConnection
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.instanceFollowRedirects = false
                try {
                    val code = connection.responseCode
                    when {
                        code in 300..399 -> url = URL(url, connection.getHeaderField("Location") ?: throw XtreamException("The server sent a broken redirect."))
                        code == 401 || code == 403 -> throw LoginRefused("The server refused this login (HTTP $code).")
                        // Some panels answer a login they do not recognise with these non-standard codes.
                        code == 511 || code == 513 -> throw LoginRefused(
                            "The server does not accept this username or password (HTTP $code). Use Show to check every character, including capitals.",
                        )
                        code != 200 -> throw XtreamException("The server answered with error HTTP $code.")
                        else -> return connection.inputStream.bufferedReader().use(read)
                    }
                } finally {
                    connection.disconnect()
                }
            }
        } catch (e: XtreamException) {
            throw e
        } catch (e: CancellationException) {
            throw e // This is an IllegalStateException too.
        } catch (e: JSONException) {
            throw notXtream()
        } catch (e: MalformedJsonException) {
            throw notXtream()
        } catch (e: IllegalStateException) {
            throw notXtream() // JsonReader found another structure than expected.
        } catch (e: IOException) {
            throw XtreamException("Could not reach the server (${e.javaClass.simpleName}). Check the address and port.")
        }
        throw XtreamException("The server keeps redirecting.")
    }

    private fun notXtream() = XtreamException("This server did not answer like an Xtream server.")

    companion object {
        private val repeated = setOf("category_id", "container_extension")
        private val wanted = repeated + setOf("name", "category_name", "stream_id", "stream_icon", "series_id", "cover", "added", "last_modified") +
            setOf("genre", "cast", "actors", "director", "rating", "rating_5based", "year", "releaseDate", "release_date", "releasedate")
        private val EPISODE_CODE = Regex("""S\d+\s*E\d+""", RegexOption.IGNORE_CASE)
        private val YEAR = Regex("""(19|20)\d\d""")

        fun normalizeServer(input: String): String {
            val text = input.trim()
            val withScheme = if (text.contains("://")) text else "http://$text"
            return withScheme.substringBefore('?').removeSuffix("/player_api.php").removeSuffix("/get.php").trimEnd('/')
        }

        private fun JSONObject?.text(name: String) = if (this == null || isNull(name)) "" else optString(name)

        /** Guide texts are Base64. Some servers send them as plain text instead. */
        private fun decode(value: String): String = try {
            String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8).takeUnless { '\uFFFD' in it } ?: value
        } catch (e: IllegalArgumentException) {
            value
        }

        // URLEncoder writes a space as "+", which is wrong inside a path.
        private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
