package it.mato.livebus

import android.location.Location

/** Every stop of the timetable, by place and by the number on its sign. Build it off the main thread. */
internal class StopDirectory(patterns: List<TransitPattern>) {
    val stops: List<TransitStop> = patterns.flatMap { it.stops }.distinctBy { it.id }

    private val lines: Map<String, List<String>> = HashMap<String, MutableSet<String>>().also { found ->
        patterns.forEach { pattern -> pattern.stops.forEach { found.getOrPut(it.id, ::LinkedHashSet).add(pattern.route) } }
    }.mapValues { BusFilter.sorted(it.value) }

    private val byCode = stops.filter { it.code.isNotBlank() }.associateBy { it.code }

    /** The lines that call at the stop, in reading order. */
    fun linesAt(stopId: String): List<String> = lines[stopId].orEmpty()

    /**
     * The stop a search result stands for: by its number, or for a metro station by where it is. A number the
     * timetable does not know is no stop of its own; the one beside it may go the other way.
     */
    fun find(place: OfflinePlace): TransitStop? {
        if (place.kind != BUS_STOP) return null
        numberIn(place.name)?.let { number -> return byCode[number] }
        val near = nearest(place.latitude, place.longitude, 12).filter { it.second < SAME_STOP_METRES }
        return (near.firstOrNull { METRO_LINE in linesAt(it.first.id) }.takeIf { METRO in place.name.uppercase() }
            ?: near.firstOrNull())?.first
    }

    /** The [limit] stops closest to a point, with how far each is in metres. */
    fun nearest(latitude: Double, longitude: Double, limit: Int): List<Pair<TransitStop, Float>> {
        val result = FloatArray(1)
        return stops.map { stop ->
            Location.distanceBetween(latitude, longitude, stop.latitude, stop.longitude, result)
            stop to result[0]
        }.sortedBy { it.second }.take(limit)
    }

    /** The stops at most [metres] from a point, closest first, with how far each is. */
    fun within(latitude: Double, longitude: Double, metres: Float): List<Pair<TransitStop, Float>> =
        nearest(latitude, longitude, stops.size).takeWhile { it.second <= metres }

    companion object {
        const val BUS_STOP = "bus_stop"
        private const val METRO = "METRO"
        private const val SAME_STOP_METRES = 60f
        private val NUMBERED = Regex("""^Fermata\s+(\S+)\s+-\s+""", RegexOption.IGNORE_CASE)

        /** The stop number in a bundled stop name, "Fermata 3204 - CAMPO 47". */
        fun numberIn(name: String): String? = NUMBERED.find(name)?.groupValues?.get(1)
    }
}
