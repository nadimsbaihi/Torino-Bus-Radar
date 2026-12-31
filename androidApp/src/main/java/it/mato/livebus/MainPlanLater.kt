package it.mato.livebus

import android.os.SystemClock
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.PopupMenu
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import it.mato.livebus.databinding.DialogPickTimeBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

private const val DAYS_AHEAD = 14L
private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")

/** Now, at a time, or by a time, in a menu under [anchor]. */
internal fun MainActivity.showWhenMenu(anchor: View) {
    PopupMenu(this, anchor).apply {
        listOf(R.string.when_now, R.string.when_leave_at, R.string.when_arrive_by).forEachIndexed { index, label ->
            menu.add(1, index, index, label).apply {
                isCheckable = true
                isChecked = index == when (travelTime?.arriveBy) { null -> 0; false -> 1; true -> 2 }
            }
        }
        setOnMenuItemClickListener { item ->
            if (item.itemId == 0) travelAt(null) else pickTravelTime(arriveBy = item.itemId == 2)
            true
        }
        show()
    }
}

private fun MainActivity.pickTravelTime(arriveBy: Boolean) {
    lifecycleScope.launch {
        // The timetables take seconds to read the first time.
        val last = withContext(Dispatchers.Default) {
            maxOf(trainIndex.lastDate, (application as MatoApplication).busTimetable?.lastDate ?: LocalDate.MIN)
        }
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) askTravelTime(arriveBy, last)
    }
}

private fun MainActivity.askTravelTime(arriveBy: Boolean, last: LocalDate) {
    val form = DialogPickTimeBinding.inflate(layoutInflater)
    val now = TrainIndex.now()
    // No further than the timetables go: past their end every search would come up empty.
    val today = now.toLocalDate()
    val days = (0..DAYS_AHEAD).map { today.plusDays(it) }.filter { it == today || it <= last }
    var day = days.first()
    val chosen = travelTime?.at?.takeIf { it.isAfter(now) && it.toLocalDate() in days }
        ?: now.plusHours(1).let { it.plusMinutes((60L - it.minute) % 5) }.takeIf { it.toLocalDate() in days }
        // Late on the last day known, an hour on is a day that is not on offer.
        ?: now
    form.pickTimeDay.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, days.map(::dayName)))
    fun choose(date: LocalDate) {
        day = date
        form.pickTimeDay.setText(dayName(date), false)
    }
    choose(chosen.toLocalDate())
    form.pickTimeDay.setOnItemClickListener { _, _, position, _ -> choose(days[position]) }
    form.pickTimeClock.setIs24HourView(true)
    form.pickTimeClock.hour = chosen.hour
    form.pickTimeClock.minute = chosen.minute
    MaterialAlertDialogBuilder(this)
        .setTitle(if (arriveBy) R.string.when_arrive_by else R.string.when_leave_at)
        .setView(form.root)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(android.R.string.ok) { _, _ ->
            // A time typed in counts only once its field is left.
            form.pickTimeClock.clearFocus()
            val at = day.atTime(LocalTime.of(form.pickTimeClock.hour, form.pickTimeClock.minute))
            if (at.isBefore(TrainIndex.now().minusMinutes(1))) {
                snackbar(R.string.planned_past, Snackbar.LENGTH_LONG).show()
            } else travelAt(TravelTime(at, arriveBy))
        }
        .show()
}

internal fun MainActivity.travelAt(time: TravelTime?) {
    if (time == travelTime) return
    travelTime = time
    updateWhenChip()
    replanForPreset()
}

internal fun MainActivity.updateWhenChip() {
    val time = travelTime
    val label = if (time == null) getString(R.string.when_now) else {
        val clock = time.at.format(CLOCK)
        val named = if (time.at.toLocalDate() == TrainIndex.now().toLocalDate()) clock
            else "$clock · ${dayName(time.at.toLocalDate())}"
        getString(if (time.arriveBy) R.string.when_arrive_chip else R.string.when_leave_chip, named)
    }
    binding.whenChip.text = label
    binding.whenChip.contentDescription = getString(R.string.when_change, label)
}

private fun MainActivity.dayName(date: LocalDate): String = when (date) {
    TrainIndex.now().toLocalDate() -> getString(R.string.when_today)
    TrainIndex.now().toLocalDate().plusDays(1) -> getString(R.string.when_tomorrow)
    else -> date.format(DateTimeFormatter.ofPattern("EEE d MMM", resources.configuration.locales[0]))
}

