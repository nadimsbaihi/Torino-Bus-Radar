package it.mato.livebus

import android.content.Context
import android.location.Location
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class TrainStop(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val arrivalSeconds: Int,
    val departureSeconds: Int
)

data class ScheduledTrainJourney(
    val number: String,
    val category: String,
    val headsign: String,
    val boardAt: TrainStop,
    val destination: TrainStop,
    val stops: List<TrainStop>,
    val boardIndex: Int,
    val destinationIndex: Int,
    val walkingMetres: Float,
    val destinationWalkMetres: Float,
    val estimatedTotalSeconds: Float,
    val departureSeconds: Int,
    val arrivalSeconds: Int,
    // 1 when the train runs tomorrow; the times above are then tomorrow's clock times.
    val dayOffset: Int = 0
) {
    val totalWalkingMetres: Float get() = walkingMetres + destinationWalkMetres
    /** Seconds from now until it leaves; only for a journey that starts with it, whose total counts from now. */
    val departsInSeconds: Float get() = estimatedTotalSeconds - (arrivalSeconds - departureSeconds) -
        destinationWalkMetres / DepartureTiming.WALK_METRES_PER_SECOND
    // GTT's metro rides the same timetable path as the trains; its number is the line, "M1".
    val isMetro: Boolean get() = category == TrainIndex.METRO
}

/** A metro or train ride for another time, with when to leave home for it and when it gets there. */
internal class PlannedRide(val train: ScheduledTrainJourney, val leave: LocalDateTime, val arrive: LocalDateTime)

/** Scheduled rail: Trenitalia's local trains and GTT's metro, both from their timetables. */
class TrainIndex private constructor(private val trips: List<TrainTrip>) {
    val stations: List<TrainStop> = trips.flatMap { it.stops }.distinctBy { it.id }

    /** The metro alone, for a rider who leaves trains out: it runs like a bus line, every few minutes. */
    val metroOnly: TrainIndex by lazy { TrainIndex(trips.filter { it.category == METRO }) }

    private val tripsByDate: Map<String, List<TrainTrip>> by lazy {
        val byDate = HashMap<String, MutableList<TrainTrip>>()
        for (trip in trips) for (date in trip.activeDates) byDate.getOrPut(date) { ArrayList() }.add(trip)
        byDate
    }

    /** The last day the timetable knows of. */
    val lastDate: java.time.LocalDate by lazy {
        trips.mapNotNull { it.activeDates.maxOrNull() }.maxOrNull()?.let { java.time.LocalDate.parse(it, DATE) } ?: java.time.LocalDate.MIN
    }

    /**
     * The best scheduled train for a journey. Services run on the day they belong to, so a
     * train after midnight is still yesterday's, and once today's trains are gone the first
     * ones tomorrow are the answer.
     */
    suspend fun planScheduledJourney(
        latitude: Double,
        longitude: Double,
        destinationLatitude: Double,
        destinationLongitude: Double,
        now: LocalDateTime = now(),
        walkFromOrigin: ((Double, Double) -> Float)? = null,
        walkFromDestination: ((Double, Double) -> Float)? = null,
        boardStopId: String? = null,
        exitStopId: String? = null,
        walkingPreference: WalkingPreference = WalkingPreference.MORE
    ): ScheduledTrainJourney? {
        val context = currentCoroutineContext()
        val today = now.toLocalDate()
        val nowEpoch = epochSeconds(now)
        // Walks are per stop, not per trip: ask once.
        val originWalks = HashMap<String, Float>()
        val destinationWalks = HashMap<String, Float>()

        var best: ScheduledTrainJourney? = null
        var bestScore = Float.POSITIVE_INFINITY
        for (dayOffset in -1..1) {
            val serviceDate = today.plusDays(dayOffset.toLong())
            val trips = tripsByDate[serviceDate.format(DATE)] ?: continue
            // Seconds since the start of the service day this timetable belongs to.
            val nowSeconds = (nowEpoch - serviceDayOriginEpochSeconds(serviceDate)).toInt()
            for (trip in trips) {
                context.ensureActive()
                for (boardIndex in trip.stops.indices) {
                    val board = trip.stops[boardIndex]
                    if (boardStopId != null && board.id != boardStopId) continue
                    val walkMetres = originWalks.getOrPut(board.id) {
                        walkFromOrigin?.invoke(board.latitude, board.longitude)
                            ?: distance(latitude, longitude, board)
                    }
                    val walkSeconds = walkMetres / WALKING_SPEED
                    if (walkMetres > walkingPreference.maxStationWalkMetres ||
                        board.departureSeconds < nowSeconds + walkSeconds + BOARDING_MARGIN) continue
                    for (exitIndex in boardIndex + 1 until trip.stops.size) {
                        val exit = trip.stops[exitIndex]
                        if (exitStopId != null && exit.id != exitStopId) continue
                        val destinationWalk = destinationWalks.getOrPut(exit.id) {
                            walkFromDestination?.invoke(exit.latitude, exit.longitude)
                                ?: distance(destinationLatitude, destinationLongitude, exit)
                        }
                        if (destinationWalk > walkingPreference.maxStationWalkMetres) continue
                        val total = (exit.arrivalSeconds - nowSeconds) + destinationWalk / WALKING_SPEED
                        val score = walkingPreference.score(total, walkMetres + destinationWalk)
                        if (score >= bestScore) continue
                        bestScore = score
                        best = ScheduledTrainJourney(
                            number = trip.number,
                            category = trip.category,
                            headsign = trip.headsign,
                            boardAt = board,
                            destination = exit,
                            stops = trip.stops,
                            boardIndex = boardIndex,
                            destinationIndex = exitIndex,
                            walkingMetres = walkMetres,
                            destinationWalkMetres = destinationWalk,
                            estimatedTotalSeconds = total,
                            departureSeconds = board.departureSeconds,
                            arrivalSeconds = exit.arrivalSeconds,
                            dayOffset = maxOf(dayOffset, 0)
                        )
                    }
                }
            }
        }
        return best
    }

