package it.mato.livebus

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.DynamicDrawableSpan
import android.text.style.ImageSpan
import android.text.style.ReplacementSpan
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.tabs.TabLayout
import it.mato.livebus.databinding.ItemRadarBusBinding
import it.mato.livebus.databinding.ItemTripBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.util.GeoPoint
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private const val RADAR_TAB = "radar_tab"
// How many buses of the radar the map makes room for: a later one can still be right across town.
private const val RADAR_FRAMED = 3
private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")

/** What the journey panel shows: the trips to pick from, the buses that bring the rider closer, or one trip (or a message). */
internal enum class PanelView { TRIPS, RADAR, STEPS }

internal val MainActivity.panelView: PanelView get() = when {
    openRide != null || trips.isEmpty() -> PanelView.STEPS
    radarTab -> PanelView.RADAR
    else -> PanelView.TRIPS
}

internal fun MainActivity.setupTrips() {
    val preferences = getSharedPreferences(MainActivity.JOURNEY_STORE, Context.MODE_PRIVATE)
    radarTab = preferences.getBoolean(RADAR_TAB, false)
    binding.panelTabs.getTabAt(if (radarTab) 1 else 0)?.select()
    binding.panelTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
        override fun onTabSelected(tab: TabLayout.Tab) {
            radarTab = tab.position == 1
            preferences.edit().putBoolean(RADAR_TAB, radarTab).apply()
            showMenuValues()
            showPanelParts()
            renderVehicles()
            if (radarTab) refreshRadar(frame = true) else frameCurrentJourney()
        }
        override fun onTabUnselected(tab: TabLayout.Tab) = Unit
        override fun onTabReselected(tab: TabLayout.Tab) = Unit
    })
    binding.tripBackButton.setOnClickListener { backToTrips() }
    showMenuValues()
}

/** The side menu's switch between the two tabs, there before a destination is chosen too. */
internal fun MainActivity.toggleRadar() {
    binding.panelTabs.getTabAt(if (radarTab) 0 else 1)?.select()
}

/** Shows the parts of the panel that belong to what it is showing, and puts the others away. */
internal fun MainActivity.showPanelParts() {
    val view = panelView
    // Without a list the panel is a message or a journey of its own, and has everything on it.
    val whole = trips.isEmpty()
    binding.panelTabs.isVisible = view != PanelView.STEPS
    binding.journeyHeadline.isVisible = view == PanelView.STEPS
    binding.tripBackButton.isVisible = view == PanelView.STEPS && !whole
    binding.stepsPart.isVisible = view == PanelView.STEPS
    binding.tripList.isVisible = view == PanelView.TRIPS
    val gone = view == PanelView.STEPS && openGone
    binding.tripNote.isVisible = gone || view == PanelView.TRIPS && tripNote != null
    if (gone) binding.tripNote.setText(R.string.trip_gone) else tripNote?.let { binding.tripNote.setText(it) }
    binding.radarPart.isVisible = view == PanelView.RADAR
    val settings = whole || view == PanelView.TRIPS
    // On board there is nothing left to choose.
    binding.includeTrainsSwitch.isVisible = settings && !rideShown
    binding.lessWalkingSwitch.isVisible = settings && !rideShown
    binding.locationSettingsButton.isVisible = settings && messageAction != null
    updateRouteCard()
    updateJourneyNotice()
    updateReminderPill()
}

/**
 * Lists [rides], the best first, with the walk among them. Their times count from the elapsed-realtime
 * [asOf], or stand still when that is null. The first is drawn on the map; one the rider had opened stays
 * open when it is still among them. [note] goes under the list, with an [action] to get past it.
 */
