package app.iptvcast

import java.text.Normalizer
import java.util.Locale

/**
 * Reads in which languages a group or title is, from how providers mark them: "FR | Action", "[EN] Movies", "4K-DE", "Turkish series".
 * There is no such field in Xtream. A mark can stand for several languages, such as BE, and then each of them counts.
 * What is not surely a mark counts as none, because content without a mark is never hidden.
 */
object LanguageMarks {
    /** By language: the codes (up to three letters, or a digit) and names for it and for the countries that speak it. */
    private val marks = mapOf(
        "nl" to "NL NLD NED DUT BE BEL VL VLA DUTCH NEDERLANDS NEDERLANDSE NETHERLANDS NEDERLAND HOLLAND BELGIUM BELGIE BELGIQUE FLEMISH VLAAMS VLAAMSE VLAANDEREN",
        "en" to "EN ENG UK GB GBR US USA IE IRL CA CAN AU AUS NZ ZA ENGLISH BRITISH BRITAIN KINGDOM STATES IRELAND IRISH CANADA CANADIAN AUSTRALIA AUSTRALIAN ZEALAND SCOTLAND",
        "fr" to "FR FRA FRE BE BEL CH SUI CA CAN QC LU LUX TN DZ FRENCH FRANCE FRANCAIS FRANCAISE BELGIUM BELGIE BELGIQUE SWITZERLAND SUISSE CANADA CANADIAN QUEBEC MAGHREB",
        "de" to "DE DEU GER GE AT AUT CH SUI LU LUX GERMAN GERMANY DEUTSCH DEUTSCHE DEUTSCHLAND AUSTRIA OSTERREICH SWITZERLAND SCHWEIZ",
        "it" to "IT ITA CH ITALIAN ITALY ITALIA ITALIANO ITALIANI SWITZERLAND",
        "es" to "ES ESP SPA SP LAT ARG MX MEX SPANISH SPAIN ESPANA ESPANOL ESPANOLA LATIN LATINO LATAM LATINOS MEXICO ARGENTINA COLOMBIA CHILE PERU CATALAN",
        "ca" to "CATALAN CATALUNYA",
        "pt" to "PT PRT POR BR BRA PORTUGUESE PORTUGAL PORTUGUES BRAZIL BRASIL BRAZILIAN",
        "tr" to "TR TUR TURKISH TURKEY TURKIYE TURK TURKCE",
        "ar" to "AR ARA ARB KSA UAE EGY TN DZ ARABIC ARAB ARABIA SAUDI ARABE EGYPT LEBANON IRAQ SYRIA MOROCCO MAROC TUNISIA ALGERIA MAGHREB EMIRATES QATAR KUWAIT JORDAN العربية عربي",
        "ku" to "KU KUR KURD KURDISH KURDISTAN",
        "fa" to "FA IR IRN FARSI PERSIAN IRAN IRANIAN AFGHAN AFGHANISTAN",
        "he" to "IL ISR HEB HEBREW ISRAEL",
        "pl" to "PL POL POLISH POLAND POLSKA POLSKI POLSKIE",
        "cs" to "CZ CZE CZECH CZECHIA",
        "sk" to "SK SVK SLOVAK SLOVAKIA",
        "hu" to "HU HUN HUNGARIAN HUNGARY MAGYAR",
        "ro" to "RO ROU ROMANIAN ROMANIA MOLDOVA",
        "bg" to "BG BUL BGR BULGARIAN BULGARIA",
        "el" to "GR GRE GRC GREEK GREECE CYPRUS ΕΛΛΗΝΙΚΑ",
        "sq" to "AL ALB XK ALBANIAN ALBANIA SHQIP KOSOVO",
        "sr" to "RS SRB YU EXYU BALKAN SERBIAN SERBIA SRBIJA YUGOSLAVIA MONTENEGRO",
        "hr" to "HR HRV CRO YU EXYU BALKAN CROATIAN CROATIA HRVATSKA YUGOSLAVIA",
        "bs" to "BA BIH YU EXYU BALKAN BOSNIAN BOSNIA BOSNA YUGOSLAVIA",
        "sl" to "SI SLO SVN YU EXYU BALKAN SLOVENIAN SLOVENIA SLOVENIJA YUGOSLAVIA",
        "mk" to "MK MKD YU EXYU BALKAN MACEDONIAN MACEDONIA YUGOSLAVIA",
        "ru" to "RU RUS KZ KAZ BY RUSSIAN RUSSIA KAZAKHSTAN BELARUS РОССИЯ РУССКИЕ РУССКИИ",
        "uk" to "UA UKR UKRAINIAN UKRAINE УКРАІНА",
        "sv" to "SE SWE SV NORDIC SCANDINAVIA SCANDINAVIAN SWEDISH SWEDEN SVERIGE SVENSK SVENSKA",
        "no" to "NO NOR NORDIC SCANDINAVIA SCANDINAVIAN NORWEGIAN NORWAY NORGE NORSK",
        "da" to "DK DNK DAN NORDIC SCANDINAVIA SCANDINAVIAN DANISH DENMARK DANMARK DANSK",
        "fi" to "FI FIN NORDIC FINNISH FINLAND SUOMI",
        "is" to "ISL ICELAND ICELANDIC",
        "et" to "EE EST BALTIC ESTONIAN ESTONIA",
        "lv" to "LV LVA BALTIC LATVIAN LATVIA",
        "lt" to "LT LTU BALTIC LITHUANIAN LITHUANIA",
        "hi" to "IN IND HIN HINDI INDIA INDIAN BOLLYWOOD",
        "ta" to "IN IND TAM INDIA INDIAN TAMIL",
        "te" to "IN IND TEL INDIA INDIAN TELUGU",
        "ml" to "IN IND INDIA INDIAN MALAYALAM",
        "pa" to "IN IND INDIA INDIAN PUNJABI",
        "ur" to "PK PAK URD URDU PAKISTAN PAKISTANI",
        "bn" to "BENGALI BANGLA BANGLADESH",
        "zh" to "CN CHN HK TW CHINESE CHINA TAIWAN MANDARIN CANTONESE",
        "ja" to "JP JPN JAP JAPANESE JAPAN",
        "ko" to "KR KOR KOREAN KOREA",
        "vi" to "VN VIE VIETNAMESE VIETNAM",
        "th" to "TH THA THAI THAILAND",
        "fil" to "PH PHL FILIPINO PHILIPPINES TAGALOG PINOY",
        "id" to "ID IDN INDONESIAN INDONESIA",
        "ms" to "MY MYS MALAY MALAYSIA MALAYSIAN",
        "hy" to "AM ARM ARMENIAN ARMENIA",
        "ka" to "GE GEORGIAN GEORGIA",
        "az" to "AZ AZE AZERBAIJAN AZERBAIJANI AZERI",
        "so" to "SOM SOMALI SOMALIA",
        "af" to "ZA AFRIKAANS",
    )

