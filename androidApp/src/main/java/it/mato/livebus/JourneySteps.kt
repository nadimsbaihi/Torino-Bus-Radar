package it.mato.livebus

import android.content.Context
import androidx.annotation.DrawableRes
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import org.osmdroid.util.GeoPoint
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.ceil
import kotlin.math.roundToInt

enum class StepKind { WALK, BUS, TRAIN, METRO, TRANSFER }

/**
 * One line of a journey: what and where in [text], when in [detail]. A [target] marks a walk the
 * rider can open as directions in Maps; its [origin] is where that leg starts, or null when it
 * starts where the journey does. [getOff] marks where the rider leaves a vehicle. [timed] says the
 * detail is about when, which a clock beside it shows.
 */
data class JourneyStep(
    val kind: StepKind,
    val text: String,
    val target: GeoPoint? = null,
    val origin: GeoPoint? = null,
    val detail: String? = null,
    val getOff: Boolean = false,
    val timed: Boolean = true
)

/** A caveat under the steps, with the icon that says what it is about. */
data class JourneyNote(@DrawableRes val icon: Int, val text: String)

/** A journey broken into steps, plus the caveats that apply to all of them. */
data class JourneyGuide(val steps: List<JourneyStep>, val notes: List<JourneyNote> = emptyList())

internal fun ceilMinutes(seconds: Float) = ceil(seconds / 60f).toInt().coerceAtLeast(1)

/** Metres up to a kilometre, then kilometres to one decimal, as the rider's language writes them. */
internal fun formatDistance(context: Context, metres: Float): String =
    if (metres < 1_000f) "${metres.roundToInt()} m"
    else DecimalFormat("0.#", DecimalFormatSymbols(context.resources.configuration.locales[0]))
        .format(metres / 1_000f) + " km"

internal fun formatClock(seconds: Int, dayOffset: Int = 0): String = "%02d:%02d".format(
    (seconds / 3600) % 24,
    (seconds / 60) % 60
) + if (dayOffset > 0) " (+$dayOffset)" else ""

/** Turns a planned journey into the short steps shown in the journey sheet. */
object JourneySteps {
    // A shorter walk is just standing at the stop; a step for it would be noise.
    internal const val MIN_WALK_METRES = 20f
    private const val STALE_POSITION_SECONDS = 120
    // The planner's walking pace.
    private const val WALKING_SPEED = 1.2f
    private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
    // Below this chance of making a change, the rider is told it is tight rather than how long to wait.
    private const val TIGHT_CHANGE_CHANCE = 0.8f

    // The number painted on the vehicle tells most trams; the app's index knows the rest.
    private val TRAM_BY_NUMBER = { vehicle: LiveVehicle -> TramFleet.isTram(vehicle.id) == true }

    /** With [ahead] the journey is for later: [now] is the time it counts from, and all it says is by the clock. */
    fun forBus(context: Context, bus: JourneyChoice, isTram: (LiveVehicle) -> Boolean = TRAM_BY_NUMBER,
        now: LocalTime = TrainIndex.now().toLocalTime(), ahead: Boolean = false) = JourneyGuide(
        buildList {
            addAll(firstBusLeg(context, bus, isTram, now, ahead))
            walkToDestination(context, bus.destinationWalkMetres, bus.lastStop,
                GeoPoint(bus.finalLatitude, bus.finalLongitude))?.let(::add)
        },
        if (ahead || bus.scheduled) laterNotes(context, bus, now) else busNotes(context, bus)
    )

    fun forTrain(context: Context, train: ScheduledTrainJourney, destination: GeoPoint? = null) = JourneyGuide(
        buildList {
            walkTo(context, train.walkingMetres, train.boardAt)?.let(::add)
            addAll(trainLeg(context, train))
            walkToDestination(context, train.destinationWalkMetres, train.destination.asTransitStop(), destination)
                ?.let(::add)
        }
    )