internal fun MainActivity.showTrips(
    destination: String, address: Pair<Double, Double>, rides: List<Trip>, asOf: Long?, frame: Boolean = true,
    @StringRes note: Int? = null, action: MessageAction? = null
) {
    // Already on the way there: the ride is what they want to see.
    if (ridingTo(address)) {
        plannedDestination = destination to address
        showRide()
        return
    }
    rideShown = false
    val sameDestination = plannedDestination?.second == address
    // Where the rider came from is not a place to remember going to.
    if (destination.trim() != myLocationLabel) recentDestinations.add(destination, address.first, address.second)
    plannedDestination = destination to address
    measureWholeWalk(address)
    trips = Trips.withWalk(Trips.simplerFirst(Trips.withoutDetours(rides)), directWalkingSeconds, LONGEST_WALK_ALONE_SECONDS,
        ahead = travelTime != null, keepSlower = walkingPreference == WalkingPreference.LESS)
    if (rides.isNotEmpty() && trips.singleOrNull()?.onFoot == true) walkingOnlyReason = R.string.no_ride_beats_walking
    tripsAsOf = asOf
    optionsPlannedAt = asOf
    tripNote = note
    // A trip being read stays put, even when the new plan has no place for it: it says so instead.
    openRide = openRide?.takeIf { sameDestination }?.let { open -> trips.firstOrNull { it.sameRide(open) } ?: open }
    // After a rebuild: the same bus if it is still there, else the same lines.
    tripToReopen?.let { wanted ->
        tripToReopen = null
        openRide = trips.firstOrNull { it.signature() == wanted }
            ?: trips.firstOrNull { !it.onFoot && it.signature().substringBefore('|') == wanted.substringBefore('|') }
    }
    if (openGone) {
        renderTrips()
        showPanelParts()
        refreshRadar(frame)
        return
    }
    showTrip(openRide ?: trips.first(), asOf, frame)
    offer(action)
    note?.let { binding.tripNote.setText(it) }
    renderTrips()
    showPanelParts()
    refreshRadar(frame)
}

/** Whether the trip being read is no longer among the ones there are. */
private val MainActivity.openGone: Boolean get() = openRide?.let { open -> trips.none { it.sameRide(open) } } == true

/** Puts [trip] on the map and its steps in the panel, whether or not they are what the panel shows. */
private fun MainActivity.showTrip(trip: Trip, asOf: Long?, frame: Boolean) {
    val (destination, address) = plannedDestination ?: return
    plannedFrom = trip.from
    journeyTimesAsOf = asOf
    // Drawing a journey takes the button under the list away, and the list is still there.
    val action = messageAction
    if (trip.onFoot) showWalk(address, frame)
    else displayJourney(destination, address, trip.bus, trip.train, trip.mixed, frame, remember = false)
    offer(action)
    updateJourneyTimes()
}

/** Opens the steps of [trip], whose times count from [asOf]. */
internal fun MainActivity.openTrip(trip: Trip, asOf: Long? = tripsAsOf) {
    openRide = trip
    showTrip(trip, asOf, frame = true)
    showPanelParts()
    journeySheet.state = BottomSheetBehavior.STATE_COLLAPSED
}

/** From the steps of one trip back to the list, or the radar, it was picked from. */
internal fun MainActivity.backToTrips() {
    openRide = null
    showTrip(trips.firstOrNull() ?: return, tripsAsOf, frame = true)
    renderTrips()
    showPanelParts()
    journeySheet.state = BottomSheetBehavior.STATE_COLLAPSED
    refreshRadar(frame = true)
}

/**
 * Moves the times of the list on, like those of the journey on screen, and drops the trips that can no
 * longer be made. True when there were any, and the rider is looking at the list.
 */
internal fun MainActivity.moveTrips(tracked: List<TrackedVehicle>?): Boolean {
    val asOf = tripsAsOf ?: return false
    if (trips.isEmpty()) return false
    val now = SystemClock.elapsedRealtime()
    val moved = trips.map { it.moved((now - asOf) / 1000f, tracked) }
    tripsAsOf = now
    val left = moved.filter { !it.lost }.map { it.trip }
    // With none left the list stands until there is a new one to put in its place.
    trips = left.ifEmpty { moved.map { it.trip } }
    if (panelView == PanelView.TRIPS) renderTrips() else showPanelParts()
    return left.size < moved.size && panelView != PanelView.STEPS
}

