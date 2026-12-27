package it.mato.livebus

import android.location.Location
import org.osmdroid.util.GeoPoint
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Matches live vehicles to patterns, derives headings and route progress, aligns route shapes,
 * and caches per-pattern road distances and vehicle motion across refreshes.
 */
internal class VehicleTracker(private val index: TransitIndex) {
    private val vehicleProgress = mutableMapOf<String, ObservedProgress>()
    private val vehicleMotion = mutableMapOf<String, VehicleMotion>()
    // One fix is matched many times per refresh (map, planner, alerts); remember the answer.
    private val matchCache = HashMap<String, CachedMatch>()
    private val progressCache = HashMap<String, CachedProgress>()
    // Cumulative road metres to every stop of a pattern, worked out once.
    private val roadCumulative = HashMap<String, FloatArray>()
    // Where each pattern's stops sit along its shape; null when the shape is missing or does not fit.
    private val stopAlignments = HashMap<String, RouteShape.Alignment?>()

    /**
     * Driving distance between two stops of [pattern]: along its shape when it has one that fits
     * its stops, otherwise the straight lines between stops scaled by the usual circuity.
     */
    fun routeDistance(pattern: TransitPattern, fromIndex: Int, toIndex: Int): Float {
        if (toIndex <= fromIndex) return 0f
        val distances = roadDistances(pattern)
        return distances[toIndex] - distances[fromIndex]
    }

    @Synchronized
    fun roadDistances(pattern: TransitPattern): FloatArray = roadCumulative.getOrPut(pattern.id) {
        val straight = index.cumulativeDistances.getValue(pattern.id)
        val alignment = alignmentOf(pattern)
        FloatArray(straight.size).also { road ->
            for (index in 1 until road.size) {
                val crowFlies = straight[index] - straight[index - 1]
                val segment = if (alignment == null) crowFlies * ROUTE_CIRCUITY else {
                    // Along the shape; a stretch can neither be shorter than the straight line
                    // nor, when the stop pinned to the wrong pass of a looping line, absurdly longer.
                    (alignment.chainages[index] - alignment.chainages[index - 1]).toFloat()
                        .coerceIn(crowFlies, crowFlies * MAX_DETOUR_FACTOR + MAX_DETOUR_SLACK_METRES)
                }
                road[index] = road[index - 1] + segment
            }
        }
    }

    /** Sum of the straight lines between consecutive stops. */
    private fun straightRouteDistance(pattern: TransitPattern, fromIndex: Int, toIndex: Int): Float {
        if (toIndex <= fromIndex) return 0f
        val distances = index.cumulativeDistances.getValue(pattern.id)
        return distances[toIndex] - distances[fromIndex]
    }

    /**
     * Metres [vehicle] still has to travel along [pattern] to reach the next occurrence of
     * [stopId] ahead of it, or null when the stop is behind it. A vehicle that has left the
     * line (diversion) says nothing about where it is on it, so then it is the straight distance.
     */
    fun routeMetresToStop(vehicle: LiveVehicle, pattern: TransitPattern, stopId: String): Float? {
        val progress = progressIndex(vehicle, pattern) ?: return null
        val nextIndex = progress + 1
        val stopIndex = (nextIndex until pattern.stops.size)
            .firstOrNull { pattern.stops[it].id == stopId } ?: return null
        val segmentStart = pattern.stops[progress]
        val segmentEnd = pattern.stops[nextIndex]
        if (distanceToSegment(vehicle.latitude, vehicle.longitude, segmentStart, segmentEnd) >
            OFF_ROUTE_METRES) return stopDistance(vehicle.latitude, vehicle.longitude, pattern.stops[stopIndex])
        return stopDistance(vehicle.latitude, vehicle.longitude, segmentEnd) +
            straightRouteDistance(pattern, nextIndex, stopIndex)
    }

