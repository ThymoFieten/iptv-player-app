package app.iptvcast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Uses made-up providers, because the suggestions have to work for any list and any taste. */
class RecommenderTest {
    private val genres = listOf("Action", "Comedy", "Drama", "Horror", "Romance", "Science Fiction", "Animation", "Crime", "Documentary", "Western")
    private val languages = listOf("NL", "EN", "DE", "FR", "AR", "PL")

    /** What each made-up title really is, also if the provider does not tell. */
    private class Truth(val genre: Int, val language: String)
    private class Provider(val catalog: Catalog, val truth: Map<String, Truth>, val facts: Map<String, Facts>)

    /** Every title is in the list in one to three languages. Actors mostly stick to one genre. */
    private fun provider(section: Section, titles: Int, details: Boolean = true, ratings: Boolean = true, codes: Boolean = true, seed: Int = 1, genreGroups: Boolean = true): Provider {
        val random = Random(seed)
        val traits = Traits.Builder()
        val truth = HashMap<String, Truth>()
        val facts = HashMap<String, Facts>()
        val entries = ArrayList<Entry>()
        while (entries.size < titles) {
            val number = entries.size
            val genre = random.nextInt(genres.size)
            val second = random.nextInt(genres.size)
            val people = titles / 50 + 5
            val cast = (1..4).joinToString { "Actor ${if (random.nextInt(4) == 0) random.nextInt(people * 10) else genre * people + random.nextInt(people)}" }
            val rating = "%.1f".format(java.util.Locale.ROOT, 3 + random.nextDouble() * 6)
            for (language in languages.shuffled(random).take(random.nextInt(1, 4))) {
                val id = "${entries.size}"
                val name = "$language - ${word(number)} ${word(number / 7 + 90_000)} (${random.nextInt(1970, 2026)})"
                val category = "${languages.indexOf(language) * 100 + if (genreGroups) genre else random.nextInt(genres.size)}"
                entries += if (section == Section.SERIES) Series(id, name, category, null) else Video(Kind.MOVIE, id, name, category, null, "mkv")
                truth[entries.last().key] = Truth(genre, language)
                val told = Facts("${genres[genre]}, ${genres[second]}", cast, "Director ${genre * 1000 + random.nextInt(titles / 100 + 2)}")
                facts[entries.last().key] = told
                traits.add(name, told.genre.takeIf { details }, told.cast.takeIf { details }, told.director.takeIf { details }, rating.takeIf { ratings })
            }
        }
        val categories = languages.flatMapIndexed { index, language -> genres.mapIndexed { genre, name -> Category("${index * 100 + genre}", if (codes) "$language | $name" else "$name $index") } }
        return Provider(Catalog(categories, entries, traits.build()).prepare(), truth, facts)
    }

    private fun word(number: Int): String = buildString { var rest = number + 1000; while (rest > 0) { append('a' + rest % 26); rest /= 26 } }

    private fun likes(provider: Provider, genre: Int, language: String, count: Int, seed: Int = 5) =
        provider.truth.filter { it.value.genre == genre && it.value.language == language }.keys.sorted().shuffled(Random(seed)).take(count).map { Taste(it, 1f) }

    private fun share(provider: Provider, entries: List<Entry>, fits: (Truth) -> Boolean) = entries.count { fits(provider.truth.getValue(it.key)) } / entries.size.toFloat()

    @Test
    fun followsAnyTasteOnAnyProvider() {
        val providers = mapOf(
            "everything" to provider(Section.MOVIES, 20_000),
            "no genre or cast" to provider(Section.MOVIES, 20_000, details = false),
            "no details at all" to provider(Section.MOVIES, 20_000, details = false, ratings = false),
            "no language codes" to provider(Section.MOVIES, 20_000, codes = false),
        )
        for ((label, provider) in providers) for (genre in genres.indices) for (language in listOf("NL", "DE", "AR")) for (count in listOf(2, 6)) {
            val tastes = likes(provider, genre, language, count)
            val found = Recommender(mapOf(Section.MOVIES to provider.catalog), tastes).suggest(Section.MOVIES)!!
            val rightGenre = share(provider, found.entries) { it.genre == genre }
            val rightLanguage = share(provider, found.entries) { it.language == language }
            if (genre < 2 && language == "NL") println("$label, ${genres[genre]}, $count liked: genre $rightGenre, language $rightLanguage")
            assertTrue(found.personal)
            assertEquals(30, found.entries.size)
            assertTrue("$label, ${genres[genre]} $language, $count liked: genre $rightGenre", rightGenre >= 0.5f)
            assertTrue("$label, ${genres[genre]} $language, $count liked: language $rightLanguage", rightLanguage >= 0.5f)
        }
    }