private fun MainActivity.renderTrips() {
    val tags = Trips.tags(trips, directWalkingSeconds)
    // The same rows with newer times: a rebuilt list would lose TalkBack's place in it.
    while (binding.tripList.childCount > trips.size) binding.tripList.removeViewAt(binding.tripList.childCount - 1)
    trips.forEachIndexed { index, trip ->
        val row = binding.tripList.getChildAt(index)?.let(ItemTripBinding::bind)
            ?: ItemTripBinding.inflate(layoutInflater, binding.tripList, true).also { added ->
                added.root.setOnClickListener { trips.getOrNull(index)?.let { openTrip(it) } }
            }
        val total = if (trip.onFoot) directWalkingSeconds else trip.travelSeconds()
        val minutes = getString(R.string.trip_minutes, ceilMinutes(total))
        val times = tripTimes(trip)
        val tag = when (tags[index]) {
            TripTag.FASTEST -> getString(R.string.option_fastest)
            TripTag.LEAST_WALKING -> getString(R.string.option_least_walking)
            null -> null
        }
        val spoken = listOfNotNull(spokenLegs(trip), minutes, times, tag).joinToString(". ")
        if (row.root.contentDescription?.toString() == spoken) return@forEachIndexed
        row.root.contentDescription = spoken
        row.tripLegs.text = drawnLegs(trip, row.tripLegs.textSize)
        row.tripMinutes.text = minutes
        row.tripTimes.text = times
        row.tripTag.text = tag
        row.tripTag.isVisible = tag != null
    }
}

/** When to leave, when it gets there, and what says so: positions, a timetable or some of each. */
private fun MainActivity.tripTimes(trip: Trip): String {
    val time = travelTime
    if (time != null) {
        val walk = directWalkingSeconds.toLong()
        val leave = if (!trip.onFoot) (trip.from ?: time.at).plusMinutes(trip.leaveInMinutes().toLong())
            else if (time.arriveBy) time.at.minusSeconds(walk) else time.at
        val arrive = if (trip.onFoot) leave.plusSeconds(walk) else (trip.from ?: time.at).plusSeconds(trip.totalSeconds.toLong())
        return getString(R.string.planned_summary, leave.format(CLOCK), arrive.format(CLOCK))
    }
    val arrive = getString(R.string.journey_arrive,
        clockIn(if (trip.onFoot) directWalkingSeconds else trip.totalSeconds))
    if (trip.onFoot) return arrive
    val wait = trip.leaveInMinutes()
    val leave = if (wait < 1) getString(R.string.trip_leave_now) else getString(R.string.trip_leave_in, wait)
    val source = getString(when {
        !trip.live -> R.string.trip_timetable
        trip.timetabled -> R.string.trip_partly_live
        else -> R.string.trip_live
    })
    return getString(R.string.trip_times, leave, arrive.replaceFirstChar { it.lowercase() }, source)
}

private fun clockIn(seconds: Float) = TrainIndex.now().plusSeconds(seconds.toLong()).format(CLOCK)

private fun MainActivity.spokenLegs(trip: Trip): String =
    if (trip.onFoot) getString(R.string.trip_on_foot) else trip.legs().joinToString(", ") { leg ->
        leg.line?.let { getString(R.string.line_name, it) }
            ?: getString(R.string.trip_walk_minutes, ceilMinutes(leg.metres / DepartureTiming.WALK_METRES_PER_SECOND))
    }