    fun matchDirection(vehicle: LiveVehicle): TransitPattern? {
        synchronized(this) {
            matchCache[vehicle.id]?.takeIf { it.vehicle == vehicle }?.let { return it.pattern }
        }
        val pattern = inferPattern(vehicle)
        synchronized(this) { matchCache[vehicle.id] = CachedMatch(vehicle, pattern) }
        return pattern
    }

    private fun inferPattern(vehicle: LiveVehicle): TransitPattern? {
        exactTripPattern(vehicle)?.let { return it }

        // GTT often supplies a route and position without a usable scheduled trip ID.
        // Limit inference to nearby segments of that route, using the heading when
        // available and otherwise the direction the vehicle has actually been moving.
        val heading = headingOf(vehicle)
        fun scored(patterns: List<TransitPattern>) = patterns.mapNotNull { pattern ->
            var score = Double.POSITIVE_INFINITY
            for (index in 0 until pattern.stops.size - 1) {
                score = minOf(score, segmentScore(vehicle, pattern, index, inferred = true, heading = heading))
            }
            if (score.isFinite()) pattern to score else null
        }.sortedBy { it.second }
        // The trip updates name the trip the bus is on or the one it starts next: the variant is
        // among theirs, and where the bus is and where it heads says which.
        val hinted = vehicle.tripHints.mapNotNull { index.patternsByTripId[it] }
            .filter { it.routeId == vehicle.routeId }.distinct()
        val candidates = scored(reported(vehicle, hinted)).ifEmpty { scored(reported(vehicle, runningPatterns(vehicle))) }
        val best = candidates.firstOrNull() ?: return null
        // Variants of one direction often share a trunk and tie; stay on the one already
        // matched so the answer does not flip between them as the bus moves.
        val previous = recentInferredPattern(vehicle)
        val sticky = previous?.let { id ->
            candidates.firstOrNull { it.first.id == id && it.second - best.second < AMBIGUOUS_SCORE_MARGIN }
        }
        // Overlapping opposite directions without enough evidence are not a match,
        // unless the vehicle was recently matched to one of them and is still on it.
        val rivals = candidates.filter {
            it.first.directionId != best.first.directionId &&
                it.second - best.second < AMBIGUOUS_SCORE_MARGIN
        }
        if (rivals.isEmpty()) return remember(vehicle, (sticky ?: best).first)
        return sticky?.first?.let { remember(vehicle, it) }
    }

    /**
     * Of [patterns], those going the way the MATO live feed says the bus goes and calling at the stop
     * it says comes next. Each narrows only when something is left, so a feed that disagrees with
     * the timetable is no worse than one that says nothing.
     */
    private fun reported(vehicle: LiveVehicle, patterns: List<TransitPattern>): List<TransitPattern> {
        val direction = vehicle.directionId
        val heading = if (direction == null) patterns else patterns.filter { it.directionId == direction }.ifEmpty { patterns }
        val code = vehicle.nextStopCode ?: return heading
        return heading.filter { pattern -> pattern.stops.drop(1).any { it.code == code } }.ifEmpty { heading }
    }

    /**
     * The route's patterns that run on the day of the vehicle's fix: on a weekday the 67 does not
     * go on to Borgo Vittoria, as it does on Sundays and holidays, however alike the two look along
     * their shared stretch. A run after midnight still belongs to the day before. When none of
     * them runs that day (a timetable past its end), the day says nothing and all of them count.
     */
    private fun runningPatterns(vehicle: LiveVehicle): List<TransitPattern> {
        val all = index.patternsByRoute[vehicle.routeId].orEmpty()
        if (index.serviceDates.isEmpty()) return all
        val time = Instant.ofEpochSecond(vehicle.timestampSeconds).atZone(ROME)
        val days = listOfNotNull(time.toLocalDate(),
            time.toLocalDate().minusDays(1).takeIf { time.hour < AFTER_MIDNIGHT_HOURS })
            .map { it.format(DateTimeFormatter.BASIC_ISO_DATE) }
        val running = all.filter { pattern ->
            pattern.serviceIds.isEmpty() || pattern.serviceIds.any { service ->
                index.serviceDates[service]?.let { dates -> days.any(dates::contains) } == true
            }
        }
        return running.ifEmpty { all }
    }

