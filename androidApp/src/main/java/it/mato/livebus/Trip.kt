package it.mato.livebus

import java.time.LocalDateTime

/**
 * One way to go, a row in the list of trips: by [bus] (with a change or not), by [train] or metro, by both
 * ([mixed]), or on foot when it is none of these. [from] is the moment the times of a ride out of the
 * timetable count from; those of a live one count from now.
 */
internal data class Trip(
    val bus: JourneyChoice? = null,
    val train: ScheduledTrainJourney? = null,
    val mixed: MixedJourney? = null,
    val from: LocalDateTime? = null
) {
    /** A part of the way: a walk of some [metres], or a ride on [line]. */
    data class Leg(val kind: StepKind, val line: String? = null, val metres: Float = 0f)

    /** The trip with newer times, and whether it can no longer be made. */
    class Moved(val trip: Trip, val changeLost: Boolean, val lost: Boolean)

    val onFoot: Boolean get() = bus == null && train == null && mixed == null
    val totalSeconds: Float get() = mixed?.estimatedTotalSeconds ?: train?.estimatedTotalSeconds
        ?: bus?.estimatedTotalSeconds ?: 0f
    val walkingMetres: Float get() = mixed?.totalWalkingMetres ?: train?.totalWalkingMetres ?: bus?.totalWalkingMetres ?: 0f
    val rides: Int get() = if (onFoot) 0 else if (mixed != null) 2 else if (bus?.secondLeg != null) 2 else 1
    private val anyBus: JourneyChoice? get() = mixed?.bus ?: bus
    private val anyTrain: ScheduledTrainJourney? get() = mixed?.train ?: train
    private val firstTrain: ScheduledTrainJourney? get() = if (mixed != null) mixed.train.takeIf { !mixed.busFirst } else train

    /** Whether positions say when its buses come, and whether any part of it goes by a timetable. */
    val live: Boolean get() = anyBus?.scheduled == false
    val timetabled: Boolean get() = anyTrain != null || anyBus?.scheduled == true

    /** Seconds until its first vehicle leaves the stop or station walked to, and the walk there. */
    val boardsInSeconds: Float? get() = firstTrain?.departsInSeconds ?: anyBus?.boardingEtaSeconds
    private val firstWalkMetres: Float get() = firstTrain?.walkingMetres ?: anyBus?.walkingMetres ?: 0f

    /** Whole minutes the rider can stay where they are; what follows, they are on their way. */
    fun leaveInMinutes(): Int {
        val bus = anyBus.takeIf { firstTrain == null }
        val seconds = if (bus != null && live) JourneySteps.leaveInSeconds(bus) else leaveOffset(this.bus, mixed, train)
        return (seconds / 60f).toInt().coerceAtLeast(0)
    }

    /** From setting off to getting there. */
    fun travelSeconds(): Float = totalSeconds - leaveInMinutes() * 60f

    fun legs(): List<Leg> = buildList {
        fun walk(metres: Float) { if (metres >= JourneySteps.MIN_WALK_METRES) add(Leg(StepKind.WALK, metres = metres)) }
        fun rail(ride: ScheduledTrainJourney) = add(if (ride.isMetro) Leg(StepKind.METRO, ride.number)
            else Leg(StepKind.TRAIN, "${JourneySteps.trainCategory(ride.category)} ${ride.number}"))
        fun bus(ride: JourneyChoice) {
            walk(ride.walkingMetres)
            add(Leg(StepKind.BUS, ride.pattern.route))
            ride.secondLeg?.let {
                walk(ride.transferWalkMetres)
                add(Leg(StepKind.BUS, it.pattern.route))
            }
            walk(ride.destinationWalkMetres)
        }
        fun train(ride: ScheduledTrainJourney) {
            walk(ride.walkingMetres)
            rail(ride)
            walk(ride.destinationWalkMetres)
        }
        when {
            mixed != null && mixed.busFirst -> { bus(mixed.bus); train(mixed.train) }
            mixed != null -> { train(mixed.train); bus(mixed.bus) }
            train != null -> train(train)
            bus != null -> bus(bus)
        }
    }

    /** The lines it takes and the first bus on them, to know it again on a rebuilt screen. */
    fun signature(): String = legs().mapNotNull { it.line }.joinToString(",") + "|" + anyBus?.vehicle?.id.orEmpty()

    /**
     * Whether [other], from another plan, is a ride on the same vehicles. A bus out of the timetable has no
     * number that lasts from one plan to the next: it goes by when it is due.
     */
    fun sameRide(other: Trip): Boolean = ride() == other.ride()

    private fun ride(): List<Any?> {
        val bus = anyBus
        val due = if (bus?.scheduled == true) from?.plusSeconds(bus.boardingEtaSeconds.toLong() + 30)?.withSecond(0)?.withNano(0) else null
        return listOf(if (due == null) bus?.vehicle?.id else bus?.pattern?.id, due,
            if (due == null) bus?.secondLeg?.vehicle?.id else bus?.secondLeg?.pattern?.id,
            anyTrain?.number, anyTrain?.boardAt?.id, anyTrain?.departureSeconds)
    }

    /** Moves its times on by [elapsedSeconds], or takes them afresh from the buses' newest positions. */
    fun moved(elapsedSeconds: Float, tracked: List<TrackedVehicle>? = null): Moved {
        var gone = false
        var changeLost = false
        val trip = when {
            mixed != null -> LiveTimes.mixed(mixed, elapsedSeconds, tracked).let {
                changeLost = it.changeLost
                copy(mixed = it.journey)
            }
            train != null -> copy(train = LiveTimes.train(train, elapsedSeconds))
            bus != null -> LiveTimes.bus(bus, elapsedSeconds, tracked).let {
                changeLost = it.changeLost
                gone = it.firstBusGone
                copy(bus = it.journey)
            }
            else -> return Moved(this, changeLost = false, lost = false)
        }
        val boardsIn = trip.boardsInSeconds ?: 0f
        return Moved(trip, changeLost,
            changeLost || gone || boardsIn <= 0f || DepartureTiming.outOfReach(boardsIn, trip.firstWalkMetres))
    }

    /** The trip with its first walk measured again, by [metresTo] a stop. */
    fun withFirstWalk(metresTo: (Double, Double) -> Float): Trip {
        fun JourneyChoice.again() = copy(walkingMetres = metresTo(boardAt.latitude, boardAt.longitude))
        fun ScheduledTrainJourney.again() = copy(walkingMetres = metresTo(boardAt.latitude, boardAt.longitude))
        return when {
            mixed != null -> copy(mixed = if (mixed.busFirst) mixed.copy(bus = mixed.bus.again())
                else mixed.copy(train = mixed.train.again()))
            else -> copy(bus = bus?.again(), train = train?.again())
        }
    }
}