    /** The ride that has the rider there by [by] and lets them leave last, not before [now]; its times count from then. */
    internal suspend fun planArrivingBy(
        by: LocalDateTime, now: LocalDateTime, walkFromOrigin: (Double, Double) -> Float,
        walkFromDestination: (Double, Double) -> Float, preference: WalkingPreference
    ): PlannedRide? {
        val train = lastRideBy(by, now, walkFromOrigin, walkFromDestination, preference) ?: return null
        val total = train.walkingMetres / WALKING_SPEED + BOARDING_MARGIN +
            (train.arrivalSeconds - train.departureSeconds) + train.destinationWalkMetres / WALKING_SPEED
        val arriveEpoch = epochSeconds(by) - train.estimatedTotalSeconds.toLong()
        return PlannedRide(train.copy(estimatedTotalSeconds = total),
            localDateTimeOf(arriveEpoch - total.toLong()), localDateTimeOf(arriveEpoch))
    }

    /** The run to take to arrive before [by], leaving after [now]; its total is the time to spare before [by]. */
    private suspend fun lastRideBy(
        by: LocalDateTime, now: LocalDateTime, walkFromOrigin: (Double, Double) -> Float,
        walkFromDestination: (Double, Double) -> Float, preference: WalkingPreference
    ): ScheduledTrainJourney? {
        val context = currentCoroutineContext()
        val byEpoch = epochSeconds(by)
        val untilThen = byEpoch - epochSeconds(now)
        val originWalks = stations.associate { it.id to walkFromOrigin(it.latitude, it.longitude) }
            .filterValues { it <= preference.maxStationWalkMetres }
        val destinationWalks = stations.associate { it.id to walkFromDestination(it.latitude, it.longitude) }
            .filterValues { it <= preference.maxStationWalkMetres }
        var best: ScheduledTrainJourney? = null
        var bestScore = Float.POSITIVE_INFINITY
        for (dayOffset in -1..0) {
            val serviceDate = by.toLocalDate().plusDays(dayOffset.toLong())
            val bySeconds = (byEpoch - serviceDayOriginEpochSeconds(serviceDate)).toInt()
            for (trip in tripsOn(serviceDate)) {
                context.ensureActive()
                trip.stops.forEachIndexed { boardIndex, board ->
                    val walk = originWalks[board.id] ?: return@forEachIndexed
                    // Seconds before [by] at which the rider has to leave.
                    val leave = bySeconds - board.departureSeconds + walk / WALKING_SPEED + BOARDING_MARGIN
                    if (leave > untilThen || leave > LONGEST_AHEAD_SECONDS) return@forEachIndexed
                    for (exitIndex in boardIndex + 1 until trip.stops.size) {
                        val exit = trip.stops[exitIndex]
                        val destinationWalk = destinationWalks[exit.id] ?: continue
                        val spare = bySeconds - exit.arrivalSeconds - destinationWalk / WALKING_SPEED
                        val score = preference.score(leave, walk + destinationWalk)
                        if (spare < 0f || score >= bestScore) continue
                        bestScore = score
                        best = ScheduledTrainJourney(trip.number, trip.category, trip.headsign, board, exit, trip.stops,
                            boardIndex, exitIndex, walk, destinationWalk, spare, board.departureSeconds, exit.arrivalSeconds)
                    }
                }
            }
        }
        return best
    }

    /** The scheduled runs of a service date, for planners that combine them with other vehicles. */
    internal fun tripsOn(date: java.time.LocalDate): List<TrainTrip> = tripsByDate[date.format(DATE)].orEmpty()

    /** A run due to leave a station: its line, where it goes, and when by the clock. */
    class Departure(val line: String, val headsign: String, val seconds: Int, val inSeconds: Int)

