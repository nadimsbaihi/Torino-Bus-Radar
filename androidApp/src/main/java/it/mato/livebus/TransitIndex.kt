package it.mato.livebus

import android.location.Location
import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.osmdroid.util.GeoPoint
import kotlin.math.abs
import kotlin.math.cos

class TransitIndex private constructor(val patterns: List<TransitPattern>) {
    // The routes the timetable runs with trams (GTFS route_type 0); every other route is a bus.
    private var tramRoutes: Set<String> = emptySet()
    internal val patternsByTripId: Map<String, TransitPattern> by lazy {
        buildMap {
            patterns.forEach { pattern ->
                pattern.tripIds.forEach { tripId -> put(tripId, pattern) }
            }
        }
    }
    internal val patternsByRoute by lazy { patterns.groupBy { it.routeId } }
    // Static geometry is computed once, independently of live vehicle pairs.
    internal val cumulativeDistances by lazy {
        patterns.associate { pattern ->
            val distances = FloatArray(pattern.stops.size)
            for (index in 1 until distances.size) {
                distances[index] = distances[index - 1] +
                    distanceBetweenStops(pattern.stops[index - 1], pattern.stops[index])
            }
            pattern.id to distances
        }
    }
    internal val segmentBearings by lazy {
        patterns.associate { pattern ->
            pattern.id to DoubleArray((pattern.stops.size - 1).coerceAtLeast(0)) { index ->
                bearingBetween(pattern.stops[index], pattern.stops[index + 1])
            }
        }
    }
    private val transferStops by lazy {
        val stops = patterns.flatMap { it.stops }.distinctBy { it.id }.sortedBy { it.latitude }
        val neighbours = mutableMapOf<String, List<Pair<String, Float>>>()
        var lower = 0
        var upper = 0
        val latitudeRange = MAX_TRANSFER_WALK / 110_000.0
        for (stop in stops) {
            while (lower < stops.size && stops[lower].latitude < stop.latitude - latitudeRange) lower++
            while (upper < stops.size && stops[upper].latitude <= stop.latitude + latitudeRange) upper++
            val longitudeRange = latitudeRange / cos(Math.toRadians(stop.latitude)).coerceAtLeast(0.01)
            neighbours[stop.id] = (lower until upper).mapNotNull { index ->
                val other = stops[index]
                if (abs(other.longitude - stop.longitude) > longitudeRange) null
                else distanceBetweenStops(stop, other).takeIf { it <= MAX_TRANSFER_WALK }
                    ?.let { other.id to it }
            }
        }
        neighbours
    }
    /** What buses have been seen doing; the planner's speed for a line comes from here. */
    var speeds = SpeedEstimator()
    var waits = TerminusWaits()

    // The dates (yyyyMMdd) each service runs on, holidays included; empty for an index without them.
    internal var serviceDates: Map<String, Set<String>> = emptyMap()
    // The last fix of each vehicle on its trip, to measure how far it got between two feeds.
    private val speedFixes = HashMap<String, SpeedSampler.Fix>()
    internal val tracker = VehicleTracker(this)

    /** Stops within [MAX_TRANSFER_WALK] (straight line) of a stop, with the distance, the stop itself included. */
    internal fun transferNeighbours(stopId: String): List<Pair<String, Float>> =
        transferStops[stopId].orEmpty()

    val destinationNames: List<String> = patterns
        .flatMap { it.stops }
        .map { cleanStopName(it.name) }
        .distinct()
        .sorted()

    fun patternsForRoute(route: String) = patterns.filter { it.route == route }

    private val routeNames by lazy { patterns.associate { it.routeId to it.route } }

    private data class LastTrip(val tripId: String, val routeId: String, val timestampSeconds: Long)
    private data class FinishedDuty(val routeId: String, val timestampSeconds: Long)
    private data class LayoverRecord(val stopId: String, val sinceSeconds: Long, val lastTimestampSeconds: Long,
        // The run it waits for and where it stands; whether it was seen getting there.
        val departingPatternId: String, val latitude: Double, val longitude: Double, val arrivalSeen: Boolean)

