package it.mato.livebus

import java.net.URLDecoder

/** What a piece of text shared from another app points to. */
internal sealed interface SharedTarget {
    data class Point(val latitude: Double, val longitude: Double, val name: String?) : SharedTarget
    /** A line, under each name the text may mean ("16 CD", then "16"); [otherwise] is for when GTT runs none of them. */
    data class Line(val routes: List<String>, val otherwise: Search? = null) : SharedTarget
    /** Places to look for, the most telling first: the city data may know a street but not a new café. */
    data class Search(val queries: List<String>, val link: String? = null) : SharedTarget
    /** A shortened link and nothing else to go by; [Search.link] is one that came with a name or an address. */
    data class ShortLink(val link: String) : SharedTarget
}

/**
 * Reads what map apps and people share: a link with coordinates in it, a line number, or a name and an
 * address. A shortened link says nothing by itself; it is handed back for [ShortLinks] to look up if the
 * rider agrees, as that tells its maker about it.
 */
internal object SharedText {
    private const val NUMBER = """(-?\d{1,3}\.\d{3,})"""
    private val LINK = Regex("""\b(?:https?|geo):\S+""", RegexOption.IGNORE_CASE)
    // The pin itself ("!3d…!4d…") before the middle of the map ("@…"), which can be streets away.
    private val IN_LINK = listOf(
        Regex("!3d$NUMBER!4d$NUMBER"),
        Regex("""[?&](?:q|query|destination|daddr|ll|sll|center)=(?:loc:)?$NUMBER,\s*$NUMBER"""),
        Regex("""[?&]mlat=$NUMBER&mlon=$NUMBER"""),
        Regex("""/maps/search/$NUMBER,\s*$NUMBER"""),
        Regex("@$NUMBER,$NUMBER"),
        Regex("""#map=\d+/$NUMBER/$NUMBER""")
    )
    private val QUERY = Regex("""[?&](?:q|query|destination|daddr)=([^&#]+)""")
    // The name in ".../maps/place/Mole+Antonelliana/@45.069,7.693"; a dropped pin has its coordinates there.
    private val PLACE = Regex("""/maps/(?:place|search)/([^/@?]+)""")
    // Google's cookie question, with the page that was asked for inside.
    private val CONSENT = Regex("""^https://consent\.google\.[a-z.]+/.*?[?&]continue=([^&#]+)""", RegexOption.IGNORE_CASE)
    private const val DEGREES = '°'
    private val BARE = Regex("""(?<![\d.])$NUMBER\s*[,;]\s*$NUMBER(?![\d.])""")
    // What follows is looked at but not used up: in "linea bus 60" both words announce the number.
    private val LINE = Regex("""\b(bus|tram|linea|line|route|metro)\s*(?:#|n[.°])?\s*(?=(\S+)(?:\s+(\S+))?)""", RegexOption.IGNORE_CASE)
    private const val LONGEST_LINE_NAME = 7
    // What an address carries that the city data leaves out: post code, town, province, country.
    private val POST_CODE = Regex("""\b\d{5}\b""")
    private val PROVINCE = Regex("""\s*\bTO$|\s*\(TO\)$""")
    private val TOWN = Regex("torino|turin|italia|italy|piemonte|piedmont", RegexOption.IGNORE_CASE)
    private val TOWN_AFTER_NUMBER = Regex("""(?<=\d)\s+(?:torino|turin)$""", RegexOption.IGNORE_CASE)
    // Longer than this, what stands beside coordinates is a message and no name.
    private const val MAX_NAME = 40
    private const val MAX_QUERY = 80