    private val languagesOf: Map<String, Set<String>> = HashMap<String, MutableSet<String>>().apply {
        marks.forEach { (language, all) -> all.split(' ').forEach { getOrPut(it) { LinkedHashSet() } += language } }
    }

    /** Codes that are also words, as in "NO ADS" or "KINDEREN EN FAMILIE". Without a separator they only count in front, before one of [plainKinds]. */
    private val words = "EN IL AU AUS BY IR EST HUN TAM AZ EGY IT NO BE DE AL AT SE ES SI CAN NOR POR FIN ARM SPA SOM DAN PAK LAT TEL PH FA IN MY ID AM".split(' ').toSet()

    /** Even then it can be something else, as in "MY MOVIES" or "BE SPORTS". */
    private val sentences = setOf("IN", "MY", "ID", "AM", "FA", "BE", "BY")

    /** English and not a sentence with a word in front, unlike "AL CINEMA", "EN HD" and "DE FILMS" in the languages that have those words. */
    private val plainKinds = setOf("MOVIES", "CHANNELS", "SPORTS", "KIDS", "NEWS", "SHOWS", "VOD", "DOCUMENTARIES", "ENTERTAINMENT")

    /** Codes that also start the name of a film, as in "IT - Chapter Two" or "US: ...". */
    private val filmWords = words - setOf("EN", "AU", "AUS", "DE", "ES", "SE", "AT", "SI") + "US"

