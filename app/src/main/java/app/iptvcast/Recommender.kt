package app.iptvcast

import java.io.DataOutputStream
import java.text.Normalizer
import java.util.IdentityHashMap
import java.util.PriorityQueue
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/** What a provider tells about one movie when asked for it. Many leave these out of their lists. */
data class Facts(val genre: String = "", val cast: String = "", val director: String = "", val year: String = "") {
    val isEmpty get() = genre.isBlank() && cast.isBlank() && director.isBlank()

    fun toText() = listOf(genre, cast, director, year).joinToString("\t") { it.replace('\t', ' ') }

    companion object {
        fun fromText(text: String): Facts {
            val parts = text.split('\t')
            fun part(index: Int) = parts.getOrNull(index).orEmpty()
            return Facts(part(0), part(1), part(2), part(3))
        }
    }
}

/**
 * What a provider tells about the titles of a list, by their place in it.
 * Kept as numbers in a few large arrays, because a list can have hundreds of thousands of titles.
 */
class Traits private constructor(private val starts: IntArray, private val ids: IntArray, private val ratings: ByteArray, private val years: ShortArray) {
    val size get() = ratings.size

    /** From 0 to 10, where 0 is unknown. */
    fun rating(index: Int) = ratings[index] / 10f

    /** 0 if unknown. */
    fun year(index: Int) = years[index].toInt()

    fun from(index: Int) = starts[index]
    fun until(index: Int) = starts[index + 1]

    /** One trait, such as a genre or an actor. The same one has the same number in every list. */
    fun id(place: Int) = ids[place]

    fun has(index: Int, kind: Int) = (from(index) until until(index)).any { ids[it] and KIND_BITS == kind }

    /** Whether there is more to compare than a name, a rating and a group. */
    fun hasDetails(index: Int) = (from(index) until until(index)).any { ids[it] and KIND_BITS != WORD }

    /** A copy with what was looked up for some titles, by their place in the list. */
    fun with(facts: Map<Int, Facts>): Traits {
        if (facts.isEmpty()) return this
        val builder = Builder()
        for (index in 0 until size) builder.copy(this, index, facts[index].takeIf { !hasDetails(index) })
        return builder.build()
    }

    /** How much this provider tells, for the report. */
    fun summary(): String {
        if (size == 0) return "no titles"
        fun share(has: (Int) -> Boolean) = "${(0 until size).count(has) * 100L / size}%"
        fun kind(kind: Int) = share { has(it, kind) }
        return "genre ${kind(GENRE)}, cast ${kind(CAST)}, director ${kind(DIRECTOR)}, rating ${share { ratings[it] > 0 }}, year ${share { years[it] > 0 }}"
    }

    internal fun write(out: DataOutputStream) {
        out.writeInt(size)
        out.writeInt(ids.size)
        starts.forEach(out::writeInt)
        ids.forEach(out::writeInt)
        out.write(ratings)
        years.forEach { out.writeInt(it.toInt()) }
    }

    class Builder {
        private var starts = IntArray(1024)
        private var ids = IntArray(8192)
        private var ratings = ByteArray(1024)
        private var years = ShortArray(1024)
        private var size = 0
        private var used = 0

        fun add(name: String, genre: String? = null, cast: String? = null, director: String? = null, rating: String? = null, year: String? = null) {
            details(genre, cast, director)
            words(name)
            val score = rating?.replace(',', '.')?.toFloatOrNull() ?: 0f
            finish(
                if (score > 0 && score <= 10) (score * 10).toInt().toByte() else 0,
                (year?.let { YEAR.find(it) } ?: YEAR_IN_NAME.findAll(name).lastOrNull())?.value?.toShort() ?: 0,
            )
        }

        fun copy(from: Traits, index: Int, facts: Facts?) {
            if (facts != null) details(facts.genre, facts.cast, facts.director)
            for (place in from.from(index) until from.until(index)) putId(from.id(place))
            val year = from.years[index]
            finish(from.ratings[index], if (year > 0) year else facts?.let { YEAR.find(it.year) }?.value?.toShort() ?: 0)
        }