    fun forMixed(
        context: Context,
        mixed: MixedJourney,
        destination: GeoPoint? = null,
        isTram: (LiveVehicle) -> Boolean = TRAM_BY_NUMBER,
        now: LocalTime = TrainIndex.now().toLocalTime(),
        ahead: Boolean = false
    ): JourneyGuide {
        val bus = mixed.bus
        val train = mixed.train
        val steps = buildList {
            if (mixed.busFirst) {
                addAll(firstBusLeg(context, bus, isTram, now, ahead))
                walkTo(context, bus.destinationWalkMetres, train.boardAt, bus.lastStop)?.let(::add)
                addAll(trainLeg(context, train))
                walkToDestination(context, train.destinationWalkMetres, train.destination.asTransitStop(),
                    destination)?.let(::add)
            } else {
                walkTo(context, train.walkingMetres, train.boardAt)?.let(::add)
                addAll(trainLeg(context, train))
                walkTo(context, bus.walkingMetres, bus.boardAt, train.destination.asTransitStop())?.let(::add)
                // Its bus comes after the train: like the train's, its time is a time of day.
                addAll(busLeg(context, bus, isTram, now, byClock = true))
                walkToDestination(context, bus.destinationWalkMetres, bus.lastStop,
                    destination ?: GeoPoint(bus.finalLatitude, bus.finalLongitude))?.let(::add)
            }
        }
        // A bus planned for after the train is judged by the clock then; "in N min" from now would mislead.
        if (ahead || bus.scheduled) return JourneyGuide(steps, if (mixed.busFirst) laterNotes(context, bus, now) else emptyList())
        return JourneyGuide(steps, busNotes(context, bus, withBackup = mixed.busFirst))
    }

    // The title and the step already say how far and how long; nothing more to add.
    fun forWalking(context: Context, metres: Int, destination: GeoPoint) = JourneyGuide(
        listOf(JourneyStep(StepKind.WALK,
            context.getString(R.string.step_walk_to_destination, formatDistance(context, metres.toFloat())),
            destination))
    )

    /**
     * The walk to the boarding stop and the ride, with when to set off so the bus is not missed:
     * its arrival less the walk. A rider already at the stop has nothing to set off for.
     */
    private fun firstBusLeg(context: Context, bus: JourneyChoice, isTram: (LiveVehicle) -> Boolean,
        now: LocalTime, ahead: Boolean): List<JourneyStep> {
        val wait = leaveOffset(bus, null, null)
        val leave = when {
            !ahead && !bus.scheduled -> leaveBy(context, bus)
            // By the timetable, but for now.
            !ahead && wait < 60f -> context.getString(R.string.leave_now)
            else -> context.getString(R.string.leave_at_clock, clockAfter(now, wait))
        }
        val walk = walkTo(context, bus.walkingMetres, bus.boardAt)?.copy(detail = leave)
        return listOfNotNull(walk) + busLeg(context, bus, isTram, now, byClock = ahead || bus.scheduled)
    }

    /** The time of day [seconds] after [now], to the nearest second: a run due at 8:24 is not at 8:23:59. */
    private fun clockAfter(now: LocalTime, seconds: Float): String =
        now.plusNanos((seconds * 1e9).toLong() + 500_000_000L).format(CLOCK)

    /** What goes for a bus known from the timetable only: nothing about where it is. */
    private fun laterNotes(context: Context, bus: JourneyChoice, now: LocalTime) = listOfNotNull(bus.backup?.let {
        JourneyNote(R.drawable.ic_history, context.getString(R.string.missed_it_next_bus_at, it.route,
            clockAfter(now, it.etaSeconds)))
    })

    internal fun leaveBy(context: Context, bus: JourneyChoice): String {
        val minutes = (leaveInSeconds(bus) / 60f).toInt()
        return if (minutes < 1) context.getString(R.string.leave_now)
        else context.getString(R.string.leave_in, minutes)
    }

