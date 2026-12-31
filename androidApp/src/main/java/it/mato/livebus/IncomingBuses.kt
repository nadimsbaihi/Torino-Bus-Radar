package it.mato.livebus

/** A line about to reach the rider in one direction: its next bus, and the closest stop to catch it at. */
data class IncomingBus(
    val vehicleId: String,
    val route: String,
    val headsign: String,
    val stop: TransitStop,
    /** The walk to [stop], along the streets. */
    val metres: Float,
    val etaSeconds: Float,
    /** The bus after it at the same stop, when one is on the way. */
    val nextEtaSeconds: Float?
)

object IncomingBuses {
    /** As far as anyone walks for a bus: ten minutes. */
    const val REACH_METRES = 600 * DepartureTiming.WALK_METRES_PER_SECOND
    private const val MAX_SHOWN = 20

    /** How soon the rider can be at a stop [metres] away. Someone already there needs nothing in hand. */
    fun readySeconds(metres: Float, spareMinutes: Int): Float =
        DepartureTiming.walkSeconds(metres).let { if (it == 0f) 0f else it + spareMinutes * 60f }

    /**
     * The next bus of every line and direction calling at one of [stops] (with the walk to each), soonest
     * first. A bus due before the rider can be there with [spareMinutes] in hand is left out: the one after
     * it is the next.
     */
    fun near(tracked: List<TrackedVehicle>, stops: List<Pair<TransitStop, Float>>, spareMinutes: Int): List<IncomingBus> {
        val metres = stops.associate { (stop, away) -> stop.id to away }
        val calls = tracked.flatMap { current ->
            val pattern = current.pattern
            pattern.stops.indices.mapNotNull { index ->
                val stop = pattern.stops[index]
                val away = metres[stop.id] ?: return@mapNotNull null
                val eta = current.arrivalSeconds.getOrNull(index)
                    ?.takeIf { index > current.progress && it.isFinite() } ?: return@mapNotNull null
                // Its last stop is no use to anyone waiting there.
                if (index == pattern.stops.lastIndex || eta < readySeconds(away, spareMinutes)) return@mapNotNull null
                IncomingBus(current.vehicle.id, pattern.route, pattern.headsign, stop, away, eta, null)
            }
        }
        return calls.groupBy { it.route to it.headsign }.values.map { line ->
            // One stop for the line, so that its two times are of the same place.
            val closest = line.minBy { it.metres }.stop.id
            val due = line.filter { it.stop.id == closest }.groupBy { it.vehicleId }
                .map { (_, runs) -> runs.minBy { it.etaSeconds } }.sortedBy { it.etaSeconds }
            due.first().copy(nextEtaSeconds = due.getOrNull(1)?.etaSeconds)
        }.sortedBy { it.etaSeconds }.take(MAX_SHOWN)
    }
}