    private fun remember(vehicle: LiveVehicle, pattern: TransitPattern): TransitPattern {
        synchronized(this) {
            val motion = vehicleMotion[vehicle.id]
            if (motion != null && motion.lastTimestamp == vehicle.timestampSeconds) {
                motion.inferredPatternId = pattern.id
            }
        }
        return pattern
    }

    @Synchronized
    private fun recentInferredPattern(vehicle: LiveVehicle): String? {
        val motion = vehicleMotion[vehicle.id] ?: return null
        return motion.inferredPatternId?.takeIf {
            vehicle.timestampSeconds - motion.lastTimestamp in 0..MOTION_MEMORY_SECONDS
        }
    }

    /**
     * Best available direction of travel: the feed bearing, or the heading derived from
     * the vehicle's last fixes when the feed gives none or contradicts clear movement.
     */
    @Synchronized
    private fun headingOf(vehicle: LiveVehicle): Float? {
        val motion = vehicleMotion.getOrPut(vehicle.id) {
            VehicleMotion(vehicle.latitude, vehicle.longitude, vehicle.timestampSeconds)
        }
        if (vehicle.timestampSeconds > motion.lastTimestamp) {
            val moved = FloatArray(1)
            Location.distanceBetween(
                motion.anchorLatitude, motion.anchorLongitude,
                vehicle.latitude, vehicle.longitude, moved
            )
            if (moved[0] > MAX_PLAUSIBLE_MOVE_METRES ||
                vehicle.timestampSeconds - motion.lastTimestamp > MOTION_MEMORY_SECONDS) {
                // Reused vehicle ID or a long gap: earlier movement says nothing now.
                motion.reset(vehicle)
            } else {
                if (moved[0] >= MIN_MOVE_METRES) {
                    val newHeading = bearingBetween(
                        TransitStop("", "", motion.anchorLatitude, motion.anchorLongitude),
                        TransitStop("", "", vehicle.latitude, vehicle.longitude)
                    ).toFloat()
                    val previousHeading = motion.movementHeading
                    motion.movementDistance = if (previousHeading != null &&
                        angleDifference(newHeading.toDouble(), previousHeading.toDouble()) <= MAX_UNKNOWN_BEARING_ERROR
                    ) motion.movementDistance + moved[0] else moved[0]
                    motion.movementHeading = newHeading
                    motion.movementTimestamp = vehicle.timestampSeconds
                    motion.anchorLatitude = vehicle.latitude
                    motion.anchorLongitude = vehicle.longitude
                }
                motion.lastTimestamp = vehicle.timestampSeconds
            }
        }
        // Movement heading goes stale once the vehicle stops, e.g. before reversing at a terminus.
        val moving = motion.movementHeading?.takeIf {
            vehicle.timestampSeconds - motion.movementTimestamp in 0..MOVEMENT_FRESH_SECONDS
        }
        val reported = vehicle.bearing
        return when {
            moving == null -> reported?.takeIf { it != UNKNOWN_BEARING }
            reported == null -> moving
            // GTT sends exactly 0 for many buses with no real heading (about 1 in 5 in the live
            // feed, and most of those do not run north), so 0 needs movement to back it up.
            reported == UNKNOWN_BEARING &&
                angleDifference(reported.toDouble(), moving.toDouble()) > MAX_UNKNOWN_BEARING_ERROR -> moving
            motion.movementDistance >= CONTRADICTION_MOVE_METRES &&
                angleDifference(reported.toDouble(), moving.toDouble()) > MAX_FORWARD_BEARING_DIFFERENCE -> moving
            else -> reported
        }
    }