    /** Seconds until the rider has to set off for a live bus. */
    internal fun leaveInSeconds(bus: JourneyChoice): Float =
        bus.boardingEtaSeconds - if (bus.walkingMetres < MIN_WALK_METRES) 0f else bus.walkingMetres / WALKING_SPEED

    /** The ride, and the change if there is one. [byClock], arrivals are times of day. */
    private fun busLeg(
        context: Context,
        bus: JourneyChoice,
        isTram: (LiveVehicle) -> Boolean,
        now: LocalTime,
        byClock: Boolean = false
    ): List<JourneyStep> = buildList {
        fun clock(etaSeconds: Float) = context.getString(R.string.about_clock, clockAfter(now, etaSeconds))
        fun arrival(etaSeconds: Float) = if (byClock) clock(etaSeconds)
            else context.getString(R.string.estimated_minutes, ceilMinutes(etaSeconds))
        // When the ride ends, as a time of day like a train's: "in 18 min" could be read as its length.
        fun getOffAt(stop: TransitStop, stops: Int, boardingEta: Float, exitEta: Float) =
            getOff(context, stop, stops, exitEta.takeIf { it > boardingEta }?.let(::clock))
        val end = bus.estimatedTotalSeconds - bus.destinationWalkMetres / WALKING_SPEED
        add(JourneyStep(StepKind.BUS, boardLabel(context, bus.pattern, isTram(bus.vehicle)),
            detail = details(stopLabel(context, bus.boardAt, named = bus.walkingMetres < MIN_WALK_METRES),
                arrival(bus.boardingEtaSeconds))))
        val exit = bus.transferAt ?: bus.destination
        add(getOffAt(exit, bus.stopCount, bus.boardingEtaSeconds, bus.firstExitSeconds))
        bus.secondLeg?.let { leg ->
            walkTo(context, bus.transferWalkMetres, leg.boardAt, exit)?.let(::add)
            // Changing at the stop just reached needs no second mention of its name, only another stop does.
            val named = bus.transferWalkMetres < MIN_WALK_METRES && leg.boardAt.id != exit.id
            add(JourneyStep(StepKind.TRANSFER, boardLabel(context, leg.pattern, isTram(leg.vehicle)),
                detail = details(stopLabel(context, leg.boardAt, named), arrival(leg.boardingEtaSeconds),
                    changeWait(context, leg, bus.transferChance))))
            add(getOffAt(leg.exitAt, leg.stopCount, leg.boardingEtaSeconds, end))
        }
    }

    private fun details(vararg parts: String?) = parts.filterNotNull().joinToString(" · ")

    /** The line and what its front says: the same line runs both ways past most stops. */
    private fun boardLabel(context: Context, pattern: TransitPattern, tram: Boolean) = context.getString(
        if (tram) R.string.step_board_tram else R.string.step_board_bus,
        pattern.route, TransitIndex.readableCase(pattern.headsign))

    /**
     * The number on the stop's sign, which tells it from the one across the road, and its name when
     * no walk step has given it. Null when there is nothing to say.
     */
    private fun stopLabel(context: Context, stop: TransitStop, named: Boolean): String? = listOfNotNull(
        stopName(stop.name).takeIf { named },
        stop.code.takeIf { it.isNotBlank() }?.let { context.getString(R.string.stop_number, it) }
    ).takeIf { it.isNotEmpty() }?.joinToString(" · ")

    private fun getOff(context: Context, stop: TransitStop, stops: Int, at: String?) = JourneyStep(StepKind.BUS, stopName(stop.name),
        detail = listOfNotNull(stops.takeIf { it > 0 }?.let { context.resources.getQuantityString(R.plurals.stops_to_ride, it, it) }, at)
            .takeIf { it.isNotEmpty() }?.joinToString(" · "),
        getOff = true, timed = false)

    /** How long the rider waits for the second bus, or a warning when the change may be missed. */
    private fun changeWait(context: Context, leg: JourneyLeg, chance: Float): String =
        if (chance < TIGHT_CHANGE_CHANCE || leg.waitSeconds < 60f) context.getString(R.string.change_tight)
        else context.getString(R.string.change_wait, (leg.waitSeconds / 60f).roundToInt())