    /** What a group can be called next to its language. Says nothing about a language itself. */
    private val kinds = (
        "MOVIE MOVIES FILM FILMS FILME FILMER CINE CINEMA PELICULAS SERIE SERIES SERIEN SERIALS SHOW SHOWS TV LIVE CHANNEL CHANNELS KANALEN VOD " +
            "NEWS NIEUWS SPORT SPORTS KIDS KINDER KINDEREN MUSIC MUZIEK RADIO DOCUMENTARY DOCUMENTARIES DOCU ENTERTAINMENT GENERAL " +
            "ACTION ACTIE COMEDY KOMEDIE DRAMA HORROR THRILLER ROMANCE ANIMATION ANIME FAMILY FAMILIE WESTERN CLASSIC CLASSICS " +
            "SUBS SUB SUBTITLED SUBTITLES DUB DUBBED AUDIO MULTI LANGUAGE UNITED SOUTH " +
            "VIP PREMIUM PLUS NEW LATEST SD HD FHD UHD HDR HEVC H264 H265 RAW 4K 8K 3D 720P 1080P 2160P"
        ).split(' ').toSet()

    private val contests = setOf("OPEN", "MASTERS", "CUP", "LEAGUE")
    private val yugoslavia = Regex("""(?i)\bEX[ -]?YU\b""")
    private val flag = Regex("""([\x{1F1E6}-\x{1F1FF}])([\x{1F1E6}-\x{1F1FF}])""")
    /** Countries with a code that providers use for something else, such as AR for Arabic, or not at all. */
    private val flagCodes = mapOf("AR" to "ARG", "SA" to "KSA", "EG" to "EGY", "MA" to "MOROCCO", "AE" to "UAE", "IS" to "ISL")
    private val accents = Regex("""\p{M}+""")
    private val separator = Regex("""\s[-–—]+\s|[^\p{L}\d\s.'’-]+|ǀ+""")
    private val token = Regex("""[\p{L}\d'’]+""")
    /** A bar that looks like |. Providers use all kinds, and one of them even counts as a letter. */
    const val BARS = "|┃│¦ǀ∣❘❙❚｜︱⎮⏐▏▎▍▌▐▕█‖║╎╏┆┇┊┋"
    private val title = Regex("""^(?:[^\p{L}\d]|ǀ)*([A-Z\d]{2,4})(?:[-/ ]([A-Z\d]{2,4}))?[\s\p{Z}\p{Cf}]*([$BARS\])]|:|[-–]\s)""")
    private val subtitles = Regex("""(?i)\b(subs?|subbed|subtitle[sd]?|ondertiteld?|ondertiteling|vost(fr)?|untertitel|subtitulad[oa]s?|legendad[oa]s?|sottotitol\w*|altyaz[iı]l?[iı]?|napisy)\b""")

    /** The languages that the name of a group says. Empty if it says none. */
    fun ofGroup(name: String): Set<String> {
        val found = LinkedHashSet<String>()
        // A flag becomes the code of its country.
        val flags = flag.replace(name) { " | ${country(it.groupValues[1], it.groupValues[2])} | " }
        val plain = plain(flags).replace(yugoslavia, "EXYU")
        val parts = plain.split(separator).filter { it.isNotBlank() }
        var first = true
        for (part in parts) {
            val tokens = token.findAll(part).toList()
            val significant = tokens.filter { it.value.uppercase(Locale.ROOT) !in kinds }
            if (significant.isEmpty()) continue
            found += read(part, tokens, first, anyCase = first && parts.size > 1 && significant.size == 1)
            first = false
        }
        return found
    }

    /** Letters such as ᴴᴰ become normal ones, and accents go. */
    private fun plain(name: String) = Normalizer.normalize(name, Normalizer.Form.NFKD).replace(accents, "")

    /** Every half of a flag is a letter of its own. */
    private fun country(vararg halves: String): String = halves.joinToString("") { "${'A' + (it.codePointAt(0) - 0x1F1E6)}" }.let { flagCodes[it] ?: it }

