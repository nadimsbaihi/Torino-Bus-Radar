package it.mato.livebus

import org.osmdroid.util.GeoPoint

data class TransitStop(
    val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    /** The number on the stop's sign ("3204"); empty when the index does not say. */
    val code: String = ""
)

data class TransitPattern(
    val id: String,
    val routeId: String,
    val route: String,
    val headsign: String,
    val directionId: String,
    val tripIds: Set<String>,
    val stops: List<TransitStop>,
    // The road line the buses follow; null for an index without geometry.
    val shape: RouteShape? = null,
    // What the same bus usually does after this pattern; null when the timetable does not say.
    val next: PatternSuccessor? = null,
    // Trips of this pattern that are the last of a bus's duty: the depot comes after them.
    val lastTripIds: Set<String> = emptySet(),
    // The timetable's services this pattern runs in; empty when the index does not say.
    val serviceIds: Set<String> = emptySet()
)

/**
 * The pattern a bus runs after finishing another one (typically the line the other way, from the
 * same terminus), the usual wait before it, and the trips of the first pattern that do continue.
 */
class PatternSuccessor(
    val patternId: String,
    val waitSeconds: Int,
    val tripIds: Set<String>
)

/** A bus standing at the end of its line between two runs, due to set off in [departsInSeconds]. */
data class Layover(val terminus: TransitStop, val departsInSeconds: Float)

/** A bus still on its previous run, planned as the next one: it reaches the start in [departsInSeconds]. */
data class Turnaround(
    val previousPatternId: String,
    val departsInSeconds: Float,
    val plannedAtMillis: Long = System.currentTimeMillis()
) {
    /** Whether the bus has had its time (plus [graceMillis]) to start the run it was planned for. */
    fun overdue(nowMillis: Long, graceMillis: Long) =
        nowMillis > plannedAtMillis + (departsInSeconds * 1000).toLong() + graceMillis
}

/** What a highlighted bus has driven and has yet to drive, split at the bus. */
class BusCourse(
    val passed: List<GeoPoint>,
    val ahead: List<GeoPoint>,
    val passedStops: List<TransitStop>,
    val aheadStops: List<TransitStop>
)

data class JourneyChoice(
    val pattern: TransitPattern,
    val vehicle: LiveVehicle,
    val boardAt: TransitStop,
    val boardStopIndex: Int,
    val destination: TransitStop,
    val vehicleDistanceMetres: Float,
    val walkingMetres: Float,
    val stopCount: Int,
    val destinationWalkMetres: Float,
    val finalLatitude: Double,
    val finalLongitude: Double,
    val boardingEtaSeconds: Float = 0f,
    val estimatedTotalSeconds: Float = 0f,
    val secondLeg: JourneyLeg? = null,
    val transferAt: TransitStop? = null,
    val transferWalkMetres: Float = 0f,
    val turnaround: Turnaround? = null,
    // Chance (0 to 1) of getting to the boarding stop in time, and of making the change.
    val boardingChance: Float = 1f,
    val transferChance: Float = 1f,
    val backup: BackupBus? = null
) {
    val totalWalkingMetres: Float get() = walkingMetres + transferWalkMetres + destinationWalkMetres
    // By the timetable: no live position says anything of a bus in it.
    val scheduled: Boolean get() = BusTimetable.isRun(vehicle.id) || secondLeg?.let { BusTimetable.isRun(it.vehicle.id) } == true
    /** Seconds until the rider gets off the first bus. */
    val firstExitSeconds: Float get() = secondLeg?.let { leg ->
        leg.boardingEtaSeconds - leg.waitSeconds - transferWalkMetres / DepartureTiming.WALK_METRES_PER_SECOND
    } ?: (estimatedTotalSeconds - destinationWalkMetres / DepartureTiming.WALK_METRES_PER_SECOND)
    // A bus about to turn around still carries the trip it is finishing, not this one.
    val directionEstimated: Boolean get() =
        (turnaround == null && vehicle.tripId !in pattern.tripIds) ||
            secondLeg?.let { !it.turnaround && it.vehicle.tripId !in it.pattern.tripIds } == true
}

data class JourneyLeg(
    val pattern: TransitPattern,
    val vehicle: LiveVehicle,
    val boardAt: TransitStop,
    val exitAt: TransitStop,
    val stopCount: Int,
    val turnaround: Boolean = false,
    // When this bus reaches [boardAt], in seconds from now, and how long the rider waits there for it.
    val boardingEtaSeconds: Float = 0f,
    val waitSeconds: Float = 0f
)

/** A live vehicle matched to a pattern, with its arrival time at every stop still ahead of it. */
class TrackedVehicle internal constructor(
    val vehicle: LiveVehicle,
    val pattern: TransitPattern,
    val progress: Int,
    // Seconds from now until the vehicle reaches stop i; only meaningful for i > progress.
    internal val arrivalSeconds: FloatArray,
    // Set when this is the run the bus will start after the one it is on (progress is then -1).
    val turnaround: Turnaround? = null,
    // Metres of road per second this vehicle's line is expected to run at, between stops.
    val speed: Float = SpeedEstimator.DEFAULT_METRES_PER_SECOND,
    // How old the position the estimates start from was, in seconds.
    val positionAgeSeconds: Float = 0f,
    // Set for a run known from the timetable alone (see [BusTimetable]).
    val scheduled: Boolean = false
) {
    /** How uncertain an arrival [etaSeconds] from now is, as a standard deviation in seconds. */
    fun arrivalSigma(etaSeconds: Float) = if (scheduled) Reliability.SCHEDULE_SECONDS else Reliability.arrivalSigma(etaSeconds, positionAgeSeconds,
        if (turnaround != null) Reliability.TURNAROUND_EXTRA_SECONDS else 0f)
}

/** The next bus that would do the same job, for a rider who misses the one planned. */
data class BackupBus(val route: String, val vehicle: LiveVehicle, val etaSeconds: Float)