    /**
     * Where a bus should look like it is pointing, or null when that is not known well enough to
     * draw: a wrong point sends a rider to the wrong side of the street, a plain circle does not.
     *
     * A bus on a known trip points along its route, its own heading kept unless it runs against the
     * route. A bus whose line is guessed points only once it has been seen moving the way the guess
     * runs. GTT's bearing contradicts the bus's own trip for about one bus in ten, and a trip update
     * may already name the run back from the terminus, so neither is enough on its own (measured on
     * live feeds: with movement, under 1% of the points shown are wrong; with the bearing, ~5%).
     */
    fun displayHeading(vehicle: LiveVehicle): Float? {
        val heading = headingOf(vehicle)
        val exact = exactTripPattern(vehicle) != null
        val moving = freshMovement(vehicle)
        val pattern = matchDirection(vehicle) ?: return if (exact) heading else moving
        val (route, alongRoad) = routeDirection(vehicle, pattern) ?: return if (exact) heading else moving
        if (exact) {
            // The road's own line where the bus is beats any compass, so the marker lies along it;
            // without a shape the line between two stops cuts the bends, and a fair bearing wins.
            return if (alongRoad || heading == null ||
                angleDifference(heading.toDouble(), route.toDouble()) > MAX_FORWARD_BEARING_DIFFERENCE) route
            else heading
        }
        val seenGoingThatWay = moving != null &&
            angleDifference(moving.toDouble(), route.toDouble()) <= MAX_FORWARD_BEARING_DIFFERENCE
        return if (seenGoingThatWay) route else null
    }

    /**
     * Which way [pattern] runs where [vehicle] is, and whether that is the road's own line (from
     * the shape) rather than the straight line between two stops; null when the bus is not on it.
     */
    private fun routeDirection(vehicle: LiveVehicle, pattern: TransitPattern): Pair<Float, Boolean>? {
        val segment = progressOf(vehicle, pattern) ?: return null
        val from = pattern.stops[segment]
        val to = pattern.stops[segment + 1]
        if (distanceToSegment(vehicle.latitude, vehicle.longitude, from, to) > MAX_SNAP_METRES) return null
        // The road's own direction where the bus is, so the marker turns with a bend between stops.
        roadBearing(vehicle, pattern, segment)?.let { return it to true }
        return bearingBetween(from, to).toFloat() to false
    }

    /** The way the bus has been seen moving lately, from its own fixes; null until it has moved. */
    @Synchronized
    private fun freshMovement(vehicle: LiveVehicle): Float? {
        val motion = vehicleMotion[vehicle.id] ?: return null
        return motion.movementHeading?.takeIf {
            vehicle.timestampSeconds - motion.movementTimestamp in 0..MOVEMENT_FRESH_SECONDS
        }
    }

    /** Which way the road of [pattern] runs where [vehicle] is, if it has a shape the bus is on. */
    private fun roadBearing(vehicle: LiveVehicle, pattern: TransitPattern, segment: Int): Float? {
        val shape = pattern.shape ?: return null
        val alignment = alignmentOf(pattern) ?: return null
        // As for the course: a stop either side at most, so a road passed twice cannot mislead.
        val last = pattern.stops.size - 1
        val fix = shape.nearest(vehicle.latitude, vehicle.longitude,
            alignment.chainages[(segment - 1).coerceAtLeast(0)], alignment.chainages[(segment + 2).coerceAtMost(last)])
            ?.takeIf { it.distance <= MAX_SNAP_METRES } ?: return null
        return shape.bearingAt(fix.chainage)
    }

    @Synchronized
    fun alignmentOf(pattern: TransitPattern): RouteShape.Alignment? {
        val shape = pattern.shape ?: return null
        if (pattern.id !in stopAlignments) {
            stopAlignments[pattern.id] =
                shape.align(pattern.stops)?.takeIf { it.worstMetres <= MAX_SHAPE_STOP_GAP_METRES }
        }
        return stopAlignments[pattern.id]
    }