/** What one trip has over all the others in the list. */
internal enum class TripTag { FASTEST, LEAST_WALKING }

internal object Trips {
    private const val CLEARLY_SOONER_SECONDS = 60f
    private const val CLEARLY_LESS_WALKING_METRES = 150f
    private const val A_LITTLE_LATER_MINUTES = 10
    // Some eight minutes on foot: more than that is a price for not changing.
    private const val A_LOT_MORE_WALKING_METRES = 600f

    /**
     * [rides] without the changes for nothing: those where a ride with fewer vehicles gets there as soon,
     * without walking more, and leaves no earlier or is on the same line anyway. The search counts seconds and metres; nobody else does.
     */
    fun withoutDetours(rides: List<Trip>): List<Trip> = rides.filter { trip ->
        rides.none { other ->
            other.rides < trip.rides && other.totalSeconds <= trip.totalSeconds + CLEARLY_SOONER_SECONDS &&
                other.walkingMetres <= trip.walkingMetres + CLEARLY_LESS_WALKING_METRES &&
                (other.leaveInMinutes() >= trip.leaveInMinutes() || longWayRound(trip, other))
        }
    }

    /** Whether [trip] only takes longer to get on a line of [other], for setting off a few minutes later. */
    private fun longWayRound(trip: Trip, other: Trip): Boolean =
        trip.travelSeconds() > other.travelSeconds() + CLEARLY_SOONER_SECONDS &&
            trip.leaveInMinutes() - other.leaveInMinutes() <= A_LITTLE_LATER_MINUTES &&
            trip.legs().any { leg -> leg.line != null && other.legs().any { it.line == leg.line && it.kind == leg.kind } }

    /**
     * [rides] in the order given, but one that gets there at the same time as another, leaving no earlier and
     * with fewer changes, goes ahead of it, unless it takes a lot more walking.
     */
    fun simplerFirst(rides: List<Trip>): List<Trip> = rides.fold(emptyList()) { ordered, trip ->
        val at = ordered.indexOfFirst { other ->
            trip.rides < other.rides && trip.totalSeconds <= other.totalSeconds + CLEARLY_SOONER_SECONDS &&
                trip.leaveInMinutes() >= other.leaveInMinutes() &&
                trip.walkingMetres <= other.walkingMetres + A_LOT_MORE_WALKING_METRES
        }
        if (at < 0) ordered + trip else ordered.take(at) + trip + ordered.drop(at)
    }

    /**
     * [rides] in the order given, with the walk among them: first when no ride gets there sooner, otherwise
     * last, and left out when it is longer than [longestWalk] while there is something to ride. A ride
     * slower than a walk worth listing is dropped, unless [keepSlower]: the rider asked to walk less. With [ahead]
     * the wait before setting off does not count: that is time the rider has for themselves.
     */
    fun withWalk(rides: List<Trip>, walkSeconds: Float, longestWalk: Float, ahead: Boolean,
        keepSlower: Boolean = false): List<Trip> {
        val walk = Trip()
        if (rides.isEmpty()) return listOf(walk)
        if (walkSeconds > longestWalk) return rides
        fun Trip.seconds() = if (ahead) travelSeconds() else totalSeconds
        val quicker = rides.filter { it.seconds() <= walkSeconds }
        val kept = if (keepSlower) rides else quicker
        return if (quicker.isEmpty()) listOf(walk) + kept else kept + walk
    }

    /** The tag of each of [trips], or null: only a clear advantage is one, and only among rides. */
    fun tags(trips: List<Trip>, walkSeconds: Float): List<TripTag?> {
        val rides = trips.filter { !it.onFoot }
        fun ahead(margin: Float, of: (Trip) -> Float): Trip? {
            val sorted = rides.sortedBy(of)
            return sorted.firstOrNull()?.takeIf { sorted.size > 1 && of(sorted[1]) - of(it) >= margin }
        }
        val fastest = ahead(CLEARLY_SOONER_SECONDS) { it.totalSeconds }
            ?.takeIf { trips.none(Trip::onFoot) || it.totalSeconds < walkSeconds }
        val leastWalking = ahead(CLEARLY_LESS_WALKING_METRES) { it.walkingMetres }
        return trips.map {
            when {
                it === fastest -> TripTag.FASTEST
                it === leastWalking -> TripTag.LEAST_WALKING
                else -> null
            }
        }
    }
}
