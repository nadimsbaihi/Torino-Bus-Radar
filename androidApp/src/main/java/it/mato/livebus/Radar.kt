package it.mato.livebus

import android.location.Location

/** A bus on its way that takes the rider closer: the [ride] on it, and how much sooner it is than walking. */
internal class RadarBus(
    val ride: JourneyChoice,
    /** How long walking all the way takes, less how long this takes, in seconds. */
    val savedSeconds: Float,
    /** Of all of them, the one that gets the rider there first. */
    val first: Boolean = false
)

/** Finds the live buses worth getting on for a destination, one ride at a time: changes are the planner's business. */
internal object Radar {
    /** Less than this is not worth waiting for a bus. */
    const val MIN_CLOSER_SECONDS = 300f
    private const val MAX_SHOWN = 12

    /** Where the rider is and wants to go, with the street walks from each of the two and all the way. */
    class Way(
        val start: Pair<Double, Double>,
        val destination: Pair<Double, Double>,
        val walkFromStart: (Double, Double) -> Float,
        val walkToDestination: (Double, Double) -> Float,
        val wholeWalkMetres: Float
    )

    private class Stopping(val board: Int, val exit: Int, val total: Float)

    /**
     * The next bus of every line and direction that the rider can walk to in time, with [spareMinutes] in
     * hand, and that leaves them less to walk; soonest first. The times of [tracked] are [ageSeconds] old.
     * One that gets there no sooner than walking all the way is left out: closer, but no help.
     */
    fun closing(tracked: List<TrackedVehicle>, ageSeconds: Float, way: Way, spareMinutes: Int): List<RadarBus> {
        val wholeWalkSeconds = way.wholeWalkMetres / DepartureTiming.WALK_METRES_PER_SECOND
        val toStop = HashMap<String, Float>()
        val left = HashMap<String, Float>()
        fun walkTo(stop: TransitStop) = toStop.getOrPut(stop.id) { way.walkFromStart(stop.latitude, stop.longitude) }
        fun walkLeft(stop: TransitStop) = left.getOrPut(stop.id) { way.walkToDestination(stop.latitude, stop.longitude) }
        val buses = tracked.mapNotNull { run ->
            val best = bestRide(run, ageSeconds, spareMinutes, ::walkTo, ::walkLeft) ?: return@mapNotNull null
            val stops = run.pattern.stops
            val before = walkTo(stops[best.board])
            val after = walkLeft(stops[best.exit])
            val closer = (way.wholeWalkMetres - after) / DepartureTiming.WALK_METRES_PER_SECOND
            // Walking as far to the bus as it saves gains nothing.
            if (closer < MIN_CLOSER_SECONDS || before + after >= way.wholeWalkMetres ||
                best.total >= wholeWalkSeconds) return@mapNotNull null
            val away = FloatArray(1)
            Location.distanceBetween(way.start.first, way.start.second, run.vehicle.latitude, run.vehicle.longitude, away)
            RadarBus(JourneyChoice(run.pattern, run.vehicle, stops[best.board], best.board, stops[best.exit], away[0],
                before, best.exit - best.board, after, way.destination.first, way.destination.second,
                boardingEtaSeconds = run.arrivalSeconds[best.board] - ageSeconds, estimatedTotalSeconds = best.total,
                turnaround = run.turnaround), wholeWalkSeconds - best.total)
        }
        val next = buses.groupBy { it.ride.pattern.route to it.ride.pattern.headsign }.values
            .map { line -> line.minBy { it.ride.boardingEtaSeconds } }
            .sortedBy { it.ride.boardingEtaSeconds }.take(MAX_SHOWN)
        val first = next.minByOrNull { it.ride.estimatedTotalSeconds }
        return next.map { if (it === first) RadarBus(it.ride, it.savedSeconds, first = true) else it }
    }

    /** Where to get on [run] and off it again to be there soonest, with the shortest walk to the stop that allows. */
    private fun bestRide(run: TrackedVehicle, ageSeconds: Float, spareMinutes: Int, walkTo: (TransitStop) -> Float,
        walkLeft: (TransitStop) -> Float): Stopping? {
        val stops = run.pattern.stops
        fun at(index: Int) = run.arrivalSeconds.getOrNull(index)?.takeIf { it.isFinite() }?.minus(ageSeconds)
        var best: Stopping? = null
        for (board in run.progress + 1 until stops.lastIndex) {
            val eta = at(board) ?: continue
            val walk = walkTo(stops[board])
            if (walk > IncomingBuses.REACH_METRES || eta <= 0f || eta < IncomingBuses.readySeconds(walk, spareMinutes)) continue
            for (exit in board + 1..stops.lastIndex) {
                val total = (at(exit) ?: continue) + walkLeft(stops[exit]) / DepartureTiming.WALK_METRES_PER_SECOND
                val known = best
                if (known == null || total < known.total ||
                    total == known.total && walk < walkTo(stops[known.board])) best = Stopping(board, exit, total)
            }
        }
        return best
    }
}