    /**
     * The course of [vehicle] along [pattern], following the roads when the pattern has a shape and
     * joining the stops with straight lines when it does not.
     */
    fun courseOf(vehicle: LiveVehicle, pattern: TransitPattern): BusCourse? {
        if (pattern.stops.size < 2) return null
        // Segment i joins stops i and i + 1; the bus sits somewhere along its segment.
        val segment = progressOf(vehicle, pattern)
        val shape = pattern.shape
        val alignment = alignmentOf(pattern)
        if (shape != null && alignment != null) {
            // Off its line (or position unknown), the bus says nothing about how far along it is.
            fun wholeRoute() = BusCourse(emptyList(), shape.slice(0.0, shape.lengthMetres), emptyList(), pattern.stops)
            if (segment == null) return wholeRoute()
            // The segment comes from straight lines between stops, so on a winding road it can be a
            // stop out. Look one stop either side, but no further: a route that passes the same
            // street twice must not pull the bus onto the wrong pass.
            val last = pattern.stops.size - 1
            val fix = shape.nearest(vehicle.latitude, vehicle.longitude,
                alignment.chainages[(segment - 1).coerceAtLeast(0)], alignment.chainages[(segment + 2).coerceAtMost(last)])
            if (fix != null && fix.distance <= OFF_ROUTE_METRES) {
                // A stop the bus is level with counts as passed.
                val reached = pattern.stops.indices.count { alignment.chainages[it] <= fix.chainage + AT_STOP_METRES }
                return BusCourse(shape.slice(0.0, fix.chainage), shape.slice(fix.chainage, shape.lengthMetres),
                    pattern.stops.subList(0, reached), pattern.stops.subList(reached, pattern.stops.size))
            }
            return wholeRoute()
        }
        val passedStops = segment?.let { pattern.stops.subList(0, it + 1) }.orEmpty()
        val aheadStops = segment?.let { pattern.stops.subList(it + 1, pattern.stops.size) } ?: pattern.stops
        val stops = pattern.stops.map { GeoPoint(it.latitude, it.longitude) }
        val here = GeoPoint(vehicle.latitude, vehicle.longitude)
        return BusCourse(
            passed = segment?.let { stops.subList(0, it + 1) + here }.orEmpty(),
            ahead = segment?.let { listOf(here) + stops.subList(it + 1, stops.size) } ?: stops,
            passedStops = passedStops,
            aheadStops = aheadStops
        )
    }

    /**
     * The way between stops [from] and [to] of [pattern] (indices), along its roads when its shape
     * fits its stops, and in straight lines between the stops otherwise.
     */
    fun pathBetween(pattern: TransitPattern, from: Int, to: Int): List<GeoPoint> {
        if (from < 0 || to <= from || to > pattern.stops.lastIndex) return emptyList()
        val shape = pattern.shape
        val alignment = alignmentOf(pattern)
        if (shape != null && alignment != null) {
            return shape.slice(alignment.chainages[from], alignment.chainages[to])
        }
        return pattern.stops.subList(from, to + 1).map { GeoPoint(it.latitude, it.longitude) }
    }

    /**
     * The way from stop [fromStopId] to [toStopId] along a pattern of the line named [route] that
     * calls at both in that order: the metro's tunnel for a ride planned from its timetable.
     */
    fun pathAlongRoute(route: String, fromStopId: String, toStopId: String): List<GeoPoint>? {
        for (pattern in index.patterns) {
            if (pattern.route != route) continue
            val from = pattern.stops.indexOfFirst { it.id == fromStopId }
            if (from < 0) continue
            val to = (from + 1..pattern.stops.lastIndex).firstOrNull { pattern.stops[it].id == toStopId } ?: continue
            return pathBetween(pattern, from, to)
        }
        return null
    }

    /** Index of the segment the vehicle is travelling on within [pattern], or null if it is off the line. */
    fun progressOf(vehicle: LiveVehicle, pattern: TransitPattern): Int? = progressIndex(vehicle, pattern)