/** Plans for [time] from the timetables alone: the buses, the metro, and the trains when wanted. */
internal suspend fun MainActivity.planForLater(
    time: TravelTime, destination: String, origin: Pair<Double, Double>, address: Pair<Double, Double>,
    walks: Pair<WalkGraph.Distances, WalkGraph.Distances>, searchTrains: Boolean, preference: WalkingPreference
) {
    walkingFromOrigin = walks.first
    walkingFromDestination = walks.second
    val app = application as MatoApplication
    val (plan, busesKnown) = withContext(Dispatchers.Default) {
        val times = app.busTimetable
        LaterPlanner(transitIndex, times, trainIndex).plan(time,
            timetableQuery(origin, address, walks, searchTrains, preference)) to (times?.covers(time.at) == true)
    }
    lineAlerts = emptyMap()
    laterBusesKnown = busesKnown
    val walkSeconds = directWalkingDistance(address.first, address.second) / DepartureTiming.WALK_METRES_PER_SECOND
    // Setting off at a time, the wait for the ride counts. To arrive by one, only how long before it the rider leaves.
    fun worth(seconds: Float, offset: Float) = worthTaking(if (time.arriveBy) seconds - offset else seconds, walkSeconds)
    val options = plan.options.filter { worth(it.totalSeconds, leaveOffset(it.bus, it.mixed, null)) }
    val train = plan.train?.takeIf { worth(it.estimatedTotalSeconds, leaveOffset(null, null, it)) }
    val trainFirst = train != null && (plan.trainFirst || options.isEmpty())
    when {
        train != null || options.isNotEmpty() -> {
            val rides = options.map { it.asTrip(plan.from) }
            val rail = listOfNotNull(train?.let { Trip(train = it, from = plan.trainFrom) })
            showTrips(destination, address, if (trainFirst) rail + rides else rides + rail, null,
                note = if (busesKnown) R.string.when_from_timetable else R.string.when_no_buses)
        }
        walkSeconds <= LONGEST_WALK_ALONE_SECONDS -> showWalkingOnly(destination, address,
            if (plan.train != null || plan.options.isNotEmpty()) R.string.no_ride_beats_walking else R.string.planned_none, null)
        else -> showJourneyMessage(getString(R.string.planned_none), R.drawable.ic_info,
            MessageAction(R.string.when_now) { travelAt(null) })
    }
}

private fun MainActivity.timetableQuery(
    origin: Pair<Double, Double>, address: Pair<Double, Double>, walks: Pair<WalkGraph.Distances, WalkGraph.Distances>,
    searchTrains: Boolean, preference: WalkingPreference
) = LaterQuery(origin, address, walks.first::estimatedMetresTo, walks.second::estimatedMetresTo,
    { startLat, startLon, endLat, endLon ->
        offlineCity.shortWalkMetres(startLat, startLon, endLat, endLon, maxMetres = JourneyPlanner.STATION_WALK_METRES)
            ?: Float.POSITIVE_INFINITY
    }, preference, searchTrains)

/**
 * What the timetable offers someone leaving now, and the moment its times count from. Only for when no
 * live bus will do: this is what reads the bus timetable, which takes seconds the first time.
 */
internal suspend fun MainActivity.timetableRides(
    origin: Pair<Double, Double>, address: Pair<Double, Double>, walks: Pair<WalkGraph.Distances, WalkGraph.Distances>,
    searchTrains: Boolean, preference: WalkingPreference
): Triple<LocalDateTime, Long, List<JourneyOption>> = withContext(Dispatchers.Default) {
    val times = (application as MatoApplication).busTimetable
    val from = TrainIndex.now().truncatedTo(ChronoUnit.SECONDS)
    val startedAt = SystemClock.elapsedRealtime()
    Triple(from, startedAt, LaterPlanner(transitIndex, times, trainIndex)
        .ridesFrom(from, timetableQuery(origin, address, walks, searchTrains, preference)))
}

/** Whether the ride on screen, for now, is one the timetable had to stand in for. */
internal val MainActivity.ridesByTimetable: Boolean
    get() = travelTime == null && journeyChoice?.scheduled == true

/**
 * The time of day that the times of such a ride count from. It moves on exactly as they do, so that a
 * bus due at 22:24 is not at 22:23 every other time it is drawn.
 */
internal fun MainActivity.timetableClock(): LocalDateTime {
    val from = plannedFrom ?: return TrainIndex.now()
    val asOf = journeyTimesAsOf ?: return from
    return from.plus(asOf - (optionsPlannedAt ?: asOf), ChronoUnit.MILLIS)
}

/** When to leave and when it gets there, for a journey planned for later: by the ride, or on foot. */
internal fun MainActivity.plannedSummary(time: TravelTime): String {
    val from = plannedFrom.takeIf { !walkingMode && (journeyChoice != null || trainJourneyChoice != null) }
    val walk = directWalkingSeconds.toLong()
    val leave = from?.plusSeconds(rideLeaveOffset().toLong())
        ?: if (time.arriveBy) time.at.minusSeconds(walk) else time.at
    val arrive = from?.plusSeconds(transitSeconds().toLong())
        ?: if (time.arriveBy) time.at else time.at.plusSeconds(walk)
    val day = if (leave.toLocalDate() == TrainIndex.now().toLocalDate()) "" else dayName(leave.toLocalDate()) + " · "
    return day + getString(R.string.planned_summary, leave.format(CLOCK), arrive.format(CLOCK))
}

/** How long the rider can wait before setting off for a ride planned for later; nothing for one now. */
internal fun MainActivity.rideLeaveOffset(): Float =
    if (travelTime == null) 0f else leaveOffset(journeyChoice, mixedJourneyChoice, trainJourneyChoice)