    private val dutyEndTrips by lazy { patterns.flatMapTo(HashSet()) { it.lastTripIds } }
    // The last scheduled trip each bus was seen on, and the buses that finished their duty on it.
    private val lastTripOf = HashMap<String, LastTrip>()
    private val finishedVehicles = HashMap<String, FinishedDuty>()

    /**
     * The vehicles that carry passengers or are about to. A bus heading for the depot, or out of
     * it, still reports its line, so left in it would be drawn and planned as a bus on that line.
     *
     * Only a vehicle the feed gives no trip at all can be dropped, and for one of two reasons: it
     * finished the last trip of its duty (the index says which they are) and has not been given
     * another since, or it is nowhere near the line it names. A bus that is merely between two
     * trips, waiting at its terminus, stays. Call it with every feed: it remembers what each bus
     * was last seen doing.
     *
     * A bus known only from the trip updates is placed on its route here (see [placeOnRoute]), or
     * dropped when its trip is not in the index.
     */
    @Synchronized
    fun inService(vehicles: List<LiveVehicle>): List<LiveVehicle> = vehicles.mapNotNull(::placeOnRoute).filter { vehicle ->
        val tripId = vehicle.tripId
        if (tripId != null) {
            finishedVehicles.remove(vehicle.id)
            if (tripId in patternsByTripId) {
                val previous = lastTripOf[vehicle.id]
                if (previous == null || vehicle.timestampSeconds >= previous.timestampSeconds) {
                    lastTripOf[vehicle.id] = LastTrip(tripId, vehicle.routeId, vehicle.timestampSeconds)
                }
            }
            return@filter true
        }
        val finished = finishedVehicles[vehicle.id]
        if (finished != null) {
            if (finished.routeId == vehicle.routeId &&
                vehicle.timestampSeconds - finished.timestampSeconds in 0..DUTY_END_MEMORY_SECONDS) {
                return@filter false
            }
            if (vehicle.timestampSeconds >= finished.timestampSeconds) finishedVehicles.remove(vehicle.id)
        }
        if (hasFinishedItsDuty(vehicle)) {
            finishedVehicles[vehicle.id] = FinishedDuty(vehicle.routeId, vehicle.timestampSeconds)
            return@filter false
        }
        !isOffItsLine(vehicle)
    }

    /**
     * Whether the bundled timetable looks out of date: GTT publishes new trip IDs with each GTFS
     * release, so a feed full of trips the index has never heard of means the app needs updating.
     * A handful of strangers (extra runs) is normal; too few buses says nothing either way.
     */
    fun looksOutOfDate(vehicles: List<LiveVehicle>): Boolean {
        val withTrips = vehicles.filter { it.tripId != null }
        if (withTrips.size < STALE_MIN_VEHICLES) return false
        val known = withTrips.count { it.tripId in patternsByTripId }
        return known < withTrips.size * STALE_MAX_KNOWN_SHARE
    }

    /**
     * Where a bus with no position most likely is: halfway along the road from the stop its trip
     * last served to the one it is heading for, facing the way the road runs. A bus with a real
     * position is returned as it is.
     */
    internal fun placeOnRoute(vehicle: LiveVehicle): LiveVehicle? {
        val sequence = vehicle.nextStopSequence ?: return vehicle
        val pattern = patternsByTripId[vehicle.tripId ?: return null] ?: return null
        // Stop numbers count from 1 along the trip, as the pattern's stops do from 0.
        val next = sequence - 1
        if (next !in 1..pattern.stops.lastIndex) return null
        val shape = pattern.shape
        val alignment = tracker.alignmentOf(pattern)
        val placed = if (shape != null && alignment != null) {
            val middle = (alignment.chainages[next - 1] + alignment.chainages[next]) / 2
            val point = shape.pointAt(middle)
            Triple(point.latitude, point.longitude, shape.bearingAt(middle))
        } else {
            val from = pattern.stops[next - 1]
            val to = pattern.stops[next]
            Triple((from.latitude + to.latitude) / 2, (from.longitude + to.longitude) / 2,
                bearingBetween(from, to).toFloat())
        }
        return vehicle.copy(routeId = pattern.routeId, latitude = placed.first, longitude = placed.second,
            bearing = placed.third)
    }