/** The walks as a little figure with their minutes, the rides as the line's number on its colour. */
private fun MainActivity.drawnLegs(trip: Trip, size: Float): CharSequence = SpannableStringBuilder().apply {
    val align = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) DynamicDrawableSpan.ALIGN_CENTER
        else DynamicDrawableSpan.ALIGN_BOTTOM
    fun figure() = append(" ", ImageSpan(JourneyGuideRenderer.sizedIcon(this@drawnLegs, R.drawable.ic_walk, size * 1.1f,
        R.color.muted), align), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    if (trip.onFoot) {
        figure()
        append("  ").append(getString(R.string.trip_on_foot))
        return@apply
    }
    trip.legs().forEachIndexed { index, leg ->
        if (index > 0) append(" › ")
        if (leg.line == null) {
            figure()
            append(ceilMinutes(leg.metres / DepartureTiming.WALK_METRES_PER_SECOND).toString())
        } else {
            append(leg.line, LineBadge(getColor(when (leg.kind) {
                StepKind.TRAIN -> R.color.train_blue
                StepKind.METRO -> R.color.metro_red
                else -> R.color.deep_green
            }), getColor(R.color.card), resources.displayMetrics.density), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}

/** A line's number on a rounded plate of its colour. */
private class LineBadge(private val plate: Int, private val ink: Int, private val density: Float) : ReplacementSpan() {
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, metrics: Paint.FontMetricsInt?): Int {
        metrics?.let { paint.getFontMetricsInt(it) }
        return (width(paint, text, start, end) + 12 * density).roundToInt()
    }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val edges = paint.fontMetrics
        val before = paint.color
        paint.color = plate
        canvas.drawRoundRect(RectF(x, y + edges.ascent, x + width(paint, text, start, end) + 12 * density, y + edges.descent),
            4 * density, 4 * density, paint)
        paint.color = ink
        bold(paint) { canvas.drawText(text, start, end, x + 6 * density, y.toFloat(), paint) }
        paint.color = before
    }

    private fun width(paint: Paint, text: CharSequence, start: Int, end: Int) =
        bold(paint) { paint.measureText(text, start, end) }

    private fun <T> bold(paint: Paint, block: () -> T): T {
        val before = paint.isFakeBoldText
        paint.isFakeBoldText = true
        return block().also { paint.isFakeBoldText = before }
    }
}

/** Looks again for the buses that bring the rider closer, while the radar is open. */
internal fun MainActivity.refreshRadar(frame: Boolean = false) {
    if (panelView != PanelView.RADAR) return
    val destination = plannedDestination?.second ?: return
    val fromStart = walkingFromOrigin
    val fromDestination = walkingFromDestination
    radarJob?.cancel()
    if (travelTime != null || fromStart == null || fromDestination == null) {
        radarBuses = emptyList()
        renderRadar(if (travelTime != null) R.string.radar_only_now else R.string.radar_no_buses)
        renderVehicles()
        if (frame) frameCurrentJourney()
        return
    }
    val way = Radar.Way(startPoint.latitude to startPoint.longitude, destination, fromStart::estimatedMetresTo,
        fromDestination::estimatedMetresTo, directWalkingMetres)
    val spare = AlertPreferences.spareMinutes(this)
    radarJob = lifecycleScope.launch {
        val now = SystemClock.elapsedRealtime()
        val age = (now - trackedAt) / 1000f
        // Positions this old say where the buses were, not which one is coming.
        val fleet = if (age > GttRepository.MAX_POSITION_AGE_SECONDS) emptyList() else trackedFleet
        val closing = withContext(Dispatchers.Default) {
            Radar.closing(fleet, age, way, spare)
        }
        if (panelView != PanelView.RADAR) return@launch
        radarBuses = closing
        radarAt = now
        renderRadar(if (fleet.isEmpty()) R.string.radar_no_buses else R.string.radar_none)
        renderVehicles()
        if (frame) frameCurrentJourney()
    }
}

/** Lists the buses of the radar, or says with [empty] why there are none. */
private fun MainActivity.renderRadar(@StringRes empty: Int) {
    val list = binding.radarList
    binding.radarNote.setText(if (radarBuses.isEmpty()) empty else R.string.radar_note)
    while (list.childCount > radarBuses.size) list.removeViewAt(list.childCount - 1)
    radarBuses.forEachIndexed { index, bus ->
        val row = list.getChildAt(index)?.let(ItemRadarBusBinding::bind)
            ?: ItemRadarBusBinding.inflate(layoutInflater, list, true).also { added ->
                added.root.setOnClickListener { radarBuses.getOrNull(index)?.let { openRadarBus(it.ride.vehicle.id) } }
            }
        val ride = bus.ride
        val headsign = TransitIndex.readableCase(ride.pattern.headsign)
        val eta = ceilMinutes(ride.boardingEtaSeconds)
        val sooner = (bus.savedSeconds / 60f).toInt()
        row.radarLine.text = ride.pattern.route
        row.radarHeadsign.text = headsign
        row.radarEta.text = getString(R.string.stop_arrival_eta, eta)
        val atTheDoor = ride.destinationWalkMetres < DepartureTiming.AT_STOP_METRES
        val afterWalk = ceilMinutes(ride.destinationWalkMetres / DepartureTiming.WALK_METRES_PER_SECOND)
        row.radarSaving.text = getString(if (atTheDoor) R.string.radar_all_the_way else R.string.radar_sooner, sooner)
        row.radarAfterWalk.isVisible = !atTheDoor
        row.radarAfterWalk.text = getString(R.string.radar_after_walk, afterWalk)
        row.radarStop.text = getString(R.string.incoming_bus_stop, TransitIndex.cleanStopName(ride.boardAt.name),
            ceilMinutes(ride.walkingMetres / DepartureTiming.WALK_METRES_PER_SECOND))
        row.radarArrive.text = getString(R.string.radar_arrive, clockIn(ride.estimatedTotalSeconds))
        row.radarFirst.isVisible = bus.first
        row.root.contentDescription = listOfNotNull(getString(R.string.stop_arrival_row, ride.pattern.route, headsign, eta),
            row.radarSaving.text, getString(R.string.radar_after_walk_spoken, afterWalk).takeUnless { atTheDoor },
            row.radarStop.text, row.radarArrive.text,
            getString(R.string.radar_first).takeIf { bus.first }).joinToString(". ")
    }
}

/** Shows the rider, the stop to walk to, the bus and where to get off it, all at once. */
internal fun MainActivity.openRadarBus(vehicleId: String) {
    val bus = radarBuses.firstOrNull { it.ride.vehicle.id == vehicleId } ?: return
    openTrip(Trip(bus = bus.ride), radarAt)
}

/** What the map makes room for with the radar open. */
internal fun MainActivity.radarPoints(): List<GeoPoint> = radarBuses.take(RADAR_FRAMED).flatMap {
    listOf(GeoPoint(it.ride.vehicle.latitude, it.ride.vehicle.longitude),
        GeoPoint(it.ride.boardAt.latitude, it.ride.boardAt.longitude))
}

/** The row the panel at rest reaches down to: the third, or as many as leave the map half the screen. */
internal fun MainActivity.lastRowAtRest(): View? {
    val list: ViewGroup = when (panelView) {
        PanelView.TRIPS -> binding.tripList
        PanelView.RADAR -> binding.radarList
        PanelView.STEPS -> return null
    }
    if (list.childCount == 0) return binding.radarNote.takeIf { panelView == PanelView.RADAR }
    val room = binding.coordinator.height / 2 - binding.journeyHandle.height - binding.journeyHeader.height -
        (if (binding.journeyChoices.isVisible) binding.journeyChoices.height else 0)
    var last = list.getChildAt(0)
    for (index in 1 until minOf(ROWS_AT_REST, list.childCount)) {
        val row = list.getChildAt(index)
        if (row.bottom > room) break
        last = row
    }
    return last
}

private const val ROWS_AT_REST = 3

internal fun JourneyOption.asTrip(from: LocalDateTime? = null) = Trip(bus = bus, mixed = mixed, from = from)