        private fun details(genre: String?, cast: String?, director: String?) {
            names(genre, GENRES, 4) { put(GENRE, genreAliases[it] ?: it) }
            names(cast, PEOPLE, 4) { put(CAST, it) }
            names(director, PEOPLE, 1) { put(DIRECTOR, it) }
        }

        private fun finish(rating: Byte, year: Short) {
            if (size + 1 >= starts.size) {
                starts = starts.copyOf(size * 2)
                ratings = ratings.copyOf(size * 2)
                years = years.copyOf(size * 2)
            }
            ratings[size] = rating
            years[size] = year
            size++
            starts[size] = used
        }

        fun build() = Traits(starts.copyOf(size + 1), ids.copyOf(used), ratings.copyOf(size), years.copyOf(size))

        private fun put(kind: Int, text: String) = putId((text.hashCode() shl 3) or kind)

        private fun putId(id: Int) {
            if (used == ids.size) ids = ids.copyOf(used * 2)
            ids[used++] = id
        }

        private inline fun names(text: String?, separators: CharArray, most: Int, add: (String) -> Unit) {
            if (text.isNullOrBlank()) return
            var count = 0
            for (part in text.splitToSequence(*separators)) {
                val name = part.trim().lowercase()
                if (name.isEmpty() || name == "n/a" || name == "null") continue
                add(name)
                if (++count == most) return
            }
        }

        /** The words of a title link sequels. Common words hardly count, so they need no list here. */
        private fun words(name: String) {
            var start = -1
            var count = 0
            for (at in 0..name.length) {
                if (at < name.length && name[at].isLetter()) {
                    if (start < 0) start = at
                } else if (start >= 0) {
                    if (at - start >= 3 && count++ < 5) put(WORD, name.substring(start, at).lowercase())
                    start = -1
                }
            }
        }
    }

    companion object {
        const val GENRE = 0
        const val CAST = 1
        const val DIRECTOR = 2
        const val WORD = 3
        const val KIND_BITS = 7
        val NONE = Builder().build()

        internal fun read(from: ListReader): Traits {
            val size = from.int()
            val used = from.int()
            return Traits(IntArray(size + 1) { from.int() }, IntArray(used) { from.int() }, ByteArray(size) { from.byte() }, ShortArray(size) { from.int().toShort() })
        }

        private val GENRES = charArrayOf(',', '/', '&', '|', ';')
        private val PEOPLE = charArrayOf(',', '|', ';', '/')
        // Series and movies name this genre differently, also within one provider.
        private val genreAliases = mapOf("sci-fi" to "science fiction", "scifi" to "science fiction", "sf" to "science fiction")
        private val YEAR = Regex("""(19|20)\d\d""")
        private val YEAR_IN_NAME = Regex("""(?<=[(\[ ])(19|20)\d\d(?=[)\]]|$)""")
    }
}

/** What someone thinks of a title, by its [Entry.key]: above 0 is liked, below 0 is given up on. */
data class Taste(val key: String, val weight: Float)

/** [personal] is false for someone the app knows nothing about yet. They get well rated titles. */
data class Suggestions(
    val personal: Boolean, val entries: List<Entry>,
    /** The titles worth asking the provider about, most useful first, because its list has no details for them. */
    val unclear: List<Entry> = emptyList(),
)

/**
 * Finds titles that resemble what someone liked. Runs on the phone and tells nobody.
 * It learns nothing in advance, so it works for any provider and any taste. What a provider leaves out just does not count.
 */
