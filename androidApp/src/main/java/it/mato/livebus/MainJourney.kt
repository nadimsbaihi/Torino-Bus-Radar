package it.mato.livebus

import java.time.LocalDateTime
import androidx.annotation.StringRes
import android.content.ActivityNotFoundException
import android.content.Intent
import android.location.Location
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.annotation.DrawableRes
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.chip.Chip
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.util.GeoPoint
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

internal const val INCLUDE_TRAINS = "include_trains"
private const val WALKING_METRES_PER_SECOND = 1.2f
// A ride is not offered when it takes more than 1.5 times the walk and 15 minutes more.
private const val WORTH_WALK_FACTOR = 1.5f
private const val WORTH_WALK_SLACK_SECONDS = 15 * 60f
// Beyond this a walk is no stand-in for a ride that could not be found.
internal const val LONGEST_WALK_ALONE_SECONDS = 90 * 60f
private const val NOTICES_PER_LINE = 2
// A walk longer than this is not worth mentioning beside a quicker ride.
private const val WALK_WORTH_MENTIONING_SECONDS = 60 * 60f
private const val WALKING_STREET_FACTOR = 1.2f
private const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"

internal fun MainActivity.replanForPreset() {
    if (!binding.destinationInput.text.isNullOrBlank() &&
        (directDestination != null || planningJob?.isActive == true)) findDestinationRoute()
}