    private fun hasFinishedItsDuty(vehicle: LiveVehicle): Boolean {
        val last = lastTripOf[vehicle.id] ?: return false
        if (last.routeId != vehicle.routeId ||
            vehicle.timestampSeconds - last.timestampSeconds !in 0..DUTY_END_MEMORY_SECONDS) return false
        if (last.tripId !in dutyEndTrips) return false
        // A trip ID that goes missing halfway along the last trip is the feed stuttering, not the
        // end: only a bus near where that trip finishes has finished.
        val terminus = patternsByTripId[last.tripId]?.stops?.lastOrNull() ?: return false
        return stopDistance(vehicle.latitude, vehicle.longitude, terminus) <= DUTY_END_RADIUS_METRES
    }

    private fun isOffItsLine(vehicle: LiveVehicle): Boolean {
        // A line the index does not know says nothing about where the bus should be.
        val candidates = patternsByRoute[vehicle.routeId] ?: return false
        return candidates.none { metresFromLine(vehicle, it) <= OFF_LINE_METRES }
    }

    private fun metresFromLine(vehicle: LiveVehicle, pattern: TransitPattern): Double {
        val shape = pattern.shape
        if (shape != null) {
            return shape.nearest(vehicle.latitude, vehicle.longitude, 0.0, shape.lengthMetres)?.distance
                ?: Double.MAX_VALUE
        }
        return (0 until pattern.stops.size - 1).minOfOrNull {
            distanceToSegment(vehicle.latitude, vehicle.longitude, pattern.stops[it], pattern.stops[it + 1])
        } ?: Double.MAX_VALUE
    }

    /**
     * The name riders see on a line, straight from the feed: "13" and "13+", "59" and "59/", "10"
     * and "10N" are different lines. Null for a route the index does not know.
     */
    fun routeName(routeId: String): String? = routeNames[routeId.removePrefix("gtt:")]

    /** True when [routeId] is a tram line, which the map draws apart from the buses. */
    fun isTram(routeId: String): Boolean = routeId.removePrefix("gtt:") in tramRoutes

    /**
     * True when [vehicle] is a tram: by its fleet number when that says (see [TramFleet]), so a
     * replacement bus on a tram line is a bus; otherwise by its line.
     */
    fun isTram(vehicle: LiveVehicle): Boolean = TramFleet.isTram(vehicle.id) ?: isTram(vehicle.routeId)

    /**
     * Matches every vehicle to a pattern and precomputes when it reaches each stop ahead.
     * Planning several journeys on one feed snapshot can share the result.
     */
    suspend fun trackVehicles(
        vehicles: List<LiveVehicle>,
        nowSeconds: Long = System.currentTimeMillis() / 1000
    ): List<TrackedVehicle> {
        val context = currentCoroutineContext()
        val running = vehicles.mapNotNull { vehicle ->
            context.ensureActive()
            val pattern = matchDirection(vehicle) ?: return@mapNotNull null
            val progress = tracker.progressIndex(vehicle, pattern) ?: return@mapNotNull null
            val position = routePosition(vehicle, pattern, progress)
            learnSpeed(vehicle, pattern, progress, position)
            // Every feed, so the wait at a terminus is timed from when the bus got there.
            layover(vehicle, pattern, progress, nowSeconds)
            val speed = speedOf(pattern, nowSeconds)
            TrackedVehicle(vehicle, pattern, progress,
                arrivalSeconds(vehicle, pattern, progress, nowSeconds, speed, position), speed = speed,
                // A place estimated halfway between two stops is about as uncertain as a fix a minute old.
                positionAgeSeconds = vehicle.ageSecondsAt(nowSeconds).toFloat() +
                    if (vehicle.estimated) ESTIMATED_PLACE_AGE_SECONDS else 0f)
        }
        return running + running.mapNotNull { turnaroundOf(it, nowSeconds) }
    }

