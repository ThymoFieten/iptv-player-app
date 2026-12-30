package app.iptvcast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageMarksTest {
    private fun assertGroups(vararg expected: Pair<String, String>) =
        assertEquals(expected.toList(), expected.map { (name, _) -> name to LanguageMarks.ofGroup(name).sorted().joinToString(" ") })

    private fun assertTitles(vararg expected: Pair<String, String>) =
        assertEquals(expected.toList(), expected.map { (name, _) -> name to LanguageMarks.ofTitle(name).sorted().joinToString(" ") })

    @Test
    fun readsTheWaysProvidersMarkGroups() = assertGroups(
        "FR | Action" to "fr", "|NL| ACTIE" to "nl", "[EN] Action" to "en", "NL┃FILMS" to "nl", "TR: Dizi" to "tr", "(PL) Filmy" to "pl", "Fr | Films" to "fr",
        "4K | DE | Filme" to "de", "4K-FR" to "fr", "FR-Action" to "fr", "VOD - IT" to "it", "MOVIES FR" to "fr", "NL FILMS 4K" to "nl", "SE TOP 100" to "",
        "UK SPORTS ᴴᴰ" to "en", "FR ᴿᴬᵂ TNT" to "fr", "✦ ES ✦ CINE" to "es", "🇩🇪 Kino" to "de", "🇦🇷 Deportes" to "es",
        "Turkish series" to "tr", "FILMS FRANÇAIS" to "fr", "Türkiye" to "tr", "Nederlandse films" to "nl", "Saudi Arabia" to "ar", "United Kingdom" to "en", "South Korea" to "ko",
        "NO | Filmer" to "no", "IT MOVIES" to "it", "EN MOVIES" to "en", "DE SPORTS" to "de",
        "AL | Filma" to "sq", "AU | Sports" to "en", "DE" to "de", "DE-4K" to "de", "MOVIES EN" to "en", "IN | Movies" to "hi ml pa ta te",
    )

    @Test
    fun countsEveryLanguageOfAMark() = assertGroups(
        "BE | Sport" to "fr nl", "NL/BE | Kids" to "fr nl", "EN | NL SUBS" to "en nl", "NORDIC" to "da fi no sv", "EX-YU | Filmovi" to "bs hr mk sl sr", "EXYU" to "bs hr mk sl sr",
    )

    @Test
    fun leavesAloneWhatIsNoMark() = assertGroups(
        "4K" to "", "VIP | PPV" to "", "Action" to "", "ACTIE" to "", "UFC" to "", "SCI-FI & FANTASY" to "", "KIDS / SCI-FI" to "", "HI-FI MUSIC" to "",
        "2024" to "", "" to "", "###" to "", "XX | Films" to "",
        // Words that look like a code or a country.
        "IN CINEMAS" to "", "MOVIES IN 4K" to "", "MY MOVIES" to "", "DE BESTE FILMS" to "", "NO ADS" to "", "NO. 1 HITS" to "", "BE IN SPORTS" to "",
        "IT'S SHOWTIME" to "", "AL-JAZEERA" to "",
        "ACTIE EN AVONTUUR" to "", "KINDEREN EN FAMILIE" to "", "FILMS EN 4K" to "", "TV EN VIVO" to "", "EN VIVO" to "", "SERIES DE DRAMA" to "",
        "AL CINEMA" to "", "IL MEGLIO DEL CINEMA" to "", "FILM - IL MEGLIO" to "",
        "AU CINÉMA" to "", "EN CINE" to "", "EN HD" to "", "DE FILMS" to "", "DE SERIES" to "", "AUS KINO" to "", "TAM FILM" to "", "BE SPORTS" to "",
        "MOVIES BY YEAR" to "", "VOD - BY GENRE" to "", "BY GENRE" to "",
        "US OPEN" to "", "French Open" to "", "English Premier League" to "", "Netflix" to "", "To be | or not" to "",
    )

    @Test
    fun readsMarksInFrontOfTitles() = assertTitles(
        "FR - Amélie" to "fr", "EN| Night Train" to "en", "[DE] Dunkel" to "de", "4K-FR | Amélie" to "fr", "NL┃RTL 4 HD" to "nl",
        "UK: BBC One" to "en", "NL-BE | Film" to "fr nl", "|IT| Rai 1" to "it",
        "IT - Chapter Two" to "", "IT: Welcome" to "", "US - 2019" to "", "Us" to "", "NO: Film" to "", "MI-5" to "",
        "WALL-E" to "", "X-Men: First Class" to "", "4K | Dune" to "", "Mission: Impossible" to "",
        "UP - Film" to "", "Ghosts (UK)" to "", "The FR - Film" to "", "" to "",
    )

    @Test
    fun everyLanguageHasAName() {
        val names = LanguageMarks.ofGroup("NL/EN/FR/DE/IT/ES/PT/TR/AR/KU/IR/IL/PL/CZ/SK/HU/RO/BG/GR/AL/EXYU/RU/UA/NORDIC/ISL/BALTIC/IND/PK/BENGALI/CN/JP/KR/VN/TH/FIL").map(LanguageMarks::nameOf)
        assertTrue("$names", names.size > 40 && names.all { it.length > 3 || it == "Lao" } && names.distinct().size == names.size)
        assertTrue("$names", "Dutch" in names && "Norwegian" in names)
    }

    @Test
    fun hidesOnlyWhatIsSurelyAnotherLanguage() {
        val categories = listOf(Category("1", "NL | Films"), Category("2", "FR | Films"), Category("3", "BE | Films"), Category("4", "Drama"))
        val movies = categories.flatMap { group -> listOf("Film", "FR - Film", "NL - Film").mapIndexed { index, name -> Video(Kind.MOVIE, "${group.id}$index", name, group.id, null) } }
        val all = Catalog(categories, movies)
        assertTrue(all.only(emptySet()) === all)
        // The mark of a title wins, and the rest follows the group.
        val dutch = all.only(setOf("nl"))
        assertEquals(listOf("1", "2", "3", "4"), dutch.categories.map { it.id })
        assertEquals(listOf("10", "12", "22", "30", "32", "40", "42"), dutch.entries.map { (it as Video).id })
        assertEquals(12, all.only(setOf("nl", "fr")).entries.size)
        assertEquals(listOf("40"), all.only(setOf("tr")).entries.map { (it as Video).id })
        // A title in a group that the provider did not send has no mark either.
        assertEquals(1, Catalog(emptyList(), listOf(movies[0])).only(setOf("tr")).entries.size)
    }

    @Test
    fun hidesMarkedTitlesInAGroupOfAnotherLanguage() {
        val categories = listOf(Category("1", "EN | New"), Category("2", "NL/EN/AR | New"), Category("3", "New"), Category("4", "NL SUBS"))
        val names = listOf("AR┃ One", "DE┃ Two", "EN┃ Three", "NL┃ Four", "MULTI┃ Five", "Six")
        val all = Catalog(categories, categories.flatMap { group -> names.mapIndexed { index, name -> Video(Kind.MOVIE, "${group.id}$index", name, group.id, null) } })
        fun shown(vararg chosen: String) = all.only(chosen.toSet()).entries.groupBy({ it.categoryId }, { it.name.takeLast(5).trim().substringAfter(' ') })
        val rest = listOf("Three", "Four", "Five", "Six")
        assertEquals(mapOf("1" to rest, "2" to rest, "3" to rest, "4" to listOf("One", "Two") + rest), shown("nl", "en"))
        // In a group with Dutch subtitles, the title says what is spoken.
        assertEquals(6, shown("nl").getValue("4").size)
    }

    @Test
    fun recognisesGroupsAboutSubtitles() {
        val groups = listOf("NL SUBS", "NL ˢᵁᴮˢ", "NL | Ondertiteld", "FR VOSTFR", "TR | Altyazılı", "NL | Submarines", "Films")
        assertEquals(groups.take(5), groups.filter(LanguageMarks::isSubtitled))
    }

    @Test
    fun knowsEveryKindOfBar() {
        for (bar in LanguageMarks.BARS) for (name in listOf("AR$bar Film", "AR $bar Film", "${bar}AR$bar Film", "AR\u00A0$bar\u00A0Film", "AR\u200E$bar Film")) {
            assertEquals("U+%04X in $name".format(bar.code), setOf("ar"), LanguageMarks.ofTitle(name))
            assertEquals("U+%04X in $name".format(bar.code), setOf("ar"), LanguageMarks.ofGroup(name))
        }
        assertEquals("Film", Recommender.titleKey("AR│ Film").replaceFirstChar(Char::uppercase))
        assertEquals("N1", initials("NL│ NPO 1 HD"))
    }

    @Test
    fun staysLightWithAVeryLargeList() {
        val marks = listOf("NL", "FR", "EN", "DE")
        val categories = List(2_000) { Category("$it", if (it % 2 == 0) "${marks[it / 2 % 4]} | Group $it" else "Group $it") }
        val movies = List(250_000) { Video(Kind.MOVIE, "$it", if (it % 3 == 0) "${marks[it % 4]} - Film number $it" else "A film: part $it", "${it % 2_000}", null, added = it.toLong()) }
        val all = Catalog(categories, movies)
        val times = List(4) {
            val start = System.nanoTime()
            assertTrue(all.only(setOf("nl")).entries.size in 100_000..200_000)
            (System.nanoTime() - start) / 1_000_000
        }
        println("Choosing a language in 250,000 titles: $times ms")
        assertTrue("$times", times.min() < 3_000)
    }
}
