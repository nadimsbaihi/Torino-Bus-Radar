package it.mato.livebus

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * When GTT's buses and trams are due, for journeys planned ahead, when no live position says anything
 * yet. It names the patterns of [TransitIndex], and is several times the work to read for something most
 * runs of the app never need, so it is a file of its own, read when first asked for.
 */
class BusTimetable private constructor(
    // The days each service runs, as yyyyMMdd.
    private val services: List<Set<String>>,
    private val profiles: Map<String, List<Profile>>
) {
    /** Runs that take the same time from stop to stop: [offsets] from the first one, and when they set off, by service. */
    private class Profile(val offsets: IntArray, val departures: Map<Int, IntArray>)

    /** Whether any bus is known to run on [date]. */
    fun covers(date: LocalDate) = date.format(DATE).let { day -> services.any { day in it } }

    /** Whether the buses of [at] are known; those of the small hours belong to the day before. */
    fun covers(at: LocalDateTime) = covers(at.toLocalDate()) ||
        at.hour < NIGHT_ENDS_HOUR && covers(at.toLocalDate().minusDays(1))

    /** The last day any bus is known to run. */
    val lastDate: LocalDate by lazy {
        services.flatten().maxOrNull()?.let { LocalDate.parse(it, DATE) } ?: LocalDate.MIN
    }

    /**
     * The runs of [patterns] on the road at some time in the [withinSeconds] after [from], as the planner
     * takes live buses: each with the seconds from [from] to every stop it has still to reach.
     */
    fun runs(patterns: List<TransitPattern>, from: LocalDateTime, withinSeconds: Int): List<TrackedVehicle> {
        val fromEpoch = TrainIndex.epochSeconds(from)
        val nowSeconds = System.currentTimeMillis() / 1000
        val found = ArrayList<TrackedVehicle>()
        // A run after midnight belongs to the day before; one early tomorrow can fall in the window too.
        for (dayOffset in -1..1) {
            val serviceDate = from.toLocalDate().plusDays(dayOffset.toLong())
            val day = serviceDate.format(DATE)
            val active = services.indices.filterTo(HashSet()) { day in services[it] }
            if (active.isEmpty()) continue
            val since = (fromEpoch - TrainIndex.serviceDayOriginEpochSeconds(serviceDate)).toInt()
            for (pattern in patterns) for (profile in profiles[pattern.id].orEmpty()) {
                // An index from another day may know the pattern with other stops: no time is better than a wrong one.
                if (profile.offsets.size != pattern.stops.size) continue
                for ((service, departures) in profile.departures) {
                    if (service !in active) continue
                    for (departure in departures) {
                        val start = departure - since
                        if (start > withinSeconds || start + profile.offsets.last() < 0) continue
                        val arrivals = FloatArray(profile.offsets.size) { (start + profile.offsets[it]).toFloat() }
                        val first = pattern.stops.first()
                        found.add(TrackedVehicle(
                            LiveVehicle("$RUN_ID${found.size}", pattern.routeId, pattern.tripIds.firstOrNull(),
                                first.latitude, first.longitude, null, nowSeconds),
                            pattern, arrivals.indexOfFirst { it >= 0f } - 1, arrivals, scheduled = true))
                    }
                }
            }
        }
        return found
    }

    companion object {
        const val ASSET = "bus_times.json"
        const val SCHEMA = 1
        // What stands in for the bus of a run; it only tells the runs of one search apart, so it means
        // nothing to a feed, nor to the next search.
        private const val RUN_ID = "timetable-"
        private const val NIGHT_ENDS_HOUR = 4
        private const val SECONDS_PER_DAY = 86_400
        private val DATE = DateTimeFormatter.BASIC_ISO_DATE

        /** Whether [vehicleId] is a run out of the timetable rather than a bus anyone can follow. */
        fun isRun(vehicleId: String) = vehicleId.startsWith(RUN_ID)

        fun load(context: Context): BusTimetable = DataFiles.load(context, ASSET, ::parse)

        /** Reads the file; throws when it is not a usable timetable in this layout. */
        fun parse(json: String): BusTimetable {
            val root = JSONObject(json)
            require(root.optInt("version") == SCHEMA) { "Unsupported bus timetable version" }
            val services = root.getJSONArray("services").let { all ->
                (0 until all.length()).map { index ->
                    val days = all.getJSONArray(index)
                    (0 until days.length()).mapTo(HashSet()) { days.getString(it) }
                }
            }
            val patterns = root.getJSONObject("patterns")
            val profiles = patterns.keys().asSequence().associateWith { id ->
                val list = patterns.getJSONArray(id)
                (0 until list.length()).map { profile(list.getJSONArray(it)) }
            }
            require(profiles.isNotEmpty()) { "Bus timetable has no runs" }
            return BusTimetable(services, profiles)
        }

        private fun profile(json: JSONArray): Profile {
            val steps = json.getJSONArray(0)
            val offsets = IntArray(steps.length() + 1)
            for (index in 0 until steps.length()) offsets[index + 1] = offsets[index] + steps.getInt(index)
            val byService = json.getJSONObject(1)
            return Profile(offsets, byService.keys().asSequence().associate { service ->
                val starts = byService.getJSONArray(service)
                service.toInt() to IntArray(starts.length()) { starts.getInt(it) }
            })
        }
    }
}