    fun isBoardingStopAhead(
        vehicle: LiveVehicle,
        pattern: TransitPattern,
        stopId: String
    ): Boolean {
        val progress = progressIndex(vehicle, pattern) ?: return false
        // The stop is catchable only if the matched pattern still has an occurrence
        // of it after the segment the vehicle is currently travelling on.
        return pattern.stops.drop(progress + 1).any { it.id == stopId }
    }

    fun isStopIndexAhead(
        vehicle: LiveVehicle,
        pattern: TransitPattern,
        stopIndex: Int
    ): Boolean {
        val progress = progressIndex(vehicle, pattern) ?: return false
        return stopIndex > progress
    }

    fun exactTripPattern(vehicle: LiveVehicle): TransitPattern? =
        vehicle.tripId?.let { index.patternsByTripId[it] }
            ?.takeIf { it.routeId == vehicle.routeId }

    @Synchronized
    fun progressIndex(vehicle: LiveVehicle, pattern: TransitPattern): Int? {
        progressCache[vehicle.id]?.takeIf {
            it.vehicle == vehicle && it.patternId == pattern.id
        }?.let { return it.progress }
        val progress = computeProgress(vehicle, pattern)
        progressCache[vehicle.id] = CachedProgress(vehicle, pattern.id, progress)
        return progress
    }

    private fun computeProgress(vehicle: LiveVehicle, pattern: TransitPattern): Int? {
        val inferred = exactTripPattern(vehicle) == null
        val heading = headingOf(vehicle)
        val lastSegment = pattern.stops.size - 2
        val prior = vehicleProgress[vehicle.id]
        val sameTrip = !inferred && prior != null && prior.tripId == vehicle.tripId &&
            prior.patternId == pattern.id
        // A bus only moves forward along its trip, but only look a little way ahead: a GPS
        // spike or a route that doubles back must not drag the progress to a far-off segment.
        var progress: Int? = null
        if (sameTrip) {
            val windowed = nearestSegment(vehicle, pattern, prior!!.progress,
                minOf(lastSegment, prior.progress + PROGRESS_WINDOW), inferred, heading)
            if (windowed != null && distanceToSegment(vehicle.latitude, vehicle.longitude,
                    pattern.stops[windowed], pattern.stops[windowed + 1]) <= PROGRESS_RESYNC_METRES) {
                progress = windowed
            }
        }
        // The MATO live feed names the stop the bus heads for: it is on the stretch leading there.
        if (progress == null) progress = nextStopProgress(vehicle, pattern)
        // First sighting, or the vehicle is nowhere near where it should be: start afresh.
        if (progress == null) {
            progress = nearestSegment(vehicle, pattern, 0, lastSegment, inferred, heading)
                ?: return null
        }
        if (prior == null || vehicle.timestampSeconds >= prior.timestampSeconds) {
            vehicleProgress[vehicle.id] = ObservedProgress(vehicle.tripId, pattern.id, progress, vehicle.timestampSeconds)
        }
        return progress
    }

    /**
     * The segment ending at the stop the feed says the bus heads for (the nearest one, should the
     * pattern call there twice), or null when it does not say, the pattern has no such stop, or
     * the bus is too far from that segment for the feed to be about this pattern.
     */
    private fun nextStopProgress(vehicle: LiveVehicle, pattern: TransitPattern): Int? {
        val code = vehicle.nextStopCode ?: return null
        return (1 until pattern.stops.size).filter { pattern.stops[it].code == code }
            .map { it - 1 to distanceToSegment(vehicle.latitude, vehicle.longitude, pattern.stops[it - 1], pattern.stops[it]) }
            .filter { it.second <= PROGRESS_RESYNC_METRES }
            .minByOrNull { it.second }?.first
    }