    /** The groups say nothing about the genre here, such as "NL | 2024", so everything comes from looking up a few movies. */
    @Test
    fun learnsFromAFewLookups() {
        val provider = provider(Section.MOVIES, 20_000, details = false, genreGroups = false)
        val results = genres.indices.map { genre ->
            val tastes = likes(provider, genre, "NL", 6)
            val known = HashMap<String, Facts>()
            fun suggest() = Recommender(mapOf(Section.MOVIES to provider.catalog), tastes, facts = known).suggest(Section.MOVIES)!!
            fun fitting() = suggest().entries.count { genres[genre] in provider.facts.getValue(it.key).genre } / 30f
            val before = fitting()
            while (known.size < 300) {
                val next = suggest().unclear.map { it.key }.filter { it !in known }.take(300 - known.size).ifEmpty { break }
                next.forEach { known[it] = provider.facts.getValue(it) }
            }
            val after = fitting()
            println("${genres[genre]}: $before without lookups, $after after ${known.size}")
            before to after
        }
        assertTrue(results.map { it.second }.average() >= 2 * results.map { it.first }.average())
    }

    @Test
    fun looksUpNothingWithoutNeed() {
        val complete = provider(Section.MOVIES, 5_000)
        assertEquals(emptyList<Entry>(), Recommender(mapOf(Section.MOVIES to complete.catalog), likes(complete, 1, "NL", 3)).suggest(Section.MOVIES)!!.unclear)
        val bare = provider(Section.MOVIES, 5_000, details = false)
        assertEquals("nothing is known about a new user", emptyList<Entry>(), Recommender(mapOf(Section.MOVIES to bare.catalog), emptyList()).suggest(Section.MOVIES)!!.unclear)
        assertTrue(Recommender(mapOf(Section.MOVIES to bare.catalog), likes(bare, 1, "NL", 3)).suggest(Section.MOVIES)!!.unclear.size in 4..125)
    }

    @Test
    fun coversBothSidesOfAMixedTaste() {
        val provider = provider(Section.MOVIES, 20_000)
        val tastes = likes(provider, 3, "EN", 4) + likes(provider, 6, "NL", 4)
        val found = Recommender(mapOf(Section.MOVIES to provider.catalog), tastes).suggest(Section.MOVIES)!!.entries
        val horror = share(provider, found) { it.genre == 3 }
        val animation = share(provider, found) { it.genre == 6 }
        println("mixed: horror $horror, animation $animation")
        assertTrue("$horror and $animation", horror >= 0.2f && animation >= 0.2f)
    }

    @Test
    fun moviesSayWhatSeriesSomeoneLikes() {
        val movies = provider(Section.MOVIES, 5_000)
        val series = provider(Section.SERIES, 5_000, seed = 2)
        val found = Recommender(mapOf(Section.MOVIES to movies.catalog, Section.SERIES to series.catalog), likes(movies, 7, "NL", 5)).suggest(Section.SERIES)!!
        val crime = share(series, found.entries) { it.genre == 7 }
        println("series from movies: $crime, language ${share(series, found.entries) { it.language == "NL" }}")
        assertTrue("$crime", crime >= 0.5f)
    }

    @Test
    fun startsWithWellRatedTitlesInTheLanguageOfThePhone() {
        val provider = provider(Section.MOVIES, 5_000)
        val found = Recommender(mapOf(Section.MOVIES to provider.catalog), emptyList(), languages = mapOf("DE" to 0.8f, "EN" to 0.4f)).suggest(Section.MOVIES)!!
        assertFalse(found.personal)
        assertTrue(share(provider, found.entries) { it.language == "DE" } >= 0.8f)
        val places = provider.catalog.entries.withIndex().associate { it.value.key to it.index }
        assertTrue(found.entries.all { provider.catalog.traits.rating(places.getValue(it.key)) >= 7 })
        // Without ratings there is nothing to go on.
        val bare = provider(Section.MOVIES, 500, details = false, ratings = false)
        assertNull(Recommender(mapOf(Section.MOVIES to bare.catalog), emptyList()).suggest(Section.MOVIES))
        assertNull(Recommender(mapOf(Section.MOVIES to Catalog(emptyList(), emptyList()).prepare()), emptyList()).suggest(Section.MOVIES))
    }

