package it.mato.livebus

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import org.osmdroid.views.overlay.simplefastpoint.LabelledGeoPoint
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos

data class OfflinePlace(
    val name: String,
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val kind: String,
    val exactMatch: Boolean
) {
    override fun toString() = label
}

/** The packaged Torino extract; opening and searching belong on an IO thread. */
class OfflineCity private constructor(
    val mapFile: File,
    val mapCacheKey: String,
    private val database: SQLiteDatabase,
    private val walkGraphFile: File
) {
    private val walkGraph by lazy { WalkGraph.load(walkGraphFile) }

    /** The offline map shares the same places as search, but for the stops. Load on an IO thread. */
    internal val mapPlaces: List<LabelledGeoPoint> by lazy {
        database.rawQuery("""
            SELECT lat, lon, name
            FROM places WHERE kind IN ('place', 'feature', 'amenity')
            ORDER BY CASE kind WHEN 'place' THEN 0 WHEN 'feature' THEN 1 ELSE 2 END, id
        """.trimIndent(), null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val latitude = cursor.getDouble(0)
                    val longitude = cursor.getDouble(1)
                    val name = cursor.getString(2)
                    if (!isStopName(name, latitude, longitude)) add(LabelledGeoPoint(latitude, longitude, name))
                }
            }
        }
    }

    // Where each stop name is used, from "Fermata 3204 - CAMPO 47".
    private val stopNames: Map<String, List<Pair<Double, Double>>> by lazy {
        database.rawQuery("SELECT lat, lon, name FROM places WHERE kind = 'bus_stop'", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(2).substringAfter(" - ").lowercase(Locale.ROOT) to
                    (cursor.getDouble(0) to cursor.getDouble(1)))
            }
        }.groupBy({ it.first }, { it.second })
    }

    /**
     * OpenStreetMap has the stops too, each named after a street or square like any other place: on the map
     * "Bertola" four times over looks like four places called that.
     */
    private fun isStopName(name: String, latitude: Double, longitude: Double) =
        stopNames[name.lowercase(Locale.ROOT)].orEmpty().any { (stopLatitude, stopLongitude) ->
            abs(stopLatitude - latitude) < STOP_NAME_DEGREES && abs(stopLongitude - longitude) < STOP_NAME_DEGREES }

    fun walkingDistancesFrom(latitude: Double, longitude: Double,
                             maxMetres: Float = WalkGraph.MAX_ROUTE_METRES): WalkGraph.Distances =
        walkGraph.distancesFrom(latitude, longitude, maxMetres)

    fun shortWalkMetres(fromLatitude: Double, fromLongitude: Double,
                        toLatitude: Double, toLongitude: Double,
                        maxMetres: Float = WalkGraph.MAX_TRANSFER_METRES): Float? =
        walkGraph.shortWalkMetres(fromLatitude, fromLongitude, toLatitude, toLongitude, maxMetres)

    fun shortWalkRoute(fromLatitude: Double, fromLongitude: Double,
                       toLatitude: Double, toLongitude: Double,
                       maxMetres: Float = WalkGraph.MAX_TRANSFER_METRES): WalkGraph.Route? =
        walkGraph.shortWalkRoute(fromLatitude, fromLongitude, toLatitude, toLongitude, maxMetres)

    /** The house number or place closest to a point, if one is close enough to describe it; on an IO thread. */
    fun nearestAddress(latitude: Double, longitude: Double): String? {
        val lonScale = cos(Math.toRadians(latitude))
        val lat = NEAR_DEGREES
        val lon = NEAR_DEGREES / lonScale
        // An address first; a shop's name only where there is none.
        return database.rawQuery("""
            SELECT name, lat, lon, kind FROM places
            WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ? AND kind IN ('address', 'place', 'feature', 'amenity')
        """.trimIndent(), arrayOf(latitude - lat, latitude + lat, longitude - lon, longitude + lon)
            .map { "%.6f".format(Locale.ROOT, it) }.toTypedArray()).use { cursor ->
            var best: String? = null
            var bestRank = Double.MAX_VALUE
            while (cursor.moveToNext()) {
                val north = cursor.getDouble(1) - latitude
                val east = (cursor.getDouble(2) - longitude) * lonScale
                val rank = north * north + east * east +
                    when (cursor.getString(3)) { "address" -> 0.0; "amenity" -> 2.0; else -> 1.0 }
                if (rank < bestRank) {
                    bestRank = rank
                    best = cursor.getString(0)
                }
            }
            best
        }
    }

    /** Places matching [query]; among equally good matches the ones near the given point come first. */
    fun search(query: String, nearLatitude: Double? = null, nearLongitude: Double? = null): List<OfflinePlace> {
        val words = searchWords(query)
        val found = search(words, nearLatitude, nearLongitude)
        // "Str" is short for Strada, unless that finds nothing and the name simply starts so.
        val typed = typedWords(query)
        return if (found.isEmpty() && typed != words) search(typed, nearLatitude, nearLongitude) else found
    }

    private fun search(words: List<String>, nearLatitude: Double?, nearLongitude: Double?): List<OfflinePlace> {
        // One letter matches most of the table and would sort all of it on every keystroke.
        if (words.isEmpty() || words.singleOrNull()?.length == 1) return emptyList()
        val key = words.joinToString(" ")
        // Numeric tokens are exact: house 1 must not silently resolve to house 10.
        // Whitespace means AND in both SQLite FTS4 query syntax variants.
        val expression = words.joinToString(" ") { word ->
            if (word.any(Char::isDigit)) "\"$word\"" else "\"$word*\""
        }
        // Numeric literals built from Doubles, so there is nothing to inject.
        val distance = if (nearLatitude == null || nearLongitude == null) "0.0" else {
            val lonScale = cos(Math.toRadians(nearLatitude)).let { it * it }
            val lat = "%.6f".format(Locale.ROOT, nearLatitude)
            val lon = "%.6f".format(Locale.ROOT, nearLongitude)
            "((p.lat - $lat) * (p.lat - $lat) + (p.lon - $lon) * (p.lon - $lon) * %.4f)"
                .format(Locale.ROOT, lonScale)
        }
        val sql = """
            SELECT p.name, p.label, p.lat, p.lon, p.kind,
                   (p.name_key = ? OR p.address_key = ?) AS exact_match
            FROM search JOIN places p ON p.id = search.rowid
            WHERE search MATCH ?
            ORDER BY exact_match DESC,
                     CASE p.kind WHEN 'train_station' THEN 0
                                 WHEN 'feature' THEN 2 WHEN 'amenity' THEN 3 ELSE 1 END,
                     CASE WHEN p.name_key LIKE ? THEN 0 ELSE 1 END,
                     CASE p.kind WHEN 'place' THEN 0 WHEN 'address' THEN 1
                                 WHEN 'bus_stop' THEN 2 ELSE 3 END,
                     $distance,
                     length(p.name), length(p.label), p.id
            LIMIT $MOST_FOUND
        """.trimIndent()
        return database.rawQuery(sql, arrayOf(key, key, expression, "$key%"))
            .use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(OfflinePlace(cursor.getString(0), cursor.getString(1),
                            cursor.getDouble(2), cursor.getDouble(3), cursor.getString(4),
                            cursor.getInt(5) != 0))
                    }
                }
            }
    }

    companion object {
        // About 60 metres north to south: the signs of one stop on either side of its street.
        private const val STOP_NAME_DEGREES = 0.0006

        fun open(context: Context): OfflineCity {
            val manifest = JSONObject(context.assets.open("offline/manifest.json")
                .bufferedReader().use { it.readText() })
            // Bundled data can be restored from the APK, so don't include it in backups.
            val directory = File(context.noBackupFilesDir, "offline-torino").apply { mkdirs() }
            val files = manifest.getJSONObject("files")
            for (name in listOf("torino.map", "places.sqlite", "walk_graph.bin")) {
                val specification = files.getJSONObject(name)
                val expected = specification.getString("sha256")
                val target = File(directory, name)
                val marker = File(directory, "$name.sha256")
                if (target.length() == specification.getLong("bytes") &&
                    marker.exists() && marker.readText() == expected) continue
                val temporary = File(directory, "$name.tmp")
                val digest = MessageDigest.getInstance("SHA-256")
                try {
                    context.assets.open("offline/$name").use { input ->
                        temporary.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    val checksum = digest.digest().joinToString("") { "%02x".format(it) }
                    check(checksum == expected) { "Offline city data failed verification: $name" }
                    check(temporary.renameTo(target)) { "Cannot install offline city data: $name" }
                    marker.writeText(expected)
                } finally {
                    temporary.delete()
                }
            }
            val database = SQLiteDatabase.openDatabase(File(directory, "places.sqlite").path,
                null, SQLiteDatabase.OPEN_READONLY)
            return OfflineCity(File(directory, "torino.map"),
                "torino-" + files.getJSONObject("torino.map").getString("sha256").take(12),
                database, File(directory, "walk_graph.bin"))
        }

        // A big station is dozens of points of one name; the callers fold those, and need what comes after.
        private const val MOST_FOUND = 60
        // About 60 metres: further off, an address would name another street.
        private const val NEAR_DEGREES = 0.00054
        private val MARKS = Regex("\\p{M}+")
        private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")
        // How people abbreviate street types: "c.so", "p.za", "v.le", "str.".
        private val SPLIT_ABBREVIATIONS = mapOf(
            "c" to ("so" to "corso"), "p" to ("za" to "piazza"), "v" to ("le" to "viale"),
            "l" to ("go" to "largo")
        )
        private val SINGLE_ABBREVIATIONS = mapOf(
            "cso" to "corso", "pza" to "piazza", "pzza" to "piazza", "vle" to "viale",
            "lgo" to "largo", "str" to "strada", "strd" to "strada"
        )

        /** The words a search sees in [text]: accents and punctuation dropped, "c.so" spelled out. */
        internal fun searchWords(text: String): List<String> =
            expandAbbreviations(typedWords(text))

        private fun typedWords(text: String) = normalize(text).split(' ').filter { it.isNotEmpty() }

        private fun expandAbbreviations(words: List<String>): List<String> {
            val result = ArrayList<String>(words.size)
            var index = 0
            while (index < words.size) {
                val word = words[index]
                val split = SPLIT_ABBREVIATIONS[word]
                val next = words.getOrNull(index + 1)
                // "p za" is how "p.za" normalizes, but the prefix "so" alone is not "corso".
                if (split != null && next == split.first) {
                    result.add(split.second)
                    index += 2
                    continue
                }
                result.add(SINGLE_ABBREVIATIONS[word] ?: word)
                index++
            }
            return result
        }

        private fun normalize(value: String): String =
            Normalizer.normalize(value, Normalizer.Form.NFD)
                .replace(MARKS, "")
                .lowercase(Locale.ROOT)
                .replace(SEPARATORS, " ")
                .trim()
    }
}
