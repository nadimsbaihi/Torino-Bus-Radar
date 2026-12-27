package it.mato.livebus

/**
 * Keeps the times of a journey on screen true between plans. The planner's times count from the moment
 * it planned; here they are moved on by the time gone since, and taken afresh from the buses' newest
 * positions when there are any. What lies between two known times (the ride, the last walk) keeps the
 * length the planner gave it.
 */
internal object LiveTimes {
    // A change is given up only when it is clearly gone: both sides of it are estimates.
    private const val CHANGE_GRACE_SECONDS = 30f

    /** The journey with today's times, and whether a change in it can no longer be made. */
    class Updated<T>(val journey: T, val changeLost: Boolean, internal val firstBusGone: Boolean = false)

    /** What the newest positions say of a bus and a stop: due [inSeconds], [gone] past it, or neither when they do not tell. */
    private class Due(val inSeconds: Float?, val gone: Boolean)

    fun bus(choice: JourneyChoice, elapsedSeconds: Float, positions: List<TrackedVehicle>? = null): Updated<JourneyChoice> {
        // A run out of the timetable is no bus on the road, whatever carries its ID: it keeps to its times.
        val tracked = positions.takeUnless { choice.scheduled }
        val due = due(tracked, choice.vehicle.id, choice.pattern, choice.boardAt.id, choice.boardStopIndex)
        val eta = due.inSeconds ?: (choice.boardingEtaSeconds - elapsedSeconds)
        val shift = eta - choice.boardingEtaSeconds
        val exitId = (choice.transferAt ?: choice.destination).id
        val backup = choice.backup?.let { spare ->
            // One that turns around is there twice: only the run that goes the rider's way counts.
            val at = tracked?.filter { it.vehicle.id == spare.vehicle.id }
                ?.firstNotNullOfOrNull { eta(it, choice.boardAt.id, exitId) } ?: (spare.etaSeconds - elapsedSeconds)
            spare.copy(etaSeconds = at).takeIf { at > eta }
        }
        val updated = choice.copy(
            vehicle = tracked?.firstOrNull { it.vehicle.id == choice.vehicle.id }?.vehicle ?: choice.vehicle,
            boardingEtaSeconds = eta,
            turnaround = choice.turnaround.takeUnless { setOff(tracked, choice.vehicle.id, choice.pattern) },
            backup = backup
        )
        val leg = choice.secondLeg
            ?: return Updated(updated.copy(estimatedTotalSeconds = choice.estimatedTotalSeconds + shift), false, due.gone)
        val legDue = due(tracked, leg.vehicle.id, leg.pattern, leg.boardAt.id, null)
        val legEta = legDue.inSeconds ?: (leg.boardingEtaSeconds - elapsedSeconds)
        // The rider reaches the change as much earlier or later as the first bus reaches them.
        val wait = legEta - (leg.boardingEtaSeconds - leg.waitSeconds + shift)
        return Updated(updated.copy(
            secondLeg = leg.copy(
                vehicle = tracked?.firstOrNull { it.vehicle.id == leg.vehicle.id }?.vehicle ?: leg.vehicle,
                turnaround = leg.turnaround && !setOff(tracked, leg.vehicle.id, leg.pattern),
                boardingEtaSeconds = legEta,
                waitSeconds = wait
            ),
            estimatedTotalSeconds = choice.estimatedTotalSeconds + legEta - leg.boardingEtaSeconds
        ), legDue.gone || wait < -CHANGE_GRACE_SECONDS, due.gone)
    }

    /** A train keeps to its timetable, so only the time left until it all ends moves on. */
    fun train(journey: ScheduledTrainJourney, elapsedSeconds: Float) =
        journey.copy(estimatedTotalSeconds = journey.estimatedTotalSeconds - elapsedSeconds)

    fun mixed(mixed: MixedJourney, elapsedSeconds: Float, tracked: List<TrackedVehicle>? = null): Updated<MixedJourney> {
        val moved = bus(mixed.bus, elapsedSeconds, tracked)
        val bus = moved.journey
        val train = mixed.train
        if (mixed.busFirst) {
            val total = mixed.estimatedTotalSeconds - elapsedSeconds
            // The bus journey ends on the platform; the train leaves its ride and last walk before the end.
            val departsIn = total - train.destinationWalkMetres / DepartureTiming.WALK_METRES_PER_SECOND -
                (train.arrivalSeconds - train.departureSeconds)
            val slack = departsIn - bus.estimatedTotalSeconds
            return Updated(MixedJourney(bus, train.copy(estimatedTotalSeconds = total - bus.estimatedTotalSeconds),
                true, total), slack < -CHANGE_GRACE_SECONDS)
        }
        val arrivesIn = train.estimatedTotalSeconds - elapsedSeconds
        val slack = bus.boardingEtaSeconds - arrivesIn - bus.walkingMetres / DepartureTiming.WALK_METRES_PER_SECOND
        return Updated(MixedJourney(bus, train(train, elapsedSeconds), false,
            mixed.estimatedTotalSeconds + bus.estimatedTotalSeconds - mixed.bus.estimatedTotalSeconds),
            moved.firstBusGone || slack < -CHANGE_GRACE_SECONDS)
    }

    /** When [vehicleId] is at the stop, on the run planned or another variant of its line that serves the stop too. */
    private fun due(tracked: List<TrackedVehicle>?, vehicleId: String, pattern: TransitPattern, stopId: String,
        stopIndex: Int?): Due {
        val runs = tracked.orEmpty().filter { it.vehicle.id == vehicleId && it.pattern.routeId == pattern.routeId }
        val same = runs.firstOrNull { it.pattern.id == pattern.id }
        val run = same ?: runs.firstOrNull { it.pattern.directionId == pattern.directionId } ?: return Due(null, false)
        val calls = run.pattern.stops.indices.filter { run.pattern.stops[it].id == stopId }
        val index = stopIndex.takeIf { same != null } ?: calls.firstOrNull { it > run.progress } ?: calls.lastOrNull()
            ?: return Due(null, false)
        return if (index <= run.progress) Due(null, true)
            else Due(run.arrivalSeconds.getOrNull(index)?.takeIf { it.isFinite() }, false)
    }

    /** When [run] is at the stop, if it goes on to [exitId] from there. */
    private fun eta(run: TrackedVehicle, stopId: String, exitId: String): Float? {
        val stops = run.pattern.stops
        val index = stops.indices.firstOrNull { it > run.progress && stops[it].id == stopId } ?: return null
        return run.arrivalSeconds[index].takeIf { it.isFinite() && stops.drop(index + 1).any { stop -> stop.id == exitId } }
    }

    /** Whether a bus that had yet to turn around is now on the run it was planned for. */
    private fun setOff(tracked: List<TrackedVehicle>?, vehicleId: String, pattern: TransitPattern) =
        tracked.orEmpty().any { it.vehicle.id == vehicleId && it.pattern.id == pattern.id && it.turnaround == null }
}