    /** Reads marks until something else comes. Only the [first] part of a name can go on after its mark, as in "FR Top 100". */
    private fun read(part: String, tokens: List<MatchResult>, first: Boolean, anyCase: Boolean): Set<String> {
        val codes = LinkedHashSet<String>()
        val names = LinkedHashSet<String>()
        for ((index, match) in tokens.withIndex()) {
            val text = match.value.uppercase(Locale.ROOT)
            if (text in kinds) continue
            val languages = languagesOf[text]
            val isCode = text.length <= 3 && text[0] < '\u0080'
            val next = tokens.getOrNull(index + 1)?.value?.uppercase(Locale.ROOT)
            val fits = languages != null && next !in contests && when {
                !isCode -> true
                match.value != text && !anyCase -> false
                next == null || text !in words -> true
                // After something else it is part of a sentence, unless that was a mark too, as in "NL DE MOVIES".
                index > 0 && codes.isEmpty() -> false
                part[match.range.last + 1] == '-' -> next in kinds
                else -> next in plainKinds && text !in sentences
            }
            // Something else, so a name such as French in "French Open" was no mark. A code in front still is one.
            if (!fits) return if (first) codes else emptySet()
            if (isCode) codes += languages.orEmpty() else names += languages.orEmpty()
        }
        return codes + names
    }

    /** The same for a movie, series or channel. Only takes codes in front of a separator, because a title can be any text. */
    fun ofTitle(name: String): Set<String> {
        // Nearly all names stop here, and there can be hundreds of thousands.
        if ((0 until minOf(name.length, MOST_LETTERS)).none { name[it] in SEPARATORS }) return emptySet()
        val match = title.find(name) ?: return emptySet()
        val (one, two, separator) = match.destructured
        val certain = separator[0] in BARS || separator[0] in "])"
        val codes = listOf(one, two).filter { it.isNotEmpty() && it !in kinds }
        if (codes.any { it !in languagesOf || !certain && it in filmWords }) return emptySet()
        return codes.flatMapTo(LinkedHashSet()) { languagesOf.getValue(it) }
    }

    /** Whether a group is about subtitles, as in "NL SUBS". Its titles are often marked with what is spoken. */
    fun isSubtitled(group: String) = subtitles.containsMatchIn(plain(group))

    /** For the user, such as "Dutch". */
    fun nameOf(language: String): String = Locale.forLanguageTag(language).getDisplayLanguage(Locale.ENGLISH)

    private const val SEPARATORS = "$BARS]):-–"
    private const val MOST_LETTERS = 16
}

/** Which languages the titles of a list are in. The mark of the title counts, and that of the group if the title has none: a provider can put anything in a group. */
class ListLanguages(categories: List<Category>) {
    private val groups by lazy { categories.associate { it.id to LanguageMarks.ofGroup(it.name) } }

    private val subtitled by lazy { categories.filter { LanguageMarks.isSubtitled(it.name) }.mapTo(HashSet()) { it.id } }

    fun of(entry: Entry): Set<String> {
        val title = LanguageMarks.ofTitle(entry.name)
        val group = groups[entry.categoryId].orEmpty()
        return if (title.isEmpty()) group else if (entry.categoryId in subtitled) title + group else title
    }

    /** Whether someone who wants [chosen] gets to see it. Without a choice that is everything. */
    fun shows(entry: Entry, chosen: Set<String>): Boolean = chosen.isEmpty() || of(entry).let { own -> own.isEmpty() || own.any(chosen::contains) }
}

/** This list without what is marked as another language. Slow for a large list, so call it off the main thread. */
fun Catalog.only(chosen: Set<String>): Catalog {
    if (chosen.isEmpty()) return this
    val languages = ListLanguages(categories)
    val shown = entries.filter { languages.shows(it, chosen) }
    if (shown.size == entries.size) return this
    val filled = shown.mapTo(HashSet()) { it.categoryId }
    return Catalog(categories.filter { it.id in filled }, shown).apply { byCategory; newest }
}
