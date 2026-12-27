package it.mato.livebus

import android.location.Location
import kotlin.math.floor

/** Every stop of the timetable, by place and by the number on its sign. Build it off the main thread. */
internal class StopDirectory(patterns: List<TransitPattern>) {
    val stops: List<TransitStop> = patterns.flatMap { it.stops }.distinctBy { it.id }

    private val lines: Map<String, List<String>> = HashMap<String, MutableSet<String>>().also { found ->
        patterns.forEach { pattern -> pattern.stops.forEach { found.getOrPut(it.id, ::LinkedHashSet).add(pattern.route) } }
    }.mapValues { BusFilter.sorted(it.value) }

    private val byId = stops.associateBy { it.id }
    private val byCode = stops.filter { it.code.isNotBlank() }.associateBy { it.code }
    private val cells = stops.groupBy { cell(row(it.latitude), column(it.longitude)) }

    fun byId(id: String): TransitStop? = byId[id]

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

    /** The stops within a box on the map: a pan asks for them on every frame. */
    inline fun forEachIn(south: Double, west: Double, north: Double, east: Double, action: (TransitStop) -> Unit) {
        for (row in row(south)..row(north)) for (column in column(west)..column(east)) {
            for (stop in inCell(row, column)) {
                if (stop.latitude in south..north && stop.longitude in west..east) action(stop)
            }
        }
    }

    fun inCell(row: Int, column: Int): List<TransitStop> = cells[cell(row, column)].orEmpty()

    companion object {
        const val BUS_STOP = "bus_stop"
        private const val METRO = "METRO"
        private const val SAME_STOP_METRES = 60f
        private const val CELL_DEGREES = 0.005
        private val NUMBERED = Regex("""^Fermata\s+(\S+)\s+-\s+""", RegexOption.IGNORE_CASE)

        /** The stop number in a bundled stop name, "Fermata 3204 - CAMPO 47". */
        fun numberIn(name: String): String? = NUMBERED.find(name)?.groupValues?.get(1)

        fun row(latitude: Double) = floor(latitude / CELL_DEGREES).toInt()
        fun column(longitude: Double) = floor(longitude / CELL_DEGREES).toInt()
        private fun cell(row: Int, column: Int) = (row.toLong() shl 32) or (column.toLong() and 0xffffffffL)
    }
}