    /** The speed to plan [pattern]'s buses with at [nowSeconds]. */
    fun speedOf(pattern: TransitPattern, nowSeconds: Long): Float =
        speeds.speed(pattern.routeId, SpeedBucket.at(nowSeconds), Math.floorDiv(nowSeconds, SECONDS_PER_DAY))

    /**
     * Compares where the vehicle is now with where it was at the previous feed, and teaches the
     * speed model what that says about the pace of its line. Only buses on a trip the timetable
     * knows count: for a guessed line the position along it is too uncertain to measure.
     */
    private fun learnSpeed(
        vehicle: LiveVehicle,
        pattern: TransitPattern,
        progress: Int,
        position: RoutePosition
    ) {
        // An estimated place jumps from stop to stop; it says nothing about how fast the bus goes.
        if (vehicle.estimated || exactTripPattern(vehicle)?.id != pattern.id) {
            synchronized(speedFixes) { speedFixes.remove(vehicle.id) }
            return
        }
        val fix = SpeedSampler.Fix(vehicle.timestampSeconds, pattern.id,
            position.alongMetres, progress + 1, position.offLineMetres)
        val previous = synchronized(speedFixes) {
            val old = speedFixes[vehicle.id]
            // The same feed is tracked several times (map, planner, alerts); count each fix once.
            if (old != null && vehicle.timestampSeconds <= old.timestampSeconds) return
            if (speedFixes.size > MAX_SPEED_FIXES) speedFixes.clear()
            speedFixes[vehicle.id] = fix
            old
        } ?: return
        val sample = SpeedSampler.sample(previous, fix, DWELL_SECONDS_PER_STOP) ?: return
        speeds.observe(pattern.routeId, SpeedBucket.at(vehicle.timestampSeconds),
            Math.floorDiv(vehicle.timestampSeconds, SECONDS_PER_DAY), sample)
    }

    /**
     * Where a vehicle is on its line: metres of road from the first stop, how far the vehicle is
     * from the line, and the metres of road still to drive to the next stop. Along the shape when
     * the pattern has a usable one; otherwise along the straight lines between stops, scaled by the
     * usual circuity.
     */
    private class RoutePosition(
        val alongMetres: Double,
        val offLineMetres: Double,
        val toNextStopMetres: Float
    )

    private fun routePosition(vehicle: LiveVehicle, pattern: TransitPattern, progress: Int): RoutePosition {
        val stops = pattern.stops
        val nextIndex = (progress + 1).coerceAtMost(stops.lastIndex)
        val straightToNext = stopDistance(vehicle.latitude, vehicle.longitude, stops[nextIndex])
        val shape = pattern.shape
        val alignment = tracker.alignmentOf(pattern)
        if (shape != null && alignment != null) {
            val fix = shape.nearest(vehicle.latitude, vehicle.longitude,
                alignment.chainages[(progress - 1).coerceAtLeast(0)],
                alignment.chainages[(progress + 2).coerceAtMost(stops.lastIndex)])
            if (fix != null && fix.distance <= VehicleTracker.OFF_ROUTE_METRES) {
                // Never shorter than the crow flies, whatever a shape or its alignment says.
                var toNext = (alignment.chainages[nextIndex] - fix.chainage).toFloat()
                // The bus is on the stretch into the next stop, so it cannot have more to drive than
                // that stretch (as capped for stop-to-stop distances), nor less than the crow flies.
                if (nextIndex > 0) {
                    val road = tracker.roadDistances(pattern)
                    toNext = minOf(toNext, road[nextIndex] - road[nextIndex - 1] + SEGMENT_SLACK_METRES)
                }
                toNext = maxOf(toNext, straightToNext)
                return RoutePosition(fix.chainage, fix.distance, toNext)
            }
        }
        // No usable shape, or off it: straight lines between stops.
        val from = stops[progress]
        val to = stops[nextIndex]
        val into = stopDistance(vehicle.latitude, vehicle.longitude, from)
            .coerceAtMost(distanceBetweenStops(from, to))
        val straight = cumulativeDistances.getValue(pattern.id)[progress] + into
        return RoutePosition((straight * VehicleTracker.ROUTE_CIRCUITY).toDouble(),
            distanceToSegment(vehicle.latitude, vehicle.longitude, from, to),
            straightToNext * VehicleTracker.ROUTE_CIRCUITY)
    }

