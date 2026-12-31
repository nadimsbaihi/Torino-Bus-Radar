package it.mato.livebus

import android.content.Context
import android.location.Location
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Reads a transit index JSON; throws when the text is not a usable index in this layout. */
internal fun parseTransitIndex(context: Context, json: String): TransitIndex {
    val root = JSONObject(json)
    require(root.optInt("version") == TransitIndex.SCHEMA) { "Unsupported transit index version" }
    val array = root.getJSONArray("patterns")
    val encodedShapes = root.optJSONObject("shapes")
    // Patterns often share a shape; decode each one once.
    val shapes = HashMap<String, RouteShape?>()
    val patterns = (0 until array.length()).map { index ->
        val item = array.getJSONObject(index)
        val stopsArray = item.getJSONArray("stops")
        TransitPattern(
            id = item.getString("id"),
            routeId = item.getString("routeId"),
            route = item.getString("route"),
            headsign = item.getString("headsign"),
            directionId = item.getString("directionId"),
            tripIds = item.optJSONArray("tripIds")?.let { tripIds ->
                (0 until tripIds.length()).mapTo(mutableSetOf()) {
                    tripIds.getString(it)
                }
            } ?: emptySet(),
            stops = (0 until stopsArray.length()).map { stopIndex ->
                val stop = stopsArray.getJSONObject(stopIndex)
                TransitStop(
                    id = stop.getString("id"),
                    name = stop.getString("name"),
                    latitude = stop.getDouble("lat"),
                    longitude = stop.getDouble("lon"),
                    code = stop.optString("code")
                )
            },
            shape = item.optString("shape").takeIf { it.isNotEmpty() }?.let { id ->
                shapes.getOrPut(id) { encodedShapes?.optString(id)?.let(RouteShape::decode) }
            },
            next = item.optJSONObject("next")?.let { next ->
                PatternSuccessor(
                    patternId = next.getString("id"),
                    waitSeconds = next.getInt("wait"),
                    tripIds = next.optJSONArray("trips")?.let { trips ->
                        (0 until trips.length()).mapTo(HashSet()) { trips.getString(it) }
                    } ?: emptySet()
                )
            },
            lastTripIds = item.optJSONArray("last")?.let { last ->
                (0 until last.length()).mapTo(HashSet()) { last.getString(it) }
            } ?: emptySet(),
            serviceIds = item.optJSONArray("services")?.let { services ->
                (0 until services.length()).mapTo(HashSet()) { services.getString(it) }
            } ?: emptySet()
        )
    }
    val services = root.optJSONObject("services")
    val serviceDates = services?.keys()?.asSequence()?.associateWith { service ->
        val dates = services.getJSONArray(service)
        (0 until dates.length()).mapTo(HashSet()) { dates.getString(it) }
    }.orEmpty()
    require(patterns.isNotEmpty()) { "Transit index has no patterns" }
    val trams = root.optJSONArray("trams")?.let { array ->
        (0 until array.length()).mapTo(HashSet()) { array.getString(it) }
    }.orEmpty()
    return TransitIndex.create(patterns, trams, BusSpeedStore.shared(context),
        TerminusWaitStore.shared(context), serviceDates)
}

internal fun cleanTransitStopName(value: String) =
    readableTransitCase(value.replace(STOP_NUMBER_PREFIX, "").trim())

private val STOP_NUMBER_PREFIX = Regex("""^Fermata\s+\d+\s*-\s*""", RegexOption.IGNORE_CASE)
private val NAME_PARTICLES = setOf("a", "al", "alla", "da", "dal", "dalla", "de", "dei", "degli",
    "del", "della", "delle", "di", "e", "in", "per", "sul", "sulla")
private val ROMAN_NUMERAL = Regex("^[IVXLC]+$")
// Three letters at least: two-letter ones are words too ("Il", "Vi").
private val WORDLIKE_ROMAN_NUMERAL = Regex("^[IVXLC][ivxlc]{2,}$")
private val HAS_VOWEL = Regex("[AEIOUÀÈÉÌÒÙ]")
private val WORD_START = Regex("""(^|['’\-/(])(\p{L})""")

/**
 * GTT writes most stop names in capitals ("CHIESA DELLA SALUTE"); they read better as
 * "Chiesa della Salute". Names already in mixed case are left alone, as are roman numerals
 * ("XX Settembre") and words without vowels, which are abbreviations ("FS"). A mixed-case
 * name can still carry a numeral cased like a word ("Metro Xviii Dicembre"); that one is fixed.
 */
internal fun readableTransitCase(name: String): String {
    if (name.any { it.isLowerCase() }) {
        return name.split(" ").joinToString(" ") { word ->
            if (WORDLIKE_ROMAN_NUMERAL.matches(word)) word.uppercase() else word
        }
    }
    return name.split(" ").mapIndexed { index, word ->
        when {
            word.isEmpty() -> word
            ROMAN_NUMERAL.matches(word) || !HAS_VOWEL.containsMatchIn(word) -> word
            index > 0 && word.lowercase() in NAME_PARTICLES -> word.lowercase()
            else -> WORD_START.replace(word.lowercase()) { it.value.uppercase() }
        }
    }.joinToString(" ")
}

private const val METRES_PER_DEGREE = 111_195.0

internal fun stopDistance(lat: Double, lon: Double, stop: TransitStop): Float {
    val result = FloatArray(1)
    Location.distanceBetween(lat, lon, stop.latitude, stop.longitude, result)
    return result[0]
}

internal fun distanceBetweenStops(first: TransitStop, second: TransitStop): Float =
    stopDistance(first.latitude, first.longitude, second)

internal fun bearingBetween(from: TransitStop, to: TransitStop): Double {
    val lat1 = Math.toRadians(from.latitude)
    val lat2 = Math.toRadians(to.latitude)
    val deltaLon = Math.toRadians(to.longitude - from.longitude)
    return (Math.toDegrees(atan2(
        sin(deltaLon) * cos(lat2),
        cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(deltaLon)
    )) + 360) % 360
}

internal fun angleDifference(first: Double, second: Double): Double {
    val difference = abs(first - second) % 360
    return if (difference > 180) 360 - difference else difference
}

/** Metres from a point to a stop-to-stop segment; flat-earth maths is exact enough at city scale. */
internal fun distanceToSegment(
    latitude: Double,
    longitude: Double,
    from: TransitStop,
    to: TransitStop
): Double {
    val scale = cos(Math.toRadians(latitude))
    val px = longitude * scale
    val py = latitude
    val ax = from.longitude * scale
    val ay = from.latitude
    val dx = to.longitude * scale - ax
    val dy = to.latitude - ay
    val lengthSquared = dx * dx + dy * dy
    val t = if (lengthSquared == 0.0) 0.0 else
        (((px - ax) * dx + (py - ay) * dy) / lengthSquared).coerceIn(0.0, 1.0)
    return hypot(px - (ax + t * dx), py - (ay + t * dy)) * METRES_PER_DEGREE
}
