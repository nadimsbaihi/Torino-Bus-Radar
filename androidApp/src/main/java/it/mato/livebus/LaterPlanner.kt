package it.mato.livebus

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.LocalDateTime

/** When the rider wants to travel, if not now: set off [at] then, or be there by then. */
data class TravelTime(val at: LocalDateTime, val arriveBy: Boolean)

/**
 * Journeys for another time: the [options], best first, with every time in them counted from [from], and
 * the best [train] or metro alone, counted from [trainFrom]. [trainFirst] when that one does best of all.
 */
internal class LaterPlan(
    val from: LocalDateTime,
    val options: List<JourneyOption>,
    val train: ScheduledTrainJourney?,
    val trainFirst: Boolean,
    val trainFrom: LocalDateTime = from
)

/** Where to, from where, and how the rider gets about, for a journey at any time. */
internal class LaterQuery(
    val origin: Pair<Double, Double>,
    val destination: Pair<Double, Double>,
    val walkFromOrigin: (Double, Double) -> Float,
    val walkFromDestination: (Double, Double) -> Float,
    val walkBetweenStops: ((Double, Double, Double, Double) -> Float)?,
    val preference: WalkingPreference,
    val includeTrains: Boolean
)

// What the rider keeps in hand at the stop: a timetable is not kept to the minute.
private const val EARLY_SECONDS = 120f

/**
 * How long after the time a journey counts from the rider can stay where they are, before setting off
 * for its first ride.
 */
internal fun leaveOffset(bus: JourneyChoice?, mixed: MixedJourney?, train: ScheduledTrainJourney?): Float {
    val firstTrain = if (mixed != null) mixed.train.takeIf { !mixed.busFirst } else train
    val firstBus = mixed?.bus ?: bus
    val departs = firstTrain?.departsInSeconds ?: firstBus?.boardingEtaSeconds ?: return 0f
    val walk = firstTrain?.walkingMetres ?: firstBus?.walkingMetres ?: 0f
    return (departs - walk / DepartureTiming.WALK_METRES_PER_SECOND - EARLY_SECONDS).coerceAtLeast(0f)
}

/**
 * Plans from the timetables alone. The search is the one live journeys use, given the runs that are due
 * instead of the buses on the road. It only looks forward, so to arrive by a time it is asked again from
 * earlier and later starts until the last one that still makes it is found.
 */
internal class LaterPlanner(private val buses: TransitIndex, private val times: BusTimetable?, private val trains: TrainIndex) {
    private val planner = JourneyPlanner(buses, trains)
    // The streets between two stops are the same in every search, and finding them is most of its work.
    private val walks = HashMap<List<Double>, Float>()

    suspend fun plan(time: TravelTime, query: LaterQuery, now: LocalDateTime = TrainIndex.now()): LaterPlan =
        if (time.arriveBy) arriveBy(time.at, query, now) else leaveAt(time.at, query)

    /** The bus rides, with a train or not, of someone who sets off [at] a time, best first. */
    suspend fun ridesFrom(at: LocalDateTime, query: LaterQuery): List<JourneyOption> =
        search(at, query).sortedBy { query.preference.score(it.totalSeconds, it.walkingMetres) }

    private suspend fun leaveAt(at: LocalDateTime, query: LaterQuery): LaterPlan {
        val options = ridesFrom(at, query)
        val train = rail(query).planScheduledJourney(query.origin.first, query.origin.second,
            query.destination.first, query.destination.second, at, query.walkFromOrigin, query.walkFromDestination,
            walkingPreference = query.preference)
            // The summary names the day; next to it "+1" would read as the day after that one.
            ?.copy(dayOffset = 0)
        val best = options.firstOrNull()?.let { query.preference.score(it.totalSeconds, it.walkingMetres) }
            ?: Float.POSITIVE_INFINITY
        return LaterPlan(at, options, train, train != null &&
            query.preference.score(train.estimatedTotalSeconds, train.totalWalkingMetres) < best)
    }

    private suspend fun arriveBy(by: LocalDateTime, query: LaterQuery, now: LocalDateTime): LaterPlan {
        val byEpoch = TrainIndex.epochSeconds(by)
        val nowEpoch = TrainIndex.epochSeconds(now)
        val earliest = ((byEpoch - nowEpoch) / 60L).toInt().coerceAtMost(FURTHEST_MINUTES)
        // The journeys that make it when setting off so many minutes before.
        suspend fun from(minutes: Int) =
            search(TrainIndex.localDateTimeOf(byEpoch - minutes * 60L), query, minutes * 60,
                latestArrival = minutes * 60f)
        var tooLate = 0
        var found: Pair<Int, List<JourneyOption>>? = null
        for (minutes in GALLOP_MINUTES.map { it.coerceAtMost(earliest) }.distinct()) {
            if (minutes <= 0) break
            val options = from(minutes)
            if (options.isNotEmpty()) {
                found = minutes to options
                break
            }
            tooLate = minutes
        }
        while (found != null && found.first - tooLate > CLOSE_ENOUGH_MINUTES) {
            val middle = (found.first + tooLate) / 2
            val options = from(middle)
            if (options.isEmpty()) tooLate = middle else found = middle to options
        }
        val train = rail(query).planArrivingBy(by, now, query.walkFromOrigin, query.walkFromDestination, query.preference)
        val (minutes, options) = found ?: return LaterPlan(train?.leave ?: by, emptyList(), train?.train, train != null)
        val from = TrainIndex.localDateTimeOf(byEpoch - minutes * 60L)
        // Judged by how long before [by] the rider has to leave, not by how early they get there.
        fun score(option: JourneyOption) = query.preference.score(
            minutes * 60f - leaveOffset(option.bus, option.mixed, null), option.walkingMetres)
        val ranked = options.sortedBy(::score)
        if (train == null) return LaterPlan(from, ranked, null, false)
        return LaterPlan(from, ranked, train.train, query.preference.score(
            (byEpoch - TrainIndex.epochSeconds(train.leave)).toFloat(), train.train.totalWalkingMetres) < score(ranked.first()),
            train.leave)
    }

    private fun rail(query: LaterQuery) = if (query.includeTrains) trains else trains.metroOnly

    private suspend fun search(from: LocalDateTime, query: LaterQuery, withinSeconds: Int = WINDOW_SECONDS,
        latestArrival: Float = Float.POSITIVE_INFINITY): List<JourneyOption> {
        currentCoroutineContext().ensureActive()
        val due = times?.runs(buses.patterns, from, withinSeconds).orEmpty()
        if (due.isEmpty()) return emptyList()
        return planner.plan(JourneyQuery(query.origin.first, query.origin.second,
            query.destination.first, query.destination.second, emptyList(),
            walkFromOrigin = query.walkFromOrigin, walkFromDestination = query.walkFromDestination,
            walkBetweenStops = query.walkBetweenStops?.let { walk -> { startLat, startLon, endLat, endLon ->
                walks.getOrPut(listOf(startLat, startLon, endLat, endLon)) { walk(startLat, startLon, endLat, endLon) }
            } }, walkingPreference = query.preference,
            trainsAt = from, includeTrains = query.includeTrains, tracked = due,
            latestArrivalSeconds = latestArrival))
    }

    private companion object {
        const val WINDOW_SECONDS = 2 * 3600
        const val FURTHEST_MINUTES = 180
        const val CLOSE_ENOUGH_MINUTES = 5
        val GALLOP_MINUTES = listOf(30, 60, 120, FURTHEST_MINUTES)
    }
}