    private val patternsById by lazy { patterns.associateBy { it.id } }

    // The usual wait at the start of a pattern: what the run before it says it waits there.
    private val waitBeforeStart: Map<String, Int> by lazy {
        patterns.mapNotNull { pattern -> pattern.next?.let { it.patternId to it.waitSeconds } }.toMap()
    }

    // Where and since when (by the feed's clock) each bus has stood at a terminus; dropped when it leaves.
    private val layoverSince = HashMap<String, LayoverRecord>()
    // When each bus was last seen away from a stand; guarded by layoverSince.
    private val lastMoving = HashMap<String, Long>()

    /** Whether [vehicle] stands at a terminus between two runs, and when it should set off again. */
    fun layoverOf(vehicle: LiveVehicle, nowSeconds: Long = System.currentTimeMillis() / 1000): Layover? {
        val pattern = matchDirection(vehicle) ?: return forgetLayover(vehicle)
        return layover(vehicle, pattern, tracker.progressIndex(vehicle, pattern), nowSeconds)
    }

    /**
     * A bus at the last stop of a run the timetable says continues, or at the first stop of its
     * next run before setting off, is waiting to start again. It should go once the wait usually
     * seen there has passed since it was first seen standing; a bus already there when the app
     * started is timed from then, so its wait is if anything overstated. One seen both arriving
     * and leaving adds how long it really stood to what is known of the terminus.
     */
    private fun layover(vehicle: LiveVehicle, pattern: TransitPattern, progress: Int?, nowSeconds: Long): Layover? {
        val last = pattern.stops.last()
        val first = pattern.stops.first()
        var terminus: TransitStop? = null
        var departing = ""
        var scheduled = 0
        if (progress != null && progress >= pattern.stops.lastIndex - 1 && isAt(vehicle, last)) {
            pattern.next?.takeIf { vehicle.tripId in it.tripIds }?.let {
                terminus = last
                departing = it.patternId
                scheduled = it.waitSeconds
            }
        } else if ((progress ?: -1) <= 0 && isAt(vehicle, first)) {
            waitBeforeStart[pattern.id]?.let {
                terminus = first
                departing = pattern.id
                scheduled = it
            }
        }
        val stop = terminus ?: return forgetLayover(vehicle)
        val since = synchronized(layoverSince) {
            val existing = layoverSince[vehicle.id]
            // The feed can name the next run while the bus has not moved: that is still the same stand.
            val standing = existing != null &&
                (existing.stopId == stop.id || metresFrom(existing, vehicle) <= AT_TERMINUS_METRES)
            when {
                existing != null && vehicle.timestampSeconds < existing.lastTimestampSeconds ->
                    if (standing) existing.sinceSeconds else vehicle.timestampSeconds
                standing -> {
                    layoverSince[vehicle.id] = existing!!.copy(stopId = stop.id,
                        lastTimestampSeconds = vehicle.timestampSeconds)
                    existing.sinceSeconds
                }
                else -> vehicle.timestampSeconds.also {
                    val moving = lastMoving.remove(vehicle.id)
                    layoverSince[vehicle.id] = LayoverRecord(stop.id, it, it, departing, vehicle.latitude,
                        vehicle.longitude, arrivalSeen = moving != null && it - moving in 0..MAX_FIX_GAP_SECONDS)
                }
            }
        }
        val wait = waits.wait(departing, vehicle.id, scheduled, nowSeconds)
        val left = maxOf(wait, MIN_TURNAROUND_SECONDS) - (nowSeconds - since)
        return Layover(stop, left.coerceAtLeast(0).toFloat())
    }