    private fun small(vararg titles: Triple<String, String, String>, categories: List<Category> =
        listOf(Category("1", "NL | Films"), Category("2", "EN | Movies"), Category("3", "XXX Adults")),): Catalog {
        val traits = Traits.Builder()
        val entries = titles.mapIndexed { index, (name, category, genre) ->
            traits.add(name, genre, null, null, "7")
            Video(Kind.MOVIE, "$index", name, category, null, "mkv")
        }
        return Catalog(categories, entries, traits.build()).prepare()
    }

    @Test
    fun showsEachTitleOnceAndNothingSeenOrAdult() {
        val catalog = small(
            Triple("NL - Night Train (2019)", "1", "Horror"), Triple("EN| Night Train 4K", "2", "Horror"),
            Triple("NL - Dark Lake (2020)", "1", "Horror"), Triple("EN - Dark Lake [HEVC]", "2", "Horror"),
            Triple("Night Nurses", "3", "Horror"), Triple("NL - Sunny Day", "1", "Comedy"),
        )
        val found = Recommender(mapOf(Section.MOVIES to catalog), listOf(Taste("movie:0", 1f))).suggest(Section.MOVIES)!!
        assertEquals(listOf("NL - Dark Lake (2020)", "NL - Sunny Day"), found.entries.map { it.name })
    }

    @Test
    fun givingUpOnTitlesLowersThatGenre() {
        val catalog = small(*(0 until 60).map { Triple("Title ${word(it)}", "1", if (it % 2 == 0) "Horror" else "Comedy") }.toTypedArray())
        val tastes = listOf(Taste("movie:0", 0.5f), Taste("movie:1", 1f), Taste("movie:2", -0.3f), Taste("movie:4", -0.3f), Taste("movie:6", -0.3f))
        val found = Recommender(mapOf(Section.MOVIES to catalog), tastes).suggest(Section.MOVIES)!!
        assertTrue(found.entries.take(20).all { it.id().toInt() % 2 == 1 })
    }

    private fun Entry.id() = key.substringAfter(':')

    @Test
    fun readsNamesOfGroupsAndTitles() {
        assertEquals(listOf("NL", "NL", "EN", null, null, "NL"), listOf("NL | Actie", "|NL| ACTIE", "[EN] Action", "Action", "ACTIE", "NL┃FILMS").map(Recommender::languageTag))
        val same = listOf("Amélie (2001)", "NL - Amelie", "4K-FR | Amélie [MULTI] 2001", "EN: AMELIE 1080p").map(Recommender::titleKey)
        assertEquals(listOf("amelie"), same.distinct())
        assertEquals(listOf("1917", "blade runner 2049", "mission impossible", "toy story 2"), listOf("1917", "Blade Runner 2049", "Mission: Impossible", "Toy Story 2 (1999)").map(Recommender::titleKey))
    }

    @Test
    fun staysLightWithAVeryLargeList() {
        val movies = provider(Section.MOVIES, 180_000)
        val series = provider(Section.SERIES, 50_000, seed = 2)
        val tastes = genres.indices.flatMap { likes(movies, it, "NL", 10) }
        repeat(4) {
            val start = System.nanoTime()
            val recommender = Recommender(mapOf(Section.MOVIES to movies.catalog, Section.SERIES to series.catalog), tastes)
            assertEquals(30, recommender.suggest(Section.MOVIES)!!.entries.size)
            assertEquals(30, recommender.suggest(Section.SERIES)!!.entries.size)
            println("230,000 titles, 100 liked: ${(System.nanoTime() - start) / 1_000_000} ms")
        }
        val traits = movies.catalog.traits
        println("Traits of ${traits.size} movies: ${(traits.until(traits.size - 1) * 4L + traits.size * 7L) / 1_000_000} MB; ${traits.summary()}")
    }
}