    private fun nearestSegment(
        vehicle: LiveVehicle,
        pattern: TransitPattern,
        from: Int,
        to: Int,
        inferred: Boolean,
        heading: Float?
    ): Int? {
        var bestIndex = -1
        var bestScore = Double.POSITIVE_INFINITY
        for (index in from..to) {
            val score = segmentScore(vehicle, pattern, index, inferred, heading)
            if (score < bestScore) {
                bestScore = score
                bestIndex = index
            }
        }
        return bestIndex.takeIf { it >= 0 }
    }

    private fun segmentScore(
        vehicle: LiveVehicle,
        pattern: TransitPattern,
        index: Int,
        inferred: Boolean,
        heading: Float?
    ): Double {
        val segmentDistance = distanceToSegment(
            vehicle.latitude, vehicle.longitude, pattern.stops[index], pattern.stops[index + 1]
        )
        val headingError = heading?.let {
            angleDifference(it.toDouble(), this.index.segmentBearings.getValue(pattern.id)[index])
        }
        if (inferred && (segmentDistance > 500.0 ||
                headingError != null && headingError > MAX_FORWARD_BEARING_DIFFERENCE)) return Double.POSITIVE_INFINITY
        return segmentDistance + (headingError ?: 0.0) * 5.0
    }

    private class VehicleMotion(
        var anchorLatitude: Double,
        var anchorLongitude: Double,
        var lastTimestamp: Long
    ) {
        var movementHeading: Float? = null
        var movementDistance = 0f
        var movementTimestamp = 0L
        var inferredPatternId: String? = null

        fun reset(vehicle: LiveVehicle) {
            anchorLatitude = vehicle.latitude
            anchorLongitude = vehicle.longitude
            lastTimestamp = vehicle.timestampSeconds
            movementHeading = null
            movementDistance = 0f
            movementTimestamp = 0L
            inferredPatternId = null
        }
    }

    private data class ObservedProgress(
        val tripId: String?,
        val patternId: String,
        val progress: Int,
        val timestampSeconds: Long
    )

    private class CachedMatch(val vehicle: LiveVehicle, val pattern: TransitPattern?)
    private class CachedProgress(val vehicle: LiveVehicle, val patternId: String, val progress: Int?)

    companion object {
        private const val MAX_DETOUR_FACTOR = 2.5f
        private const val MAX_DETOUR_SLACK_METRES = 200f
        // Roads are longer than the straight lines between consecutive stops.
        internal const val ROUTE_CIRCUITY = 1.15f
        // How many segments past its last known position a bus may plausibly have advanced.
        private const val PROGRESS_WINDOW = 10
        private const val PROGRESS_RESYNC_METRES = 200.0
        internal const val OFF_ROUTE_METRES = 300.0
        private const val AT_STOP_METRES = 10.0
        // A shape whose line misses a stop by more than this is the wrong line for the pattern.
        private const val MAX_SHAPE_STOP_GAP_METRES = 120.0
        private const val MAX_FORWARD_BEARING_DIFFERENCE = 100.0
        private const val AMBIGUOUS_SCORE_MARGIN = 75.0
        private const val UNKNOWN_BEARING = 0f
        private const val MAX_UNKNOWN_BEARING_ERROR = 60.0
        // Beyond this the bus is off its line (diversion, depot run) and the route says nothing.
        private const val MAX_SNAP_METRES = 100.0
        // Movement shorter than this is GPS jitter, not a direction of travel.
        private const val MIN_MOVE_METRES = 30f
        // A reported bearing is overruled only by movement clearly longer than jitter.
        private const val CONTRADICTION_MOVE_METRES = 60f
        // No bus covers this between two fixes, so the vehicle ID has been reused.
        private const val MAX_PLAUSIBLE_MOVE_METRES = 3_000f
        private const val MOTION_MEMORY_SECONDS = 300L
        // GTT's evening timetable runs past midnight; until this hour a bus may still be on yesterday's.
        private const val AFTER_MIDNIGHT_HOURS = 4
        private val ROME = ZoneId.of("Europe/Rome")
        private const val MOVEMENT_FRESH_SECONDS = 90L
    }
}