    private fun forgetLayover(vehicle: LiveVehicle): Layover? {
        synchronized(layoverSince) {
            val existing = layoverSince[vehicle.id]
            if (existing == null) {
                lastMoving[vehicle.id] = vehicle.timestampSeconds
            } else if (vehicle.timestampSeconds >= existing.lastTimestampSeconds &&
                // Nearer than this it may only be its position wandering in the bay.
                metresFrom(existing, vehicle) > LEFT_TERMINUS_METRES) {
                layoverSince.remove(vehicle.id)
                lastMoving[vehicle.id] = vehicle.timestampSeconds
                val gap = vehicle.timestampSeconds - existing.lastTimestampSeconds
                if (existing.arrivalSeen && gap <= MAX_FIX_GAP_SECONDS) {
                    // It left some time between the two fixes.
                    waits.observe(existing.departingPatternId, vehicle.id,
                        existing.lastTimestampSeconds + gap / 2 - existing.sinceSeconds, vehicle.timestampSeconds)
                }
            }
        }
        return null
    }

    private fun metresFrom(record: LayoverRecord, vehicle: LiveVehicle): Float {
        val result = FloatArray(1)
        Location.distanceBetween(record.latitude, record.longitude, vehicle.latitude, vehicle.longitude, result)
        return result[0]
    }

    private fun isAt(vehicle: LiveVehicle, stop: TransitStop) =
        stopDistance(vehicle.latitude, vehicle.longitude, stop) <= AT_TERMINUS_METRES

    /**
     * A bus nearing the end of its line will, on most trips, set off again the other way after a
     * short wait. Until then it is not on that run, but it is a bus that is coming, and when
     * nothing else is running that way it may be the only one.
     */
    private fun turnaroundOf(current: TrackedVehicle, nowSeconds: Long): TrackedVehicle? {
        if (current.turnaround != null) return null
        val successor = current.pattern.next ?: return null
        // Only a trip the timetable says continues; the last run of a bus's day goes to the depot.
        if (current.vehicle.tripId !in successor.tripIds) return null
        val next = patternsById[successor.patternId] ?: return null
        val toTerminus = current.arrivalSeconds[current.pattern.stops.lastIndex].coerceAtLeast(0f)
        if (toTerminus > MAX_TURNAROUND_LOOKAHEAD_SECONDS) return null
        // A bus already standing at the terminus has done some of its wait.
        val terminusId = current.pattern.stops.last().id
        val waited = synchronized(layoverSince) {
            layoverSince[current.vehicle.id]?.takeIf { it.stopId == terminusId }?.let { nowSeconds - it.sinceSeconds }
        } ?: 0L
        val usual = waits.wait(next.id, current.vehicle.id, successor.waitSeconds, nowSeconds)
        val wait = (maxOf(usual, MIN_TURNAROUND_SECONDS) - waited).coerceAtLeast(0)
        val departs = toTerminus + wait + TURNAROUND_BUFFER_SECONDS
        val speed = speedOf(next, nowSeconds)
        val arrivals = FloatArray(next.stops.size) { index ->
            departs + routeDistance(next, 0, index) / speed + index * DWELL_SECONDS_PER_STOP
        }
        return TrackedVehicle(current.vehicle, next, -1, arrivals,
            Turnaround(current.pattern.id, departs), speed, current.positionAgeSeconds)
    }

    /**
     * The best journey by live buses alone: one bus, or two with a change. This is the
     * [JourneyPlanner] round search restricted to buses, so the rider and the alert service see
     * what the full planner would find without trains.
     */
    suspend fun planLiveJourney(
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
        val options = JourneyPlanner(this, null).plan(JourneyQuery(
            latitude, longitude, destinationLatitude, destinationLongitude, vehicles,
            walkFromOrigin, walkFromDestination, walkBetweenStops, walkingPreference,
            earliestStartSeconds = earliestStartSeconds,
            maxDestinationWalkMetres = maxDestinationWalkMetres,
            maxVehicles = if (directOnly) 1 else 2,
            tracked = tracked), onDirectJourney)
        return options.firstOrNull()?.bus
    }

