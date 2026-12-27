package it.mato.livebus

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The original search: every vehicle against every pair of stops, then one change between two
 * buses. Kept as the reference the round planner is compared with in the tests, and as a
 * baseline for timing.
 */
internal suspend fun TransitIndex.planLiveJourneyNestedLoops(
    latitude: Double,
    longitude: Double,
    destinationLatitude: Double,
    destinationLongitude: Double,
    vehicles: List<LiveVehicle>,
    onDirectJourney: (suspend (JourneyChoice?) -> Unit)? = null,
    walkFromOrigin: ((Double, Double) -> Float)? = null,
    walkFromDestination: ((Double, Double) -> Float)? = null,
    walkBetweenStops: ((Double, Double, Double, Double) -> Float)? = null,
    earliestStartSeconds: Float = 0f,
    maxDestinationWalkMetres: Float = Float.POSITIVE_INFINITY,
    directOnly: Boolean = false,
    walkingPreference: WalkingPreference = WalkingPreference.MORE,
    tracked: List<TrackedVehicle>? = null
): JourneyChoice? {
    val context = currentCoroutineContext()
    val walkingDistances = mutableMapOf<String, Float>()
    val destinationDistances = mutableMapOf<String, Float>()
    val transferWalkingDistances = mutableMapOf<Pair<String, String>, Float>()
    // The same limit on walking to and from a stop as the round planner.
    fun capped(metres: Float) =
        if (metres > walkingPreference.maxStopWalkMetres) Float.POSITIVE_INFINITY else metres
    fun walkingDistance(stop: TransitStop) = walkingDistances.getOrPut(stop.id) {
        capped(walkFromOrigin?.invoke(stop.latitude, stop.longitude)
            ?: stopDistance(latitude, longitude, stop))
    }
    fun destinationDistance(stop: TransitStop) = destinationDistances.getOrPut(stop.id) {
        capped(walkFromDestination?.invoke(stop.latitude, stop.longitude)
            ?: stopDistance(destinationLatitude, destinationLongitude, stop))
    }
    val fleet = tracked ?: trackVehicles(vehicles)

    val initialDistance = walkFromOrigin?.invoke(destinationLatitude, destinationLongitude)
        ?: stopDistance(latitude, longitude,
            TransitStop("", "", destinationLatitude, destinationLongitude))

    // Best (boarding, exit) pair per vehicle, kept online so no candidate list is built.
    var best: JourneyChoice? = null
    var bestScore = Float.POSITIVE_INFINITY
    for (current in fleet) {
        context.ensureActive()
        val vehicle = current.vehicle
        val pattern = current.pattern
        val progressIndex = current.progress
        val arrivals = current.arrivalSeconds
        val speed = current.speed
        var vehicleDistance = -1f
        // A later, reachable exit can still help even if the closest stop
        // to the destination occurs before we can board this vehicle.
        for (destinationIndex in progressIndex + 2 until pattern.stops.size) {
            context.ensureActive()
            val destinationStop = pattern.stops[destinationIndex]
            val remainingWalk = destinationDistance(destinationStop)
            if (remainingWalk >= initialDistance ||
                remainingWalk > maxDestinationWalkMetres) continue
            var boarding: BoardingCandidate? = null
            var boardingScore = Float.POSITIVE_INFINITY
            for (index in progressIndex + 1 until destinationIndex) {
                val stop = pattern.stops[index]
                val walkMetres = walkingDistance(stop)
                val walkSeconds = walkMetres / TransitIndex.WALKING_METRES_PER_SECOND
                val busSeconds = arrivals[index]
                if (remainingWalk >= destinationDistance(stop) ||
                    !canCatch(earliestStartSeconds, walkSeconds, busSeconds)) continue
                val chance = boardingChance(current, earliestStartSeconds, walkSeconds, busSeconds)
                val score = walkingPreference.score(
                    maxOf(earliestStartSeconds + walkSeconds, busSeconds) +
                        routeDistance(pattern, index, destinationIndex) / speed +
                        (destinationIndex - index) * TransitIndex.DWELL_SECONDS_PER_STOP,
                    walkMetres
                ) + Reliability.penaltySeconds(chance)
                if (score < boardingScore) {
                    boardingScore = score
                    boarding = BoardingCandidate(index, stop, walkMetres, walkSeconds, busSeconds, chance)
                }
            }
            if (boarding == null) continue
            val totalSeconds = maxOf(earliestStartSeconds + boarding.walkSeconds, boarding.busSeconds) +
                routeDistance(pattern, boarding.index, destinationIndex) / speed +
                (destinationIndex - boarding.index) * TransitIndex.DWELL_SECONDS_PER_STOP +
                remainingWalk / TransitIndex.WALKING_METRES_PER_SECOND
            val score = walkingPreference.score(totalSeconds, boarding.walkMetres + remainingWalk) +
                Reliability.penaltySeconds(boarding.chance)
            if (score >= bestScore) continue
            if (vehicleDistance < 0f) {
                vehicleDistance = stopDistance(latitude, longitude,
                    TransitStop("", "", vehicle.latitude, vehicle.longitude))
            }
            bestScore = score
            best = JourneyChoice(
                pattern = pattern,
                vehicle = vehicle,
                boardAt = boarding.stop,
                boardStopIndex = boarding.index,
                destination = destinationStop,
                vehicleDistanceMetres = vehicleDistance,
                walkingMetres = boarding.walkMetres,
                stopCount = destinationIndex - boarding.index,
                destinationWalkMetres = remainingWalk,
                finalLatitude = destinationLatitude,
                finalLongitude = destinationLongitude,
                boardingEtaSeconds = boarding.busSeconds,
                estimatedTotalSeconds = totalSeconds,
                turnaround = current.turnaround,
                boardingChance = boarding.chance
            )
        }
    }

    best = best?.let { withBackup(it, fleet, earliestStartSeconds, walkingDistance(it.boardAt)) }
    onDirectJourney?.invoke(best)
    context.ensureActive()
    if (directOnly) return best

    // Index only boarding occurrences that each live vehicle has yet to reach.
    val vehiclesByStop = mutableMapOf<String, MutableList<Pair<TrackedVehicle, Int>>>()
    for (second in fleet) {
        for (index in second.progress + 1 until second.pattern.stops.lastIndex) {
            vehiclesByStop.getOrPut(second.pattern.stops[index].id) { mutableListOf() }
                .add(second to index)
        }
    }
    // For a second leg boarded at stop b, the exit e > b that minimises ride time plus the
    // walk from e: cost(b, e) = f(e) - g(b), so a suffix argmin over f serves every b.
    val exitsByPattern = HashMap<String, IntArray>()
    for (trackedPattern in fleet.distinctBy { it.pattern.id }) {
        val pattern = trackedPattern.pattern
        val speed = trackedPattern.speed
        val stops = pattern.stops
        val cost = FloatArray(stops.size) { index ->
            val walk = destinationDistance(stops[index])
            if (walk >= initialDistance) Float.POSITIVE_INFINITY
            else routeDistance(pattern, 0, index) / speed +
                index * TransitIndex.DWELL_SECONDS_PER_STOP +
                walk / TransitIndex.WALKING_METRES_PER_SECOND * (1f + walkingPreference.extraWalkingWeight)
        }
        val exits = IntArray(stops.size) { -1 }
        var closest = -1
        for (boardIndex in stops.lastIndex - 1 downTo 0) {
            val candidate = boardIndex + 1
            if (cost[candidate].isFinite() &&
                (closest < 0 || cost[candidate] <= cost[closest])) closest = candidate
            exits[boardIndex] = closest
        }
        exitsByPattern[pattern.id] = exits
    }
    for (first in fleet) {
        context.ensureActive()
        val pattern = first.pattern
        val firstSpeed = first.speed
        val firstArrivals = first.arrivalSeconds
        val reachable = ArrayList<BoardingCandidate>()
        for (exitIndex in first.progress + 2 until pattern.stops.size) {
            context.ensureActive()
            val boardIndex = exitIndex - 1
            val board = pattern.stops[boardIndex]
            val walk = walkingDistance(board)
            val walkSeconds = walk / TransitIndex.WALKING_METRES_PER_SECOND
            val busSeconds = firstArrivals[boardIndex]
            if (canCatch(earliestStartSeconds, walkSeconds, busSeconds)) {
                reachable.add(BoardingCandidate(boardIndex, board, walk, walkSeconds, busSeconds,
                    boardingChance(first, earliestStartSeconds, walkSeconds, busSeconds)))
            }
            if (reachable.isEmpty()) continue
            // The boarding stop is chosen for this exit, so walk preference applies here too.
            var boarding = reachable[0]
            var firstArrival = Float.POSITIVE_INFINITY
            var boardingScore = Float.POSITIVE_INFINITY
            for (candidate in reachable) {
                val arrival = maxOf(earliestStartSeconds + candidate.walkSeconds, candidate.busSeconds) +
                    routeDistance(pattern, candidate.index, exitIndex) / firstSpeed +
                    (exitIndex - candidate.index) * TransitIndex.DWELL_SECONDS_PER_STOP
                val score = walkingPreference.score(arrival, candidate.walkMetres) +
                    Reliability.penaltySeconds(candidate.chance)
                if (score < boardingScore) {
                    boardingScore = score
                    boarding = candidate
                    firstArrival = arrival
                }
            }
            // Nothing after this point can score better than this: the journey cannot
            // end before the first bus does, nor walk less than the walk to board it.
            if (walkingPreference.score(firstArrival, boarding.walkMetres) +
                Reliability.penaltySeconds(boarding.chance) >= bestScore) continue
            val exitStop = pattern.stops[exitIndex]
            for ((stopId, transferWalk) in transferNeighbours(exitStop.id)) {
                for ((second, secondBoardIndex) in vehiclesByStop[stopId].orEmpty()) {
                    context.ensureActive()
                    if (second.pattern.route == pattern.route) continue
                    val secondBoard = second.pattern.stops[secondBoardIndex]
                    val streetTransferWalk = transferWalkingDistances.getOrPut(exitStop.id to stopId) {
                        walkBetweenStops?.invoke(exitStop.latitude, exitStop.longitude,
                            secondBoard.latitude, secondBoard.longitude) ?: transferWalk
                    }
                    if (streetTransferWalk > TransitIndex.MAX_TRANSFER_WALK) continue
                    val secondArrival = second.arrivalSeconds[secondBoardIndex]
                    if (!canCatch(firstArrival, streetTransferWalk / TransitIndex.WALKING_METRES_PER_SECOND,
                            secondArrival, TransitIndex.TRANSFER_MARGIN_SECONDS)) continue
                    val destinationIndex = exitsByPattern.getValue(second.pattern.id)[secondBoardIndex]
                    if (destinationIndex < 0) continue
                    val destination = second.pattern.stops[destinationIndex]
                    val destinationWalk = destinationDistance(destination)
                    if (destinationWalk >= initialDistance ||
                        destinationWalk >= destinationDistance(boarding.stop)) continue
                    val total = secondArrival +
                        routeDistance(second.pattern, secondBoardIndex, destinationIndex) / second.speed +
                        (destinationIndex - secondBoardIndex) * TransitIndex.DWELL_SECONDS_PER_STOP +
                        destinationWalk / TransitIndex.WALKING_METRES_PER_SECOND
                    val transferSeconds = streetTransferWalk / TransitIndex.WALKING_METRES_PER_SECOND
                    val transferChance = Reliability.chance(secondArrival - firstArrival - transferSeconds,
                        Reliability.combine(first.arrivalSigma(firstArrival),
                            second.arrivalSigma(secondArrival), Reliability.walkSigma(transferSeconds)))
                    val score = walkingPreference.score(
                        total, boarding.walkMetres + streetTransferWalk + destinationWalk) +
                        Reliability.penaltySeconds(boarding.chance) +
                        Reliability.penaltySeconds(transferChance)
                    if (score >= bestScore) continue
                    bestScore = score
                    best = JourneyChoice(
                        pattern = pattern,
                        vehicle = first.vehicle,
                        boardAt = boarding.stop,
                        boardStopIndex = boarding.index,
                        destination = destination,
                        vehicleDistanceMetres = stopDistance(latitude, longitude,
                            TransitStop("", "", first.vehicle.latitude, first.vehicle.longitude)),
                        walkingMetres = boarding.walkMetres,
                        stopCount = exitIndex - boarding.index,
                        destinationWalkMetres = destinationWalk,
                        finalLatitude = destinationLatitude,
                        finalLongitude = destinationLongitude,
                        boardingEtaSeconds = boarding.busSeconds,
                        estimatedTotalSeconds = total,
                        secondLeg = JourneyLeg(second.pattern, second.vehicle,
                            second.pattern.stops[secondBoardIndex], destination,
                            destinationIndex - secondBoardIndex, second.turnaround != null,
                            secondArrival, secondArrival - firstArrival - transferSeconds),
                        transferAt = exitStop,
                        transferWalkMetres = streetTransferWalk,
                        turnaround = first.turnaround,
                        boardingChance = boarding.chance,
                        transferChance = transferChance
                    )
                }
            }
        }
    }
    return best?.let { withBackup(it, fleet, earliestStartSeconds, walkingDistance(it.boardAt)) }
}

private fun boardingChance(
    bus: TrackedVehicle,
    freeAtSeconds: Float,
    walkSeconds: Float,
    busSeconds: Float
) = Reliability.chance(busSeconds - (freeAtSeconds + walkSeconds),
    Reliability.combine(bus.arrivalSigma(busSeconds), Reliability.walkSigma(walkSeconds)))

private data class BoardingCandidate(
    val index: Int,
    val stop: TransitStop,
    val walkMetres: Float,
    val walkSeconds: Float,
    val busSeconds: Float,
    val chance: Float = 1f
)