class Recommender(
    private val catalogs: Map<Section, Catalog>,
    private val tastes: List<Taste>,
    /** Whether the user starred this group. */
    private val isStarred: (Section, Category) -> Boolean = { _, _ -> false },
    /** Country and language codes in capitals, with how well they suit the user. Only matters while little is known. */
    private val languages: Map<String, Float> = emptyMap(),
    private val thisYear: Int = java.time.LocalDate.now().year,
    /** What was looked up before, by [Entry.key]. */
    facts: Map<String, Facts> = emptyMap(),
    /** Titles marked as another language are not suggested, but do tell what someone likes. Empty for all languages. */
    private val chosenLanguages: Set<String> = emptySet(),
) {
    private val traitsOf = catalogs.mapValues { (section, catalog) ->
        if (section == Section.LIVE || facts.isEmpty() || catalog.traits.size != catalog.entries.size) return@mapValues catalog.traits
        val known = IdentityHashMap<Entry, Facts>()
        facts.forEach { (key, value) -> if (!value.isEmpty) catalog.byKey[key]?.let { known[it] = value } }
        val places = HashMap<Int, Facts>()
        if (known.isNotEmpty()) catalog.entries.forEachIndexed { index, entry -> known[entry]?.let { places[index] = it } }
        catalog.traits.with(places)
    }

    private class Liked(val section: Section, val index: Int, val entry: Entry, val weight: Float)

    private val liked = catalogs.filterKeys { it != Section.LIVE }.flatMap { (section, catalog) ->
        val wanted = IdentityHashMap<Entry, Float>()
        tastes.forEach { taste -> catalog.byKey[taste.key]?.let { wanted[it] = taste.weight } }
        if (wanted.isEmpty()) return@flatMap emptyList()
        catalog.entries.mapIndexedNotNull { index, entry -> wanted[entry]?.let { Liked(section, index, entry, it) } }
            .filter { it.entry.categoryId !in catalog.adult }
    }

    /** Null if there is nothing sensible to suggest. */
    fun suggest(section: Section): Suggestions? {
        val catalog = catalogs[section] ?: return null
        val traits = traitsOf.getValue(section)
        if (traits.size != catalog.entries.size) return null
        val evidence = liked.sumOf { it.weight.coerceAtLeast(0f).toDouble() }.toFloat()
        val personal = evidence >= ENOUGH
        if (!personal && (0 until traits.size).none { traits.rating(it) > 0 }) return null
        val trust = evidence / (evidence + 1)

        val wanted = profile(section, traits)
        val groups = groupScores(section, catalog)
        val unknown = usualLikeness(traits, wanted)
        fun likenessOf(index: Int, times: Map<Int, Int>?) =
            likeness(traits, index, wanted, times) + (groups[catalog.entries[index].categoryId]?.alike ?: 0f) + if (traits.hasDetails(index)) 0f else unknown
        val marks = ListLanguages(catalog.categories)
        val alike = FloatArray(traits.size) { index ->
            val entry = catalog.entries[index]
            if (entry.categoryId in catalog.adult || !marks.shows(entry, chosenLanguages)) Float.NEGATIVE_INFINITY else likenessOf(index, null)
        }
        val scale = best(alike.size, 20) { alike[it] }.lastOrNull()?.let { alike[it] }?.takeIf { it > 0 } ?: 1f
        fun score(index: Int, likeness: Float): Float {
            val group = groups[catalog.entries[index].categoryId]
            // A very high rating mostly means that only a few people voted.
            val rating = traits.rating(index).let { if (it > 9.2f) 6.5f else it }
            val quality = if (rating == 0f) 0f else ((rating - 6) / 2.5f).coerceIn(-1f, 1f)
            val recent = if (traits.year(index) in thisYear - 4..thisYear) 0.3f else 0f
            val start = quality + recent + (group?.start ?: 0f)
            return trust * (likeness / scale + 0.15f * quality - if (group?.foreign == true) 0.5f else 0f) + (1 - trust) * start
        }

        val candidates = best(traits.size, CANDIDATES) { if (alike[it].isInfinite()) alike[it] else score(it, alike[it]) }
        val seen = liked.mapTo(HashSet()) { titleKey(it.entry.name) }
        // Providers list the same movie several times, in other languages and qualities. The best match comes first.
        val open = candidates.filterTo(ArrayList()) { seen.add(titleKey(catalog.entries[it].name)) }
        val unclear = if (!personal) emptyList() else {
            val own = liked.filter { it.section == section && it.weight > 0 && !traits.hasDetails(it.index) }.sortedByDescending { it.weight }.take(MOST_LIKED)
            own.map { it.entry } + open.take(LOOK_AHEAD).filterNot(traits::hasDetails).map(catalog.entries::get)
        }
        val times = HashMap<Int, Int>()
        val chosen = ArrayList<Entry>()
        while (chosen.size < MOST && open.isNotEmpty()) {
            // Every pick makes its own traits count a little less, so that the row does not show one actor or genre only.
            val next = open.maxBy { score(it, likenessOf(it, times)) }
            open.remove(next)
            chosen += catalog.entries[next]
            for (place in traits.from(next) until traits.until(next)) if (traits.id(place) in wanted) times.merge(traits.id(place), 1, Int::plus)
        }
        return if (chosen.isEmpty()) null else Suggestions(personal, chosen, unclear)
    }

    /**
     * How much the details of a title add on average. A title without details gets this much:
     * otherwise any title with details would beat it, and a poor match would not fall below it.
     */
    private fun usualLikeness(traits: Traits, wanted: Map<Int, Float>): Float {
        val own = liked.mapTo(HashSet()) { it.index }
        var sum = 0f
        var count = 0
        for (index in 0 until traits.size) if (index !in own && traits.hasDetails(index)) {
            sum += likeness(traits, index, wanted, null, details = true)
            count++
        }
        return if (count == 0) 0f else sum / count
    }

    /** How much each trait counts: more if it is in more liked titles, and less if it is in many titles of the list. */
    private fun profile(section: Section, traits: Traits): Map<Int, Float> {
        val wanted = HashMap<Int, Float>()
        for (item in liked) {
            val own = traitsOf.getValue(item.section)
            if (item.index >= own.size) continue
            val weight = if (item.section == section) item.weight else item.weight / 2
            val counts = counts(own, item.index)
            for (place in own.from(item.index) until own.until(item.index)) {
                val id = own.id(place)
                val kind = id and Traits.KIND_BITS
                wanted.merge(id, weight * kindWeights[kind] / sqrt(counts[kind].toFloat()), Float::plus)
            }
        }
        val found = HashMap<Int, Int>()
        if (wanted.isNotEmpty()) for (place in 0 until traits.until(traits.size - 1)) traits.id(place).let { if (it in wanted) found.merge(it, 1, Int::plus) }
        // Compared to the titles that have such a trait at all: a provider can leave out the genre of nearly every title.
        val known = IntArray(kindWeights.size) { kind -> (0 until traits.size).count { traits.has(it, kind) } }
        return wanted.filterKeys { it in found }.mapValues { (id, weight) -> weight * rarity(found.getValue(id), known[id and Traits.KIND_BITS]) }
    }

    private fun likeness(traits: Traits, index: Int, wanted: Map<Int, Float>, times: Map<Int, Int>?, details: Boolean = false): Float {
        if (wanted.isEmpty()) return 0f
        var sum = 0f
        var counts: IntArray? = null
        for (place in traits.from(index) until traits.until(index)) {
            val id = traits.id(place)
            if (details && id and Traits.KIND_BITS == Traits.WORD) continue
            val weight = wanted[id] ?: continue
            val known = counts ?: counts(traits, index).also { counts = it }
            sum += weight / sqrt(known[id and Traits.KIND_BITS].toFloat()) * (times?.get(id)?.let { maxOf(0.3f, REPEAT.pow(it)) } ?: 1f)
        }
        return sum
    }

    private fun counts(traits: Traits, index: Int) =
        IntArray(kindWeights.size).also { for (place in traits.from(index) until traits.until(index)) it[traits.id(place) and Traits.KIND_BITS]++ }

    /** [alike] adds to the likeness, and [start] counts while little is known. */
    private class GroupScore(val alike: Float, val foreign: Boolean, val start: Float)

    /** A group often stands for a genre and a language, and every provider has groups. */
    private fun groupScores(section: Section, catalog: Catalog): Map<String, GroupScore> {
        val own = HashMap<String, Float>()
        val tags = HashMap<String, Float>()
        for (item in liked) {
            if (item.section == section) own.merge(item.entry.categoryId, item.weight, Float::plus)
            val name = catalogs.getValue(item.section).categories.firstOrNull { it.id == item.entry.categoryId }?.name
            if (name != null && item.weight > 0) languageTag(name)?.let { tags.merge(it, item.weight, Float::plus) }
        }
        val tagged = tags.values.sum()
        return catalog.categories.associate { category ->
            val tag = languageTag(category.name)
            val starred = isStarred(section, category)
            val size = catalog.byCategory[category.id].orEmpty().size
            val alike = ((own[category.id] ?: 0f) + if (starred) 0.5f else 0f) * rarity(size, catalog.entries.size) * 0.5f
            // Someone who watched enough in some languages rarely wants one they never chose.
            val foreign = tag != null && tagged >= 2 && tag !in tags && !starred
            category.id to GroupScore(alike, foreign, (if (starred) 0.8f else 0f) + (languages[tag] ?: 0f))
        }
    }

    /** The places with the highest scores, best first. */
    private inline fun best(size: Int, most: Int, score: (Int) -> Float): List<Int> {
        val queue = PriorityQueue<Pair<Float, Int>>(most + 1, compareBy { it.first })
        for (index in 0 until size) {
            val value = score(index)
            if (value.isInfinite() || queue.size == most && value <= queue.peek()!!.first) continue
            queue.add(value to index)
            if (queue.size > most) queue.poll()
        }
        return queue.sortedByDescending { it.first }.map { it.second }
    }

    companion object {
        /** About one title that was watched to the end or starred. */
        const val ENOUGH = 0.9f
        const val MOST = 30
        private const val CANDIDATES = 400
        /** How many liked titles and how many likely suggestions to look up when the list has no details. */
        private const val MOST_LIKED = 25
        private const val LOOK_AHEAD = 100
        private const val REPEAT = 0.85f
        /** By kind: genre, cast, director, word. Genres are common, so their rarity already lowers them a lot. */
        private val kindWeights = floatArrayOf(3f, 0.8f, 0.8f, 0.5f)

        /** 1 for something unique, 0 for something that every title has. */
        private fun rarity(count: Int, total: Int) = if (total < 2) 0f else (ln(total.toFloat() / count.coerceAtLeast(1)) / ln(total.toFloat())).coerceIn(0f, 1f)

        private val TAG = Regex("""^[^\p{L}\d]*([A-Z]{2,3})(?![\p{L}\d])""")

        /** The country or language in front of a group name, such as NL in "NL | Action". */
        fun languageTag(group: String): String? = TAG.find(group)?.groupValues?.get(1)

        private val PREFIX = Regex("""^[^\p{L}\d]*[A-Z0-9]{2,3}(-[A-Z0-9]{2,3})?[\])]?\s*([${LanguageMarks.BARS}:]|\s[-–])\s*""")
        private val BRACKETS = Regex("""\([^)]*\)|\[[^]]*]""")
        private val LABELS = Regex("""\b(4k|uhd|fhd|hd|sd|hdr|hevc|x26[45]|1080p|2160p|720p|multi|subs?|dub(bed)?)\b""")
        private val LAST_YEAR = Regex("""(?<=\S)[ -]+(19|20)[0-2]\d\s*$""")
        private val MARKS = Regex("""\p{M}+""")
        private val OTHER = Regex("""[^\p{L}\d]+""")

        /** The same for all versions of a title: without country, quality, year and accents. */
        fun titleKey(name: String): String {
            val bare = name.replaceFirst(PREFIX, "").replace(BRACKETS, " ").trim().replace(LAST_YEAR, "").lowercase()
            val plain = Normalizer.normalize(bare, Normalizer.Form.NFD).replace(MARKS, "")
            return plain.replace(LABELS, " ").replace(OTHER, " ").trim().ifEmpty { name.lowercase().trim() }
        }
    }
}