    /**
     * Adds the next bus to the journey: the first other vehicle that gets to the same boarding stop
     * (on this line or another that serves both that stop and where the first bus is left) after
     * the planned one, and that the rider could still walk to in time.
     */
    internal fun withBackup(
        choice: JourneyChoice,
        fleet: List<TrackedVehicle>,
        freeAtSeconds: Float,
        walkMetres: Float
    ): JourneyChoice {
        val exit = choice.transferAt ?: choice.destination
        val walkSeconds = walkMetres / WALKING_METRES_PER_SECOND
        var next: BackupBus? = null
        for (other in fleet) {
            if (other.vehicle.id == choice.vehicle.id) continue
            val stops = other.pattern.stops
            val boardIndex = (other.progress + 1 until stops.size).firstOrNull { stops[it].id == choice.boardAt.id }
                ?: continue
            val eta = other.arrivalSeconds[boardIndex]
            if (eta <= choice.boardingEtaSeconds + MIN_BACKUP_GAP_SECONDS ||
                !canCatch(freeAtSeconds, walkSeconds, eta) ||
                (boardIndex + 1 until stops.size).none { stops[it].id == exit.id }) continue
            if (next == null || eta < next.etaSeconds) next = BackupBus(other.pattern.route, other.vehicle, eta)
        }
        return if (next == null) choice else choice.copy(backup = next)
    }

    /**
     * Whether someone free from [freeAtSeconds] who walks for [walkSeconds] gets to the stop
     * before the bus. The walk gets some slack (nobody keeps an exact pace); standing at the
     * stop needs none.
     */
    internal fun canCatch(
        freeAtSeconds: Float,
        walkSeconds: Float,
        busSeconds: Float,
        marginSeconds: Float = 0f
    ) = freeAtSeconds + walkSeconds * (1f + WALK_SLACK) + marginSeconds <= busSeconds

    private fun arrivalSeconds(
        vehicle: LiveVehicle,
        pattern: TransitPattern,
        progressIndex: Int,
        nowSeconds: Long,
        speed: Float,
        position: RoutePosition
    ): FloatArray {
        val stops = pattern.stops
        val arrivals = FloatArray(stops.size)
        val nextIndex = (progressIndex + 1).coerceAtMost(stops.lastIndex)
        val vehicleToNext = position.toNextStopMetres
        // The position is old: the bus has been driving towards the stop since it was recorded.
        val age = vehicle.ageSecondsAt(nowSeconds)
        for (index in nextIndex until stops.size) {
            arrivals[index] = (vehicleToNext + routeDistance(pattern, nextIndex, index)) /
                speed + (index - nextIndex) * DWELL_SECONDS_PER_STOP - age
        }
        return arrivals
    }

    internal fun routeDistance(pattern: TransitPattern, fromIndex: Int, toIndex: Int): Float =
        tracker.routeDistance(pattern, fromIndex, toIndex)

    fun routeMetresToStop(vehicle: LiveVehicle, pattern: TransitPattern, stopId: String): Float? =
        tracker.routeMetresToStop(vehicle, pattern, stopId)

    fun matchDirection(vehicle: LiveVehicle): TransitPattern? =
        tracker.matchDirection(vehicle)

    fun displayHeading(vehicle: LiveVehicle): Float? =
        tracker.displayHeading(vehicle)

    fun courseOf(vehicle: LiveVehicle, pattern: TransitPattern): BusCourse? =
        tracker.courseOf(vehicle, pattern)

    fun pathBetween(pattern: TransitPattern, from: Int, to: Int): List<GeoPoint> =
        tracker.pathBetween(pattern, from, to)