    private fun trainLeg(context: Context, train: ScheduledTrainJourney): List<JourneyStep> {
        val kind = if (train.isMetro) StepKind.METRO else StepKind.TRAIN
        // A metro train has no number to look for, only the line and where it is going.
        val board = if (train.isMetro) context.getString(R.string.step_take_metro, train.number, stopName(train.headsign))
            else context.getString(R.string.step_take_train,
                trainCategory(train.category), train.number, stopName(train.headsign))
        return listOf(
            JourneyStep(kind, board, detail = formatClock(train.departureSeconds, train.dayOffset)),
            JourneyStep(kind, stopName(train.destination.name),
                detail = formatClock(train.arrivalSeconds, train.dayOffset), getOff = true)
        )
    }

    private fun busNotes(context: Context, bus: JourneyChoice, withBackup: Boolean = true): List<JourneyNote> {
        val age = maxOf(bus.vehicle.ageSeconds, bus.secondLeg?.vehicle?.ageSeconds ?: 0)
        return listOfNotNull(
            bus.backup?.takeIf { withBackup }?.let {
                JourneyNote(R.drawable.ic_history,
                    context.getString(R.string.missed_it_next_bus, it.route, ceilMinutes(it.etaSeconds)))
            },
            bus.turnaround?.let {
                val since = (System.currentTimeMillis() - it.plannedAtMillis).coerceAtLeast(0) / 1000f
                JourneyNote(R.drawable.ic_schedule, context.getString(R.string.bus_turnaround_note,
                    bus.pattern.route, ceilMinutes(it.departsInSeconds - since)))
            },
            // GTT gave no position for it: where it is comes from the stops its trip has passed.
            if (bus.vehicle.estimated || bus.secondLeg?.vehicle?.estimated == true) {
                JourneyNote(R.drawable.ic_schedule, context.getString(R.string.bus_position_estimated))
            } else if (age > STALE_POSITION_SECONDS) {
                JourneyNote(R.drawable.ic_schedule, context.getString(R.string.bus_position_age, (age + 59) / 60))
            } else null
        )
    }

    /** The short names on station boards: "REGIONALE VELOCE" is "RV". */
    internal fun trainCategory(category: String) = when (category.trim().uppercase()) {
        "REGIONALE" -> "R"
        "REGIONALE VELOCE" -> "RV"
        else -> TransitIndex.readableCase(category.trim())
    }

    private fun walkTo(context: Context, metres: Float, stop: TransitStop, from: TransitStop? = null) =
        walkTo(context, metres, stop.name, GeoPoint(stop.latitude, stop.longitude), from)

    private fun walkTo(context: Context, metres: Float, stop: TrainStop, from: TransitStop? = null) =
        walkTo(context, metres, stop.name, GeoPoint(stop.latitude, stop.longitude), from)

    private fun walkTo(context: Context, metres: Float, name: String, to: GeoPoint, from: TransitStop?): JourneyStep? {
        if (metres < MIN_WALK_METRES) return null
        return JourneyStep(StepKind.WALK,
            context.getString(R.string.step_walk_to, formatDistance(context, metres), stopName(name)),
            to, from?.let { GeoPoint(it.latitude, it.longitude) })
    }

    private fun walkToDestination(context: Context, metres: Float, from: TransitStop, to: GeoPoint?): JourneyStep? =
        if (metres < MIN_WALK_METRES) null
        else JourneyStep(StepKind.WALK,
            context.getString(R.string.step_walk_to_destination, formatDistance(context, metres)),
            to, GeoPoint(from.latitude, from.longitude))

    private fun TrainStop.asTransitStop() = TransitStop(id, name, latitude, longitude)

    /** Where the rider gets off the last bus. */
    private val JourneyChoice.lastStop: TransitStop get() = secondLeg?.exitAt ?: destination

    private fun stopName(name: String) = TransitIndex.cleanStopName(name)
}