internal fun MainActivity.findDestinationRoute(@StringRes message: Int = R.string.finding_address) {
    val destination = binding.destinationInput.text.toString().trim()
    val searchTrains = includeTrains
    val preference = walkingPreference
    // Planned again after the time chosen has gone by, the journey is one for now.
    if (travelTime?.at?.isBefore(TrainIndex.now().minusMinutes(1)) == true) {
        travelTime = null
        updateWhenChip()
    }
    val later = travelTime
    if (destination.isBlank()) {
        binding.destinationLayout.error = getString(R.string.enter_destination)
        binding.destinationInput.requestFocus()
        getSystemService(InputMethodManager::class.java)
            .showSoftInput(binding.destinationInput, InputMethodManager.SHOW_IMPLICIT)
        return
    }
    currentFocus?.let {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0)
        it.clearFocus()
    }
    planningJob?.cancel()
    // It would write the old journey's times into the new one's panel.
    walkMeasureJob?.cancel()
    planningJob = lifecycleScope.launch {
        val started = SystemClock.elapsedRealtime()
        journeyTimesAsOf = null
        binding.searchProgress.visibility = View.VISIBLE
        journeyOptions = emptyList()
        showOptionsRow(false)
        journeyChoice = null
        trainJourneyChoice = null
        mixedJourneyChoice = null
        laterBuses = emptyList()
        walkingFromOrigin = null
        walkingFromDestination = null
        plannedFrom = null
        selectedRoute = null
        selectedPattern = null
        highlightedVehicleId = null
        directDestination = lastGeocodedAddress?.takeIf { it.first == destination }?.second
            ?.let { GeoPoint(it.first, it.second) }
        showJourneyMessage(getString(message))
        binding.journeyTitle.setText(R.string.planning_journey)
        renderVehicles()
        try {
            coroutineScope {
                val chosenStart = customStart
                val originTask = async {
                    timed("location") {
                        chosenStart?.let { Location("custom").apply {
                            latitude = it.point.latitude
                            longitude = it.point.longitude
                        } } ?: obtainLocation()
                    }
                }
                val addressTask = async { timed("geocode") { geocode(destination) } }
                val vehiclesTask = if (later != null) null else async {
                    timed("vehicles") {
                        try {
                            Result.success(inService(repository.vehicles()))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Result.failure<List<LiveVehicle>>(error)
                        }
                    }
                }
                val lineAlertsTask = if (later != null) null else async<Map<String, List<String>>> {
                    try {
                        repository.lineAlerts()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(MainActivity.TAG, "Line alerts unavailable", error)
                        emptyMap()
                    }
                }
                val address = addressTask.await()
                if (address == null) {
                    originTask.cancel()
                    vehiclesTask?.cancel()
                    lineAlertsTask?.cancel()
                    showJourneyMessage(getString(R.string.address_not_found))
                    binding.destinationInput.showDropDown()
                    joinSearchBarToSuggestions()
                    return@coroutineScope
                }
                directDestination = GeoPoint(address.first, address.second)
                refreshSavedPlaceButton()
                renderVehicles()
                // A map not laid out yet, as after a rotation, would play the move later, over the journey's framing.
                if (binding.map.isLayoutOccurred) binding.map.controller.animateTo(directDestination)
                else binding.map.controller.setCenter(directDestination)
                val origin = originTask.await()
                if (origin == null) {
                    vehiclesTask?.cancel()
                    lineAlertsTask?.cancel()
                    showLocationHint()
                    return@coroutineScope
                }
                // One origin snapshot is used for both planners and their walking legs.
                if (chosenStart == null) currentLocation = GeoPoint(origin.latitude, origin.longitude)
                val walkingTask = async(Dispatchers.Default) {
                    timed("walking") {
                        val city = offlineCity
                        city.walkingDistancesFrom(origin.latitude, origin.longitude) to
                            city.walkingDistancesFrom(address.first, address.second)
                    }
                }
                if (later != null) {
                    planForLater(later, destination, origin.latitude to origin.longitude, address,
                        walkingTask.await(), searchTrains, preference)
                    return@coroutineScope
                }
                val planningTime = TrainIndex.now()
                val trainTask = async(Dispatchers.Default) {
                    timed("trains") {
                        // The metro is always on offer; the trains only when the rider wants them.
                        val scheduled = if (searchTrains) trainIndex else trainIndex.metroOnly
                        val (fromOrigin, fromDestination) = walkingTask.await()
                        scheduled.planScheduledJourney(
                            origin.latitude, origin.longitude, address.first, address.second,
                            now = planningTime,
                            walkFromOrigin = fromOrigin::estimatedMetresTo,
                            walkFromDestination = fromDestination::estimatedMetresTo,
                            walkingPreference = preference
                        )
                    }
                }
                val vehicleResult = vehiclesTask!!.await()
                val journeyVehicles = vehicleResult.getOrDefault(emptyList())
                liveVehicles = journeyVehicles
                if (vehicleResult.isSuccess) updateLiveStatus()
                else setLiveStatus(getString(R.string.feed_unavailable), R.color.warning)
                feedDown = vehicleResult.isFailure
                var shown = false
                var hasMatchedVehicles = false
                val (fromOrigin, fromDestination) = walkingTask.await()
                walkingFromOrigin = fromOrigin
                walkingFromDestination = fromDestination
                val walkSeconds = directWalkingDistance(address.first, address.second) /
                    WALKING_METRES_PER_SECOND
                val plannedAt = SystemClock.elapsedRealtime()
                val options = withContext(Dispatchers.Default) {
                    timed("journeys") {
                        hasMatchedVehicles = journeyVehicles.any { transitIndex.matchDirection(it) != null }
                        // Also what a reminder for the next bus of the line goes by.
                        val fleet = transitIndex.trackVehicles(journeyVehicles)
                        trackedFleet = fleet
                        trackedAt = SystemClock.elapsedRealtime()
                        journeyPlanner.plan(JourneyQuery(
                            origin.latitude, origin.longitude, address.first, address.second,
                            journeyVehicles,
                            walkFromOrigin = fromOrigin::estimatedMetresTo,
                            walkFromDestination = fromDestination::estimatedMetresTo,
                            walkBetweenStops = { startLat, startLon, endLat, endLon ->
                                offlineCity.shortWalkMetres(startLat, startLon, endLat, endLon,
                                    maxMetres = JourneyPlanner.STATION_WALK_METRES)
                                    ?: Float.POSITIVE_INFINITY
                            },
                            walkingPreference = preference,
                            trainsAt = planningTime,
                            includeTrains = searchTrains,
                            tracked = fleet
                        ), onDirectJourney = { direct ->
                            withContext(Dispatchers.Main) {
                                val trainChoice = trainTask.await()
                                    ?.takeIf { worthTaking(it.estimatedTotalSeconds, walkSeconds) }
                                val bus = direct?.takeIf { worthTaking(it.estimatedTotalSeconds, walkSeconds) }
                                if (bus != null || trainChoice != null) {
                                    displayJourney(destination, address, bus, trainChoice, frame = true)
                                    JourneyGuideRenderer.appendNote(binding.sharedDirections,
                                        getString(R.string.checking_transfers))
                                    shown = true
                                }
                            }
                        })
                    }
                }
                lineAlerts = lineAlertsTask!!.await()
                val plannedTrain = trainTask.await()
                val trainChoice = plannedTrain?.takeIf { worthTaking(it.estimatedTotalSeconds, walkSeconds) }
                val worthOptions = options.filter { worthTaking(it.totalSeconds, walkSeconds) }
                val busChoice = worthOptions.firstOrNull { it.bus != null }?.bus
                val mixedChoice = worthOptions.firstOrNull { it.mixed != null }?.mixed
                // Walking only wins against buses the planner could see: with the feed down or empty,
                // a slow metro or train is no reason to say nothing beats the walk.
                val busesKnown = vehicleResult.isSuccess && journeyVehicles.isNotEmpty() && hasMatchedVehicles
                // The timetable is asked last, and only when nothing else will do: a live bus always goes first.
                val (dueFrom, dueAt, due) = if (busChoice != null || trainChoice != null || mixedChoice != null) {
                    Triple(null, 0L, emptyList())
                } else timed("timetable") {
                    timetableRides(origin.latitude to origin.longitude, address, fromOrigin to fromDestination,
                        searchTrains, preference)
                }
                val worthDue = due.filter { worthTaking(it.totalSeconds, walkSeconds) }
                if (dueFrom != null && worthDue.isNotEmpty()) {
                    showTimetableOptions(destination, address, worthDue, dueFrom, dueAt,
                        if (vehicleResult.isFailure) R.string.timetable_feed_down else R.string.timetable_no_match)
                } else if (busChoice == null && trainChoice == null && mixedChoice == null && busesKnown &&
                    (plannedTrain != null || options.isNotEmpty() || due.isNotEmpty())) {
                    showWalkingOnly(destination, address)
                } else if (busChoice == null && trainChoice == null && mixedChoice == null &&
                    walkSeconds <= LONGEST_WALK_ALONE_SECONDS) {
                    // The walk needs no feed: better than an apology with nothing to go on.
                    showWalkingOnly(destination, address,
                        if (vehicleResult.isFailure) R.string.walk_feed_unavailable
                        else if (journeyVehicles.isEmpty()) R.string.walk_no_live_vehicles
                        else R.string.walk_no_match,
                        MessageAction(R.string.retry) { refreshJourney() })
                } else if (busChoice == null && trainChoice == null && mixedChoice == null) {
                    showJourneyMessage(getString(
                        if (vehicleResult.isFailure) R.string.journey_feed_unavailable
                        else if (journeyVehicles.isEmpty()) R.string.no_live_vehicles_now
                        else if (!hasMatchedVehicles) R.string.live_directions_unavailable
                        else R.string.no_direct_route
                    ), null, MessageAction(R.string.retry) { refreshJourney() })
                } else {
                    val before = shownRide()
                    showJourneyOptions(destination, address, worthOptions, trainChoice, frame = !shown)
                    if (shown && shownRide() != before) frameCurrentJourney()
                    // From here the times are kept current; every option's count from the same moment.
                    optionsPlannedAt = plannedAt
                    journeyTimesAsOf = plannedAt
                    updateJourneyTimes()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(MainActivity.TAG, "Journey planning failed", error)
            showJourneyMessage(getString(R.string.journey_failed), null,
                MessageAction(R.string.retry) { refreshJourney() })
        } finally {
            if (currentCoroutineContext()[Job] == planningJob) {
                binding.searchProgress.visibility = View.GONE
                automaticReplanPending = false
            }
            Log.d(MainActivity.TAG, "Journey total: ${SystemClock.elapsedRealtime() - started} ms")
        }
    }
}

/** What tells the ride on screen from another, whatever its times. */
private fun MainActivity.shownRide(): List<Any?> = listOf(walkingMode, journeyChoice?.vehicle?.id, journeyChoice?.boardAt?.id,
    journeyChoice?.destination?.id, journeyChoice?.secondLeg?.vehicle?.id, trainJourneyChoice?.number,
    trainJourneyChoice?.boardAt?.id, trainJourneyChoice?.departureSeconds)

private suspend fun <T> timed(label: String, block: suspend () -> T): T {
    val started = SystemClock.elapsedRealtime()
    try {
        return block()
    } finally {
        Log.d(MainActivity.TAG, "$label: ${SystemClock.elapsedRealtime() - started} ms")
    }
}

internal fun MainActivity.displayJourney(
    destination: String,
    address: Pair<Double, Double>,
    busChoice: JourneyChoice?,
    trainChoice: ScheduledTrainJourney?,
    frame: Boolean
) = displayJourney(destination, address, busChoice, trainChoice, null, frame)

/**
 * Shows the best journey among [options] (or the train, if that is better), with a chip for
 * each alternative the planner offers beside it.
 */
private fun MainActivity.showJourneyOptions(
    destination: String,
    address: Pair<Double, Double>,
    options: List<JourneyOption>,
    trainChoice: ScheduledTrainJourney?,
    frame: Boolean
) {
    journeyOptions = options
    plannedDestination = destination to address
    val best = options.firstOrNull()
    displayJourney(destination, address, best?.bus, trainChoice, best?.mixed, frame)
    // The best option weighs walking too, so it can lose to the walk while a quicker one beats it:
    // then the quickest ride is shown, not the walk.
    if (walkingMode && walkingIsFaster) {
        val quickest = options.filter { it.totalSeconds < directWalkingSeconds }.minByOrNull { it.totalSeconds }
        val train = trainChoice?.takeIf { it.estimatedTotalSeconds < directWalkingSeconds }
        if (train != null && (quickest == null || train.estimatedTotalSeconds < quickest.totalSeconds)) {
            displayJourney(destination, address, null, train, null, frame, remember = false)
        } else if (quickest != null) {
            displayJourney(destination, address, quickest.bus, null, quickest.mixed, frame, remember = false)
        }
    }
    selectedOption = options.indexOfFirst { option ->
        if (mixedJourneyChoice != null) option.mixed == mixedJourneyChoice
        else trainJourneyChoice == null && option.bus != null && option.bus == journeyChoice
    }
    renderJourneyOptionChips()
}

/** The rides that stand in for live ones, with [reason] for it; their times count from [from] / [plannedAt]. */
internal fun MainActivity.showTimetableOptions(
    destination: String, address: Pair<Double, Double>, options: List<JourneyOption>, from: LocalDateTime,
    plannedAt: Long, @StringRes reason: Int
) {
    timetableReason = reason
    plannedFrom = from
    optionsPlannedAt = plannedAt
    journeyTimesAsOf = plannedAt
    showJourneyOptions(destination, address, options, null, frame = true)
    updateJourneyTimes()
}

/** The journeys found for another time, the best first, with a chip for each. */
internal fun MainActivity.showLaterOptions(
    destination: String, address: Pair<Double, Double>, options: List<JourneyOption>
) {
    journeyOptions = options
    plannedDestination = destination to address
    val best = options.first()
    displayJourney(destination, address, best.bus, null, best.mixed, frame = true)
    selectedOption = 0
    if (walkingMode) {
        fun takes(option: JourneyOption) = option.totalSeconds - leaveOffset(option.bus, option.mixed, null)
        val quickest = options.minBy(::takes)
        if (takes(quickest) < directWalkingSeconds) {
            displayJourney(destination, address, quickest.bus, null, quickest.mixed, frame = true, remember = false)
            selectedOption = options.indexOf(quickest)
        }
    }
    renderJourneyOptionChips()
}

/** The rider picked another of the planner's options: show it, whatever the train would do. */
private fun MainActivity.selectJourneyOption(index: Int) {
    val option = journeyOptions.getOrNull(index) ?: return
    val (destination, address) = plannedDestination ?: return
    if (index == selectedOption) return
    // Asked for by name, it is shown even when walking is quicker.
    rideAnywayTo = GeoPoint(address.first, address.second)
    if (travelTime == null) journeyTimesAsOf = optionsPlannedAt
    displayJourney(destination, address, option.bus, null, option.mixed, frame = true, remember = false)
    selectedOption = index
    renderJourneyOptionChips()
    // It was planned with the others, a while ago by now.
    if (travelTime != null) return
    updateJourneyTimes()
}

/** The other journeys on offer and the label that names them come and go together. */
private fun MainActivity.showOptionsRow(show: Boolean) {
    binding.journeyOptions.visibility = if (show) View.VISIBLE else View.GONE
}

private fun MainActivity.renderJourneyOptionChips() {
    val group = binding.journeyOptions
    group.setOnCheckedStateChangeListener(null)
    group.removeAllViews()
    // Not while a train alone is showing (selectedOption is -1 then), nor for a single option or beside the walk.
    val show = journeyOptions.size > 1 && selectedOption >= 0 && !walkingMode
    showOptionsRow(show)
    if (!show) return
    journeyOptions.forEachIndexed { index, option ->
        val chip = Chip(this, null, com.google.android.material.R.attr.chipStyle).apply {
            id = View.generateViewId()
            text = optionLabel(option, optionMinutes(index))
            isCheckable = true
            isChecked = index == selectedOption
        }
        group.addView(chip)
        chip.setOnClickListener { selectJourneyOption(index) }
    }
}

internal fun MainActivity.displayJourney(
    destination: String,
    address: Pair<Double, Double>,
    busChoice: JourneyChoice?,
    trainChoice: ScheduledTrainJourney?,
    mixedChoice: MixedJourney?,
    frame: Boolean
) = displayJourney(destination, address, busChoice, trainChoice, mixedChoice, frame, remember = true)

internal fun MainActivity.displayJourney(
    destination: String,
    address: Pair<Double, Double>,
    busChoice: JourneyChoice?,
    trainChoice: ScheduledTrainJourney?,
    mixedChoice: MixedJourney?,
    frame: Boolean,
    remember: Boolean
) {
    binding.destinationLayout.error = null
    offer(null)
    // Where the rider came from is not a place to remember going to.
    if (remember && destination.trim() != myLocationLabel) {
        recentDestinations.add(destination, address.first, address.second)
    }
    val busScore = busChoice?.let {
        walkingPreference.score(it.estimatedTotalSeconds, it.totalWalkingMetres)
    } ?: Float.POSITIVE_INFINITY
    val trainScore = trainChoice?.let {
        walkingPreference.score(it.estimatedTotalSeconds, it.totalWalkingMetres)
    } ?: Float.POSITIVE_INFINITY
    val mixedScore = mixedChoice?.let {
        walkingPreference.score(it.estimatedTotalSeconds, it.totalWalkingMetres)
    } ?: Float.POSITIVE_INFINITY
    val useMixed = mixedChoice != null && mixedScore < minOf(busScore, trainScore)
    val useTrain = !useMixed && trainChoice != null && trainScore < busScore
    mixedJourneyChoice = if (useMixed) mixedChoice else null
    missingBusRefreshes = 0
    missingConnectionRefreshes = 0
    journeyChoice = if (useMixed) mixedChoice?.bus else if (useTrain) null else busChoice
    trainJourneyChoice = if (useMixed) mixedChoice?.train else if (useTrain) trainChoice else null
    val transitSeconds = mixedJourneyChoice?.estimatedTotalSeconds
        ?: trainJourneyChoice?.estimatedTotalSeconds
        ?: journeyChoice!!.estimatedTotalSeconds
    walkingMode = false
    directDestination = GeoPoint(address.first, address.second)
    directWalkingMetres = directWalkingDistance(address.first, address.second)
    directWalkingSeconds = directWalkingMetres / WALKING_METRES_PER_SECOND
    val choice = journeyChoice
    selectedRoute = choice?.pattern?.route
    selectedPattern = choice?.pattern
    highlightedVehicleId = null
    val wasShowingSteps = binding.journeyCard.visibility == View.VISIBLE &&
        binding.journeySteps.childCount > 0
    walkingIsFaster = directWalkingSeconds < transitSeconds - rideLeaveOffset()
    transitGuide = composeGuide()
    binding.journeyTitle.text = getString(R.string.transit_summary, minutes(transitSeconds - rideLeaveOffset()))
    showSummary(transitSeconds)
    JourneyGuideRenderer.render(this, layoutInflater, binding.journeySteps, binding.sharedDirections,
        transitGuide!!, ::openWalkingDirections)
    updateModeSwitch()
    refreshLaterBuses()
    showAlertRow()
    updateAlertButton()
    // A journey already pulled open stays open through live updates; a new one starts at the peek.
    showJourneySheet(if (wasShowingSteps) null else BottomSheetBehavior.STATE_COLLAPSED)
    // Quicker on foot: the journey says so and walks, with the ride a tap away. A ride the rider
    // chose anyway stays through live updates, and nobody is sent on a walk of hours unasked.
    if (walkingIsFaster && directWalkingSeconds <= LONGEST_WALK_ALONE_SECONDS && rideAnywayTo != directDestination) {
        selectWalkingMode(frame)
        return
    }
    renderVehicles()
    if (frame) frameCurrentJourney()
}

/** The steps of the ride on screen, with everything worth knowing about it. */
private fun MainActivity.composeGuide(): JourneyGuide {
    val from = plannedFrom.takeIf { travelTime != null }
    val clock = (from ?: if (ridesByTimetable) timetableClock() else TrainIndex.now()).toLocalTime()
    val guide = mixedJourneyChoice?.let { JourneySteps.forMixed(this, it, directDestination, ::drawnAsTram, clock, from != null) }
        ?: trainJourneyChoice?.let { JourneySteps.forTrain(this, it, directDestination) }
        ?: JourneySteps.forBus(this, requireNotNull(journeyChoice), ::drawnAsTram, clock, from != null)
    // The timetable cannot know the metro is shut; GTT's notices can.
    val metroNotes = if (trainJourneyChoice?.isMetro == true) {
        lineAlerts[LineAlerts.METRO].orEmpty().map { JourneyNote(R.drawable.ic_metro, getString(R.string.metro_alert_note, it)) }
    } else emptyList()
    // Nor that a line is diverted: the buses ridden may not call where they are expected to.
    val laterNotes = if (travelTime == null && !ridesByTimetable) emptyList()
        else listOf(JourneyNote(R.drawable.ic_info,
            getString(if (travelTime == null || laterBusesKnown) R.string.when_from_timetable else R.string.when_no_buses)))
    val lineNotes = listOfNotNull(journeyChoice?.pattern?.routeId, journeyChoice?.secondLeg?.pattern?.routeId).distinct()
        .flatMap { lineAlerts[it].orEmpty().take(NOTICES_PER_LINE) }.distinct()
        .map { JourneyNote(R.drawable.ic_info, getString(R.string.line_alert_note, it)) }
    return guide.copy(notes = laterNotes + metroNotes + lineNotes + guide.notes + listOfNotNull(
        customStart?.let { JourneyNote(R.drawable.ic_alert_off, getString(R.string.planned_from_note)) }
            ?: if ((originLocation?.accuracy ?: 0f) > 200f) {
                JourneyNote(R.drawable.ic_my_location, getString(R.string.location_approximate))
            } else null
    ))
}

private fun MainActivity.drawnAsTram(vehicle: LiveVehicle) = transitIndex.isTram(vehicle)

/**
 * Moves the times of the journey on screen on to now, from [tracked] when fresh positions came.
 * True when its first ride or a change in it can no longer be made, so it has to be planned again.
 */
internal fun MainActivity.updateJourneyTimes(tracked: List<TrackedVehicle>? = null): Boolean {
    val asOf = journeyTimesAsOf ?: return false
    // While a new plan is on its way the panel says so; it is not the old journey's to write in.
    if (transitGuide == null && !walkingMode) return false
    val now = SystemClock.elapsedRealtime()
    val elapsed = (now - asOf) / 1000f
    var changeLost = false
    val mixed = mixedJourneyChoice
    val bus = journeyChoice
    val train = trainJourneyChoice
    if (mixed != null) {
        val updated = LiveTimes.mixed(mixed, elapsed, tracked)
        mixedJourneyChoice = updated.journey
        journeyChoice = updated.journey.bus
        trainJourneyChoice = updated.journey.train
        changeLost = updated.changeLost
    } else if (train != null) {
        trainJourneyChoice = LiveTimes.train(train, elapsed)
    } else if (bus != null) {
        val updated = LiveTimes.bus(bus, elapsed, tracked)
        journeyChoice = updated.journey
        changeLost = updated.changeLost
    }
    if (tracked != null) {
        laterBuses = laterBuses(tracked)
    } else {
        refreshLaterBuses()
    }
    journeyTimesAsOf = now
    if (transitGuide != null) transitGuide = composeGuide()
    if (walkingMode) {
        binding.journeyTitle.text = getString(R.string.walk_summary, minutes(directWalkingSeconds))
        showSummary(directWalkingSeconds)
        directDestination?.let { renderWalk(it) }
    } else {
        binding.journeyTitle.text = getString(R.string.transit_summary, minutes(transitSeconds()))
        showSummary(transitSeconds())
        transitGuide?.let {
            JourneyGuideRenderer.render(this, layoutInflater, binding.journeySteps, binding.sharedDirections,
                it, ::openWalkingDirections)
        }
        showAlertRow()
        updateAlertButton()
        for (index in 0 until binding.journeyOptions.childCount) {
            val option = journeyOptions.getOrNull(index) ?: break
            (binding.journeyOptions.getChildAt(index) as? Chip)?.text = optionLabel(option, optionMinutes(index))
        }
    }
    updateModeSwitch()
    // Once it has got there nothing moves on any more.
    if (!walkingMode && transitSeconds() <= 0f) journeyTimesAsOf = null
    // Another way to go may still work, but not one the rider is walking instead of.
    return (changeLost || firstRideOutOfReach()) && !walkingMode
}

/**
 * Measures the walks that start where the rider is again, now that they have moved: the first step,
 * when to leave and the dashed line then shrink as they get closer.
 */
internal fun MainActivity.remeasureWalk(from: GeoPoint) {
    if (walkMeasureJob?.isActive == true || planningJob?.isActive == true) return
    walkMeasureJob = lifecycleScope.launch {
        val walks = try {
            withContext(Dispatchers.Default) { offlineCity.walkingDistancesFrom(from.latitude, from.longitude) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(MainActivity.TAG, "Could not measure the walk again", error)
            return@launch
        }
        // Another journey, another start or a new plan meanwhile brings walks of its own.
        val destination = directDestination ?: return@launch
        if (customStart != null || planningJob?.isActive == true || journeyTimesAsOf == null) return@launch
        currentLocation = from
        walkingFromOrigin = walks
        directWalkingMetres = directWalkingDistance(destination.latitude, destination.longitude)
        directWalkingSeconds = directWalkingMetres / WALKING_METRES_PER_SECOND
        fun metresTo(latitude: Double, longitude: Double) = walks.estimatedMetresTo(latitude, longitude)
        fun JourneyChoice.fromHere() = copy(walkingMetres = metresTo(boardAt.latitude, boardAt.longitude))
        fun ScheduledTrainJourney.fromHere() = copy(walkingMetres = metresTo(boardAt.latitude, boardAt.longitude))
        val mixed = mixedJourneyChoice
        if (mixed != null) {
            val moved = if (mixed.busFirst) mixed.copy(bus = mixed.bus.fromHere()) else mixed.copy(train = mixed.train.fromHere())
            mixedJourneyChoice = moved
            journeyChoice = moved.bus
            trainJourneyChoice = moved.train
        } else {
            journeyChoice = journeyChoice?.fromHere()
            trainJourneyChoice = trainJourneyChoice?.fromHere()
        }
        walkingIsFaster = directWalkingSeconds < transitSeconds() - rideLeaveOffset()
        updateJourneyTimes()
        renderVehicles()
    }
}

/** A reminder needs a ride with a time of its own to leave for, from where the rider is. */
private fun MainActivity.showAlertRow() {
    binding.alertRow.visibility =
        if (canRemind()) View.VISIBLE else View.GONE
}

internal fun MainActivity.canRemind(): Boolean {
    val boardsIn = boardingInSeconds() ?: return false
    return customStart == null && travelTime == null && boardsIn * 1000 < AlertPreferences.MAX_AGE_MILLIS
}

/** Seconds until the first vehicle of the ride on screen leaves the stop or station the rider walks to. */
internal fun MainActivity.boardingInSeconds(): Float? {
    val mixed = mixedJourneyChoice
    val train = trainJourneyChoice
    return when {
        mixed != null && !mixed.busFirst -> train?.departsInSeconds
        mixed == null && train != null -> train.departsInSeconds
        else -> journeyChoice?.boardingEtaSeconds
    }
}

private fun MainActivity.firstRideOutOfReach(): Boolean {
    val mixed = mixedJourneyChoice
    val walk = if (mixed?.busFirst == false || mixed == null && trainJourneyChoice != null) trainJourneyChoice?.walkingMetres
        else journeyChoice?.walkingMetres
    return DepartureTiming.outOfReach(boardingInSeconds() ?: return false, walk ?: return false)
}

/** How long option [index] takes from now: the one showing is followed live, the rest only age. */
private fun MainActivity.optionMinutes(index: Int): Int {
    if (travelTime != null) return journeyOptions[index].let { minutes(it.totalSeconds - leaveOffset(it.bus, it.mixed, null)) }
    if (index == selectedOption && transitGuide != null) return minutes(transitSeconds())
    val age = optionsPlannedAt?.let { (SystemClock.elapsedRealtime() - it) / 1000f } ?: 0f
    return minutes(journeyOptions[index].totalSeconds - age)
}

private fun MainActivity.optionLabel(option: JourneyOption, minutes: Int) =
    getString(R.string.option_label, getString(when (option.reason) {
        OptionReason.BEST -> R.string.option_best
        OptionReason.FEWEST_CHANGES -> R.string.option_fewest_changes
        OptionReason.FASTEST -> R.string.option_fastest
        OptionReason.LEAST_WALKING -> R.string.option_least_walking
    }), minutes)

internal fun MainActivity.showJourneyMessage(message: String) = showJourneyMessage(message, null)

/** A message in the sheet, with the one button that gets past it when there is one. */
internal fun MainActivity.showJourneyMessage(
    message: String,
    @DrawableRes icon: Int?,
    action: MessageAction? = null,
    offerStart: Boolean = false
) {
    hideTravelModeChoices()
    transitGuide = null
    journeyTimesAsOf = null
    binding.journeySteps.removeAllViews()
    binding.journeyTitle.setText(R.string.your_journey)
    binding.journeySummary.visibility = View.GONE
    offer(action)
    binding.chooseStartButton.visibility = if (offerStart) View.VISIBLE else View.GONE
    binding.destinationLayout.error = null
    binding.sharedDirections.text = icon?.let {
        JourneyGuideRenderer.notesText(this, binding.sharedDirections.textSize, listOf(JourneyNote(it, message)))
    } ?: message
    binding.sharedDirections.visibility = View.VISIBLE
    // A message is short, so show all of it rather than a clipped peek.
    showJourneySheet(BottomSheetBehavior.STATE_EXPANDED)
}

/** The button under a message or a walk shown for want of a ride; null takes both buttons away. */
private fun MainActivity.offer(action: MessageAction?) {
    messageAction = action
    binding.locationSettingsButton.visibility = if (action == null) View.GONE else View.VISIBLE
    action?.let { binding.locationSettingsButton.setText(it.label) }
    binding.chooseStartButton.visibility = View.GONE
}

internal fun MainActivity.selectWalkingMode(frame: Boolean = true) {
    val destination = directDestination ?: return
    // Not cancelling planning here: a journey that turns out quicker on foot lands here from within it.
    if (journeyChoice == null && trainJourneyChoice == null) return
    walkingMode = true
    showOptionsRow(false)
    binding.journeyTitle.text = getString(R.string.walk_summary, minutes(directWalkingSeconds))
    showSummary(directWalkingSeconds)
    updateModeSwitch()
    renderWalk(destination)
    binding.alertRow.visibility = View.GONE
    renderVehicles()
    if (frame) frameCurrentJourney()
}

/**
 * Every ride found takes far longer than walking there, such as tomorrow's first train while
 * the buses are out of reach: offer only the walk. It also stands in when no ride could be looked
 * for at all, with the [reason] and an [action] to try again.
 */
internal fun MainActivity.showWalkingOnly(
    destination: String,
    address: Pair<Double, Double>,
    @StringRes reason: Int = R.string.no_ride_beats_walking,
    action: MessageAction? = null
) {
    hideTravelModeChoices()
    if (destination.trim() != myLocationLabel) {
        recentDestinations.add(destination, address.first, address.second)
    }
    journeyChoice = null
    trainJourneyChoice = null
    mixedJourneyChoice = null
    transitGuide = null
    selectedRoute = null
    selectedPattern = null
    highlightedVehicleId = null
    binding.destinationLayout.error = null
    offer(action)
    walkingOnlyReason = reason
    val target = GeoPoint(address.first, address.second)
    directDestination = target
    directWalkingMetres = directWalkingDistance(address.first, address.second)
    directWalkingSeconds = directWalkingMetres / WALKING_METRES_PER_SECOND
    walkingMode = true
    // Only the time of arrival moves on here; there is no ride to follow. A walk for later stands as planned.
    journeyTimesAsOf = if (travelTime == null) SystemClock.elapsedRealtime() else null
    binding.journeyTitle.text = getString(R.string.walk_summary, minutes(directWalkingSeconds))
    showSummary(directWalkingSeconds)
    renderWalk(target)
    updateJourneyNotice()
    showJourneySheet(BottomSheetBehavior.STATE_COLLAPSED)
    renderVehicles()
    frameCurrentJourney()
}

/** The one step of a walk, with why there is no ride when there is none. */
private fun MainActivity.renderWalk(destination: GeoPoint) {
    val guide = JourneySteps.forWalking(this, directWalkingMetres.roundToInt(), destination)
    val alone = journeyChoice == null && trainJourneyChoice == null
    JourneyGuideRenderer.render(this, layoutInflater, binding.journeySteps, binding.sharedDirections,
        if (!alone) guide else guide.copy(notes = listOf(JourneyNote(
            if (walkingOnlyReason == R.string.no_ride_beats_walking) R.drawable.ic_bolt else R.drawable.ic_info,
            getString(walkingOnlyReason)))),
        ::openWalkingDirections)
}

/**
 * A ride is worth offering beside walking unless it takes far longer than the walk. Too far to walk, any
 * ride will do, tomorrow's first one included.
 */
internal fun MainActivity.worthTaking(totalSeconds: Float, walkSeconds: Float) =
    walkSeconds > LONGEST_WALK_ALONE_SECONDS || totalSeconds <= maxOf(walkSeconds * WORTH_WALK_FACTOR, walkSeconds + WORTH_WALK_SLACK_SECONDS)

internal fun MainActivity.selectBusMode() {
    if (journeyChoice == null && trainJourneyChoice == null) return
    walkingMode = false
    renderJourneyOptionChips()
    val transitSeconds = transitSeconds()
    binding.journeyTitle.text = getString(R.string.transit_summary, minutes(transitSeconds - rideLeaveOffset()))
    showSummary(transitSeconds)
    updateModeSwitch()
    transitGuide?.let {
        JourneyGuideRenderer.render(this, layoutInflater, binding.journeySteps, binding.sharedDirections,
            it, ::openWalkingDirections)
    }
    showAlertRow()
    updateAlertButton()
    renderVehicles()
    frameCurrentJourney()
}

/** Under the title: when the rider gets there. When to set off rides on the first step, just below. */
private fun MainActivity.showSummary(totalSeconds: Float) {
    travelTime?.let {
        binding.journeySummary.text = plannedSummary(it)
        binding.journeySummary.visibility = View.VISIBLE
        return
    }
    val arrival = TrainIndex.now().plusSeconds(totalSeconds.toLong())
        .format(DateTimeFormatter.ofPattern("HH:mm"))
    // Seeing what the ride saves, a rider can judge for themselves whether to wait for it.
    val walk = directWalkingSeconds.takeIf { !walkingMode && it > 0f && it <= WALK_WORTH_MENTIONING_SECONDS }
    binding.journeySummary.text = if (walk == null) getString(R.string.journey_arrive, arrival)
        else getString(R.string.arrive_or_walk, arrival, minutes(walk))
    binding.journeySummary.visibility = View.VISIBLE
}

internal fun MainActivity.transitSeconds() = mixedJourneyChoice?.estimatedTotalSeconds
    ?: trainJourneyChoice?.estimatedTotalSeconds
    ?: journeyChoice?.estimatedTotalSeconds ?: 0f

/**
 * Walking is offered only when it beats the ride: the journey then walks, and this button offers
 * the ride anyway (or, once riding, the walk back). When the ride is quicker there is no choice to make.
 */
private fun MainActivity.updateModeSwitch() {
    updateJourneyNotice()
    val button = binding.modeSwitchButton
    if (!walkingIsFaster || (journeyChoice == null && trainJourneyChoice == null)) {
        button.visibility = View.GONE
        return
    }
    button.text = if (walkingMode) getString(R.string.ride_anyway, minutes(transitSeconds() - rideLeaveOffset()))
        else getString(R.string.walk_instead, minutes(directWalkingSeconds))
    button.setIconResource(if (walkingMode) R.drawable.ic_bus else R.drawable.ic_walk)
    button.visibility = View.VISIBLE
}

/**
 * With a journey open the live count is out of the way, so the sheet itself says when its times stand
 * still, or that they were never live and why.
 */
internal fun MainActivity.updateJourneyNotice() {
    val show = (feedDown || ridesByTimetable) && travelTime == null && !walkingMode && (journeyChoice != null)
    val text = getString(if (ridesByTimetable) timetableReason else R.string.journey_feed_down)
    // Set only when it changes: TalkBack reads it out each time.
    if (show && binding.journeyNotice.text.toString() != text) binding.journeyNotice.text = text
    binding.journeyNotice.visibility = if (show) View.VISIBLE else View.GONE
}

internal fun MainActivity.hideTravelModeChoices() {
    walkingMode = false
    journeyOptions = emptyList()
    showOptionsRow(false)
    walkingIsFaster = false
    binding.modeSwitchButton.visibility = View.GONE
    binding.alertRow.visibility = View.GONE
    updateJourneyNotice()
}

internal fun MainActivity.directWalkingDistance(latitude: Double, longitude: Double): Float {
    walkingFromOrigin?.let { return it.estimatedMetresTo(latitude, longitude) }
    val result = FloatArray(1)
    Location.distanceBetween(startPoint.latitude, startPoint.longitude, latitude, longitude, result)
    // Street walking is normally longer than the straight map distance.
    return result[0] * WALKING_STREET_FACTOR
}

/** Walking directions in Maps; an [origin] sets where a leg starts, otherwise Maps starts from the rider. */
internal fun MainActivity.openWalkingDirections(destination: GeoPoint, origin: GeoPoint?) {
    val from = origin ?: startPoint
    val webDirections = Uri.parse(
        "https://www.google.com/maps/dir/?api=1" +
            "&origin=${from.latitude},${from.longitude}" +
            "&destination=${destination.latitude},${destination.longitude}" +
            "&travelmode=walking"
    )
    // Navigation always starts at the rider's own position, so a leg that starts elsewhere
    // goes through the directions page, which takes an origin.
    val first = if (origin == null && customStart == null) {
        Intent(Intent.ACTION_VIEW, Uri.parse(
            "google.navigation:q=${destination.latitude},${destination.longitude}&mode=w"))
    } else Intent(Intent.ACTION_VIEW, webDirections)
    try {
        startActivity(first.setPackage(GOOGLE_MAPS_PACKAGE))
    } catch (_: ActivityNotFoundException) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, webDirections))
        } catch (_: ActivityNotFoundException) {
            snackbar(R.string.directions_unavailable, Snackbar.LENGTH_LONG).show()
        }
    }
}

private fun minutes(seconds: Float) = ceilMinutes(seconds)