    fun pathAlongRoute(route: String, fromStopId: String, toStopId: String): List<GeoPoint>? =
        tracker.pathAlongRoute(route, fromStopId, toStopId)

    fun progressOf(vehicle: LiveVehicle, pattern: TransitPattern): Int? =
        tracker.progressOf(vehicle, pattern)

    fun isBoardingStopAhead(vehicle: LiveVehicle, pattern: TransitPattern, stopId: String): Boolean =
        tracker.isBoardingStopAhead(vehicle, pattern, stopId)

    fun isStopIndexAhead(vehicle: LiveVehicle, pattern: TransitPattern, stopIndex: Int): Boolean =
        tracker.isStopIndexAhead(vehicle, pattern, stopIndex)

    fun exactTripPattern(vehicle: LiveVehicle): TransitPattern? =
        tracker.exactTripPattern(vehicle)

    companion object {
        private const val ESTIMATED_PLACE_AGE_SECONDS = 60f
        const val ASSET = "transit_index.json"
        /** The index layout this app reads; the data feed only offers an index in a layout it knows. */
        const val SCHEMA = 6

        internal fun create(
            patterns: List<TransitPattern>,
            trams: Set<String>,
            speeds: SpeedEstimator,
            waits: TerminusWaits,
            serviceDates: Map<String, Set<String>>
        ): TransitIndex = TransitIndex(patterns).also {
            it.tramRoutes = trams
            it.speeds = speeds
            it.waits = waits
            it.serviceDates = serviceDates
        }

        /** The downloaded timetable when there is a sound one, else the one bundled with the app. */
        fun load(context: Context): TransitIndex =
            DataFiles.load(context, ASSET) { parse(context, it) }

        /** Reads an index; throws when the text is not a usable index in this layout. */
        fun parse(context: Context, json: String): TransitIndex =
            parseTransitIndex(context, json)

        fun cleanStopName(value: String) = cleanTransitStopName(value)

        internal fun readableCase(name: String): String = readableTransitCase(name)

        internal const val MAX_TRANSFER_WALK = 350f
        internal const val WALKING_METRES_PER_SECOND = 1.2f
        internal const val DWELL_SECONDS_PER_STOP = 18f
        internal const val TRANSFER_MARGIN_SECONDS = 20f
        private const val WALK_SLACK = 0.15f
        private const val STALE_MIN_VEHICLES = 10
        private const val STALE_MAX_KNOWN_SHARE = 0.25
        private const val SECONDS_PER_DAY = 86_400L
        // A bus this close behind the planned one is hardly a second chance.
        private const val MIN_BACKUP_GAP_SECONDS = 30f
        private const val SEGMENT_SLACK_METRES = 150f
        private const val MAX_SPEED_FIXES = 3_000
        // Buses further than this from the end of their line are not yet worth counting on to turn around.
        private const val MAX_TURNAROUND_LOOKAHEAD_SECONDS = 1_200f
        // Passengers off, driver across, doors open: no turnaround is quicker than this.
        private const val MIN_TURNAROUND_SECONDS = 60
        // A scheduled wait is the plan, not a promise; lean towards the later departure.
        private const val TURNAROUND_BUFFER_SECONDS = 90f
        // Termini are bus bays and squares: a bus waiting there can stand well away from the pole.
        private const val AT_TERMINUS_METRES = 60f
        private const val LEFT_TERMINUS_METRES = 100f
        // Fixes further apart than this leave too much unsaid about when a bus came or went.
        private const val MAX_FIX_GAP_SECONDS = 120L
        // A bus within this of where its duty's last trip ends has finished; further, a missing trip is a glitch.
        private const val DUTY_END_RADIUS_METRES = 1_500.0
        // Forget a finished duty after an hour so a vehicle returning to service without a trip ID is shown again.
        private const val DUTY_END_MEMORY_SECONDS = 3_600L
        // A bus with no trip this far from every road of its line is on the way to or from the depot.
        private const val OFF_LINE_METRES = 500.0
    }
}