    fun parse(text: String): SharedTarget? {
        val links = LINK.findAll(text).map { unwrap(tidy(it.value)) }.toList()
        val plain = text.replace(LINK, " ")
        val lines = plain.replace(BARE, " ").lines().map { it.trim(' ', '\t', ':', '-', '·', ',', '(', ')') }
            .filter { line -> line.any(Char::isLetter) }
        val place = links.firstNotNullOfOrNull { PLACE.find(it) }?.let { decode(it.groupValues[1]) }
            ?.takeIf { it.any(Char::isLetter) && DEGREES !in it }
        val name = (lines.firstOrNull() ?: place)?.take(MAX_QUERY)
        for (link in links) {
            (GeoUri.parse(link) as? GeoTarget.Point)?.let {
                return SharedTarget.Point(it.latitude, it.longitude, it.label ?: name)
            }
            val decoded = decode(link)
            IN_LINK.firstNotNullOfOrNull { it.find(decoded) }?.let { match -> point(match, name)?.let { return it } }
        }
        BARE.find(plain)?.let { match -> point(match, name?.takeIf { it.length <= MAX_NAME })?.let { return it } }
        val asked = links.mapNotNull { link -> QUERY.find(link)?.groupValues?.get(1)?.let(::decode) } + listOfNotNull(place)
        // A line with a post code, or at least a number, is the address; the name above it may be known to nobody here.
        val queries = (asked + lines.sortedByDescending { line ->
            if (POST_CODE.containsMatchIn(line)) 2 else if (line.any(Char::isDigit)) 1 else 0
        })
            .map(::clean).filter { it.length >= 3 }.distinct().take(4)
        val short = ShortLinks.find(text)
        val search = queries.takeIf { it.isNotEmpty() }?.let { SharedTarget.Search(it, short) }
        // What comes with a map link or an address is a place, whatever it is called.
        if (asked.isEmpty() && short == null && !POST_CODE.containsMatchIn(plain)) {
            lineNames(plain).takeIf { it.isNotEmpty() }?.let { return SharedTarget.Line(it, search) }
        }
        return search ?: short?.let { SharedTarget.ShortLink(it) }
    }

    /** The first of the names in [target] that is one of the [known] lines, spelled as it is there. */
    fun lineIn(target: SharedTarget.Line, known: List<String>): String? {
        fun key(name: String) = name.filterNot(Char::isWhitespace).lowercase()
        return target.routes.firstNotNullOfOrNull { route -> known.firstOrNull { key(it) == key(route) } }
    }

    private fun lineNames(text: String): List<String> {
        val announced = LINE.findAll(text).flatMap { match ->
            val (word, first, second) = match.destructured
            // "Route 66 Cafe" is a name, where "route 66 to the centre" is not.
            if (word.equals("route", ignoreCase = true) && second.firstOrNull()?.isUpperCase() == true) emptyList()
            else listOf("${bare(first)} ${bare(second)}", bare(first))
        }.toList()
        val alone = text.trim().takeIf { it.length <= LONGEST_LINE_NAME }
        return (announced + listOfNotNull(alone)).map { it.trim() }.filter { it.any(Char::isDigit) }.distinct()
    }

    // The "+" and "/" of 13+ and 59/ belong to the name.
    private fun bare(word: String) = word.trim(',', '.', ';', ':', '!', '?', '(', ')', '"')

    /** A link without the punctuation of the sentence it stands in; a bracket opened inside it is its own. */
    internal fun tidy(link: String): String {
        val end = link.trimEnd('.', ',', ';', '!', '>', '"', '\'')
        return if (end.endsWith(')') && '(' !in end) tidy(end.dropLast(1)) else end
    }

    private fun unwrap(link: String) = CONSENT.find(link)?.let {
        decode(it.groupValues[1].replace("%2B", "%252B", ignoreCase = true))
    } ?: link

    private fun decode(text: String) = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)

    /** An address as the city data writes it. Only what stands apart is taken off: "Via Torino" is a street. */
    private fun clean(line: String) = line.split(',').map { part ->
        val code = POST_CODE.find(part)
        val town = if (code == null) part else part.removeRange(0, code.range.last + 1)
        val rest = town.trim().replace(PROVINCE, "").takeUnless(TOWN::matches).orEmpty()
        listOfNotNull(code?.let { part.substring(0, it.range.first).trim() }, rest).filter { it.isNotEmpty() }.joinToString(" ")
    }.filter { it.isNotEmpty() }.joinToString(" ").replace(Regex("\\s+"), " ").trim(' ', '-', '·')
        .replace(TOWN_AFTER_NUMBER, "").take(MAX_QUERY)

    private fun point(match: MatchResult, name: String?): SharedTarget.Point? {
        val latitude = match.groupValues[1].toDouble()
        val longitude = match.groupValues[2].toDouble()
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        return SharedTarget.Point(latitude, longitude, name)
    }
}