    /** The next [perDirection] runs each way from [stationId]; the timetable is all there is for the metro. */
    fun departuresFrom(stationId: String, now: LocalDateTime = now(), perDirection: Int = 3): List<Departure> {
        val nowEpoch = epochSeconds(now)
        return (-1..1).flatMap { dayOffset ->
            // A run after midnight still belongs to yesterday's timetable; late at night tomorrow's first runs follow.
            val serviceDate = now.toLocalDate().plusDays(dayOffset.toLong())
            val nowSeconds = (nowEpoch - serviceDayOriginEpochSeconds(serviceDate)).toInt()
            tripsOn(serviceDate).mapNotNull { trip ->
                val index = trip.stops.indexOfFirst { it.id == stationId }
                // Nobody boards where the run ends.
                val stop = trip.stops.getOrNull(index)?.takeIf { index < trip.stops.lastIndex } ?: return@mapNotNull null
                Departure(trip.number, trip.headsign, stop.departureSeconds, stop.departureSeconds - nowSeconds)
                    .takeIf { it.inSeconds >= 0 }
            }
        }.groupBy { it.headsign }.values.flatMap { runs -> runs.sortedBy { it.inSeconds }.take(perDirection) }
            .sortedBy { it.inSeconds }
    }

    internal data class TrainTrip(
        val number: String,
        val category: String,
        val headsign: String,
        val activeDates: Set<String>,
        val stops: List<TrainStop>
    )

    companion object {
        private const val WALKING_SPEED = 1.2f
        private const val BOARDING_MARGIN = 120f
        // A run that has the rider there this long before is no answer to "by nine".
        private const val LONGEST_AHEAD_SECONDS = 6 * 3600f
        private const val SECONDS_PER_DAY = 86_400
        // Timetables are in local time whatever the phone's clock is set to.
        internal val ROME = ZoneId.of("Europe/Rome")

        // GTFS anchors a service day at local noon minus 12 hours, so times stay exact across DST changes.
        internal fun serviceDayOriginEpochSeconds(date: java.time.LocalDate): Long =
            date.atTime(12, 0).atZone(ROME).minusHours(12).toEpochSecond()

        internal fun epochSeconds(at: LocalDateTime): Long = at.atZone(ROME).toEpochSecond()

        internal fun localDateTimeOf(epochSeconds: Long): LocalDateTime =
            java.time.Instant.ofEpochSecond(epochSeconds).atZone(ROME).toLocalDateTime()

        fun now(): LocalDateTime = LocalDateTime.now(ROME)
        private val DATE = DateTimeFormatter.BASIC_ISO_DATE

        const val METRO = "METRO"

        fun load(context: Context): TrainIndex =
            TrainIndex(ASSETS.flatMap { name ->
                DataFiles.load(context, name) { parse(it) }
            })

        /** The timetable files, each updated on its own: the regional trains and the metro. */
        val ASSETS = listOf("trenitalia_rail_index.json", "gtt_metro_index.json")

        /** The layouts [parse] reads. */
        val SCHEMAS = 1..2

        /** Reads a timetable file; throws when it is not a usable one in a layout this app knows. */
        internal fun parse(json: String): List<TrainTrip> {
            val root = JSONObject(json)
            require(root.optInt("version", 1) in SCHEMAS) { "Unsupported train index version" }
            return parse(root).also { require(it.isNotEmpty()) { "Train index has no trips" } }
        }

        /**
         * Version 1 lists every stop of a run in full; version 2 lists each station once and a run
         * as station numbers ("calls") with an arrival and a departure for each ("times").
         */
        private fun parse(root: JSONObject): List<TrainTrip> {
            val stations = root.optJSONArray("stations")
            val trips = root.getJSONArray("trips")
            return (0 until trips.length()).map { index ->
                val item = trips.getJSONObject(index)
                TrainTrip(
                    number = item.getString("number"),
                    category = item.getString("category"),
                    headsign = item.getString("headsign"),
                    activeDates = item.getJSONArray("dates").let { dates ->
                        (0 until dates.length()).mapTo(mutableSetOf()) { dates.getString(it) }
                    },
                    stops = if (stations == null) {
                        val stops = item.getJSONArray("stops")
                        (0 until stops.length()).map { stopIndex ->
                            val stop = stops.getJSONObject(stopIndex)
                            trainStop(stop, stop.getInt("arrival"), stop.getInt("departure"))
                        }
                    } else {
                        val calls = item.getJSONArray("calls")
                        val times = item.getJSONArray("times")
                        (0 until calls.length()).map { call ->
                            trainStop(stations.getJSONObject(calls.getInt(call)),
                                times.getInt(2 * call), times.getInt(2 * call + 1))
                        }
                    }
                )
            }
        }

        private fun trainStop(station: JSONObject, arrival: Int, departure: Int) = TrainStop(
            id = station.getString("id"),
            name = station.getString("name"),
            latitude = station.getDouble("lat"),
            longitude = station.getDouble("lon"),
            arrivalSeconds = arrival,
            departureSeconds = departure
        )

        fun metres(value: Float) = value.roundToInt()

        private fun distance(latitude: Double, longitude: Double, stop: TrainStop): Float {
            val result = FloatArray(1)
            Location.distanceBetween(latitude, longitude, stop.latitude, stop.longitude, result)
            return result[0]
        }
    }
}
