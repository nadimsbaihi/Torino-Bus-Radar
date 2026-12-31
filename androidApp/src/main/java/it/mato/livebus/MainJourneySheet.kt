package it.mato.livebus

import android.view.ViewGroup
import android.os.SystemClock
import androidx.coordinatorlayout.widget.CoordinatorLayout
import android.view.Gravity
import com.google.android.material.snackbar.Snackbar
import android.provider.Settings
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.PopupMenu
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import kotlinx.coroutines.launch
import org.osmdroid.util.GeoPoint

internal fun MainActivity.setupJourneySheet() {
    journeySheet.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
        override fun onStateChanged(sheet: View, newState: Int) {
            // Swiping the sheet away closes the journey, like the close button does.
            if (newState == BottomSheetBehavior.STATE_HIDDEN &&
                binding.journeyCard.visibility == View.VISIBLE) closeJourney()
            // Only the rider's own pull brings up From/To: a message opens the sheet all the way,
            // and the journey that replaces it must not flash the card on its way down to the peek.
            if (newState == BottomSheetBehavior.STATE_DRAGGING) sheetPulled = true
            if (newState == BottomSheetBehavior.STATE_COLLAPSED || newState == BottomSheetBehavior.STATE_HIDDEN) {
                sheetPulled = false
            }
            // A state set without a slide (before layout, say) still settles the map controls.
            if (newState == BottomSheetBehavior.STATE_EXPANDED) followSheet(1f)
            if (newState == BottomSheetBehavior.STATE_COLLAPSED) followSheet(0f)
        }

        // The map's own controls ride up with the sheet; once it is pulled over the map they
        // would land on the search bar, so they fade out on the way.
        override fun onSlide(sheet: View, slideOffset: Float) = followSheet(slideOffset)
    })
    // Beside the map the panels push nothing up: its controls stay where they are.
    if (panelsBesideMap()) listOf(binding.journeyCard, binding.hintsCard).forEach {
        (it.layoutParams as CoordinatorLayout.LayoutParams).insetEdge = Gravity.NO_GRAVITY
    }
    // A tap on the summary opens it too: the handle alone is a small thing to aim for.
    listOf(binding.journeyHandle, binding.journeyHeadline).forEach { view ->
        view.setOnClickListener {
            sheetPulled = true
            journeySheet.state = if (journeySheet.state == BottomSheetBehavior.STATE_EXPANDED)
                BottomSheetBehavior.STATE_COLLAPSED else BottomSheetBehavior.STATE_EXPANDED
        }
    }
    // The sheet never grows over the search box, nor the From/To card that replaces it, and the
    // map is framed around what is left.
    binding.coordinator.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        val routeBottom = if (binding.routeCard.visibility == View.GONE) 0 else binding.routeCard.bottom
        // What hangs below the search bar (a reminder, the progress line) hangs below the From/To card too.
        val below = if (routeBottom == 0) 0 else binding.topControls.height - binding.searchCard.bottom
        val available = binding.coordinator.height - maxOf(binding.topControls.height, routeBottom + below)
        if (available > 0 && journeySheet.maxHeight != available) {
            journeySheet.maxHeight = available
            // It is only a number to the sheet until it is measured again.
            binding.journeyCard.post { binding.journeyCard.requestLayout() }
        }
        updateMapInsets()
    }
    binding.journeyCard.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        updateJourneyPeek()
        updateMapInsets()
        // How tall it is, and so what it covers, is known only now.
        if (journeySheet.state == BottomSheetBehavior.STATE_EXPANDED) fadeMapControls(1f)
    }
}

/**
 * Fresh bus positions, then the journey planned again from them. A header button rather than
 * pull-to-refresh: a pull down at the top of the list is how the sheet is dragged closed, and
 * the sheet claims that gesture first.
 */
internal fun MainActivity.refreshJourney() {
    startRefreshing(forceRefresh = true)
    if (!binding.destinationInput.text.isNullOrBlank()) findDestinationRoute(keepOpen = true)
}

internal fun MainActivity.closeJourney() {
    rideShown = false
    planningJob?.cancel()
    walkMeasureJob?.cancel()
    swapJob?.cancel()
    stopWindow?.close()
    customStart = null
    // While a journey was open the starting point stayed where it was measured from.
    originLocation?.let { currentLocation = GeoPoint(it.latitude, it.longitude) }
    openRide = null
    radarJob?.cancel()
    radarBuses = emptyList()
    // After a swap the box holds "My location", which is no destination to leave behind.
    // Nor is one just closed: left there, it would only keep the suggestions from coming up.
    binding.destinationInput.setText("", false)
    journeyChoice = null
    trainJourneyChoice = null
    mixedJourneyChoice = null
    walkingFromOrigin = null
    walkingFromDestination = null
    selectedRoute = null
    selectedPattern = null
    highlightedVehicleId = null
    directDestination = null
    transitGuide = null
    journeyTimesAsOf = null
    laterBuses = emptyList()
    travelTime = null
    plannedFrom = null
    updateWhenChip()
    optionsPlannedAt = null
    binding.journeySteps.removeAllViews()
    hideTravelModeChoices()
    hideJourneySheet()
    updateReminderPill()
    renderVehicles()
}

private fun MainActivity.followSheet(slideOffset: Float) {
    fadeMapControls(slideOffset)
    revealRouteCard(slideOffset)
}

/** Past halfway up, the search bar hands over to the From/To card; on the way down it takes over again. */
internal fun MainActivity.revealRouteCard(slideOffset: Float) {
    if (binding.routeCard.visibility == View.GONE) return
    val shown = if (sheetPulled) ((slideOffset - 0.5f) / 0.5f).coerceIn(0f, 1f) else 0f
    binding.routeCard.alpha = shown
    binding.routeCard.visibility = if (shown > 0f) View.VISIBLE else View.INVISIBLE
    binding.searchCard.alpha = 1f - shown
    binding.searchCard.visibility = if (shown < 1f) View.VISIBLE else View.INVISIBLE
    hangBelowSearch((binding.routeCard.bottom - binding.searchCard.bottom).coerceAtLeast(0) * shown)
}

/** The From/To card is taller than the search bar: what hangs below that moves down with it. */
private fun MainActivity.hangBelowSearch(offset: Float) =
    listOf(binding.mapFilterPill, binding.reminderPill, binding.searchProgress, binding.mapStatus)
        .forEach { it.translationY = offset }

/** Whether the sheet pulled all the way up covers the map's controls; a short message does not get that far. */
private fun MainActivity.sheetCoversControls(): Boolean {
    val controls: View = if (zoomButtonsHidden) binding.locationButton else binding.zoomControls
    val margin = (controls.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
    val room = binding.coordinator.height - binding.topControls.height - binding.journeyCard.height
    return binding.journeyCard.height == 0 || room < controls.height + margin
}

private fun MainActivity.fadeMapControls(slideOffset: Float) {
    if (panelsBesideMap()) return
    val alpha = if (slideOffset > 0f && !sheetCoversControls()) 1f
        else (1f - slideOffset.coerceAtLeast(0f) * 3f).coerceIn(0f, 1f)
    listOfNotNull(binding.locationButton, binding.zoomControls.takeUnless { zoomButtonsHidden },
        binding.mapAttribution).forEach {
        it.alpha = alpha
        it.visibility = if (alpha == 0f) View.INVISIBLE else View.VISIBLE
    }
}

/** Shows the journey sheet. A null [state] leaves it wherever the rider put it. */
internal fun MainActivity.showJourneySheet(state: Int? = null) {
    binding.journeyCard.visibility = View.VISIBLE
    val target = state ?: BottomSheetBehavior.STATE_COLLAPSED.takeIf {
        journeySheet.state == BottomSheetBehavior.STATE_HIDDEN
    }
    if (target != null) journeySheet.state = target
    // A journey has the map to itself: the tips step aside, and so does the live count,
    // which the sheet's own refresh button stands in for.
    binding.hintsCard.visibility = View.GONE
    askLocationAfterHints = false
    binding.liveStatus.visibility = View.GONE
    updateRouteCard()
    updateMapInsets()
    reanchorLingering()
}

private fun MainActivity.hideJourneySheet() {
    // Gone is enough: there is nothing to animate once it is out of sight, and the next
    // journey sets the state it wants. A swipe has already left the sheet hidden.
    binding.journeyCard.visibility = View.GONE
    // The next one opens by itself, not pulled up.
    sheetPulled = false
    binding.liveStatus.visibility = View.VISIBLE
    fadeMapControls(0f)
    updateRouteCard()
    updateMapInsets()
    reanchorLingering()
}

/** Keeps the map centred on the part of it that the search box and journey sheet leave visible. */
internal fun MainActivity.updateMapInsets() {
    // Beside the map the panels take from its width; above and below it, from its height.
    val insets = if (panelsBesideMap()) Triple(sideInset(), 0, 0)
        else Triple(0, binding.topControls.height, journeyInset())
    if (insets == mapInsets) return
    mapInsets = insets
    binding.map.setMapCenterOffset(insets.first / 2, (insets.second - insets.third) / 2)
}

/** On a wide screen the panels keep to the start and leave the rest to the map. */
internal fun MainActivity.panelsBesideMap() = resources.getDimensionPixelSize(R.dimen.panel_width) > 0

private fun MainActivity.sideInset() = if (binding.journeyCard.visibility != View.VISIBLE) 0
    else resources.getDimensionPixelSize(R.dimen.panel_width)

/** The width and height of map the panels leave in view. */
internal fun MainActivity.freeMap(): Pair<Int, Int> = if (panelsBesideMap()) binding.map.width - sideInset() to binding.map.height
    else binding.map.width to binding.map.height - binding.topControls.height - journeyInset()

/**
 * What shows of the sheet before it is pulled up: the handle, and the summary and the first step or the
 * first few of the trips to pick from,
 * measured where they are laid out, so whatever sits above the steps can never push them out.
 * A message shows its text instead; before layout, the dimension is the guess.
 */
internal fun MainActivity.journeyPeek(): Int {
    val first = lastRowAtRest()
        ?: binding.journeySteps.getChildAt(0)
        ?: binding.sharedDirections.takeIf { it.visibility == View.VISIBLE && it.height > 0 }
    if (first == null || first.height == 0 || binding.journeyCard.height == 0) {
        return resources.getDimensionPixelSize(R.dimen.journey_peek_height)
    }
    // Layout positions, not drawn ones: a sheet scrolled while open keeps the same peek.
    var bottom = first.bottom
    var parent = first.parent as? View
    while (parent != null && parent != binding.journeyCard) {
        bottom += parent.top
        parent = parent.parent as? View
    }
    return bottom + resources.getDimensionPixelSize(R.dimen.journey_peek_margin)
}

/** Follows the first step wherever layout put it; the sheet then settles to the new peek. */
private fun MainActivity.updateJourneyPeek() {
    val peek = journeyPeek()
    if (journeySheet.peekHeight != peek) journeySheet.peekHeight = peek
}

/** The height of map the sheet covers at rest: its peek, or less when the content is short. */
internal fun MainActivity.journeyInset(): Int {
    if (binding.journeyCard.visibility != View.VISIBLE) return 0
    val peek = journeyPeek()
    return if (binding.journeyCard.height > 0) minOf(peek, binding.journeyCard.height) else peek
}

/**
 * The From/To card needs a journey to describe, and goes with it. While one is open it stays laid
 * out, unseen until the sheet is pulled up, so the sheet's top never has to move.
 */
internal fun MainActivity.updateRouteCard() {
    // A place that was never found is no destination to show.
    val journey = binding.journeyCard.visibility == View.VISIBLE && directDestination != null &&
        !binding.destinationInput.text.isNullOrBlank()
    if (!journey) {
        binding.routeCard.visibility = View.GONE
        binding.searchCard.visibility = View.VISIBLE
        binding.searchCard.alpha = 1f
        hangBelowSearch(0f)
    } else if (binding.routeCard.visibility == View.GONE) {
        binding.routeCard.visibility = View.INVISIBLE
        revealRouteCard(if (journeySheet.state == BottomSheetBehavior.STATE_EXPANDED) 1f else 0f)
    }
    val start = customStart?.name ?: myLocationLabel
    // The steps of one trip leave these to the list it was picked from.
    binding.journeyChoices.visibility = if (journey && !rideShown && (trips.isEmpty() || panelView == PanelView.TRIPS)) View.VISIBLE else View.GONE
    binding.startChip.text = getString(R.string.start_from, start)
    binding.startChip.contentDescription = getString(R.string.start_change, start)
    binding.startChip.setChipIconResource(
        if (customStart == null) R.drawable.ic_my_location else R.drawable.ic_place)
    val iconSize = binding.routeFrom.textSize * 1.3f
    binding.routeFrom.text = start
    binding.routeFrom.contentDescription = getString(R.string.start_change, start)
    binding.routeFrom.setCompoundDrawablesRelative(JourneyGuideRenderer.sizedIcon(this,
        if (customStart == null) R.drawable.ic_my_location else R.drawable.ic_place, iconSize, R.color.deep_green),
        null, null, null)
    val destination = binding.destinationInput.text.toString().substringBefore(" · ")
    binding.routeTo.text = destination
    binding.routeTo.contentDescription = getString(R.string.route_change_destination, destination)
    binding.routeTo.setCompoundDrawablesRelative(
        JourneyGuideRenderer.sizedIcon(this, R.drawable.ic_place, iconSize, R.color.destination_pin),
        null, null, null)
}

internal fun MainActivity.setupRouteCard() {
    binding.routeFrom.setOnClickListener(::showStartMenu)
    binding.routeTo.setOnClickListener { editDestination() }
    binding.swapStartButton.setOnClickListener { swapStartAndDestination() }
    binding.routeBackButton.setOnClickListener { journeySheet.state = BottomSheetBehavior.STATE_COLLAPSED }
}

/** Back to the search bar, with the destination ready to be typed over. */
private fun MainActivity.editDestination() {
    sheetPulled = false
    revealRouteCard(0f)
    journeySheet.state = BottomSheetBehavior.STATE_COLLAPSED
    binding.destinationInput.requestFocus()
    binding.destinationInput.selectAll()
    getSystemService(InputMethodManager::class.java)
        .showSoftInput(binding.destinationInput, InputMethodManager.SHOW_IMPLICIT)
}

/** Where the journey can start from, in a menu under [anchor]. */
internal fun MainActivity.showStartMenu(anchor: View) {
    PopupMenu(this, anchor).apply {
        menu.add(1, 1, 0, R.string.start_my_location).apply {
            isCheckable = true
            isChecked = customStart == null
        }
        menu.add(1, 2, 1, R.string.start_pick_saved)
        menu.add(1, 3, 2, R.string.start_pick_search)
        if (recentSuggestions().isNotEmpty()) menu.add(1, 4, 3, R.string.start_pick_recent)
        setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> chooseStart(null)
                2 -> pickSavedStart()
                4 -> pickRecentStart()
                else -> searchForStart()
            }
            true
        }
        show()
    }
}

/** Plans the journey again from [start], or from the rider's own position when it is null. */
internal fun MainActivity.chooseStart(start: CustomStart?) {
    if (start == customStart) return
    customStart = start
    updateRouteCard()
    replanForPreset()
}

/** The destination becomes the start and the start the destination, then the journey is planned again. */
internal fun MainActivity.swapStartAndDestination() {
    val point = directDestination ?: return
    val priorStart = customStart
    val typed = binding.destinationInput.text.toString().trim()
    val destinationName = plannedDestination?.takeIf { (_, at) ->
        at.first == point.latitude && at.second == point.longitude
    }?.first ?: typed
    val isMyLocation = priorStart != null && destinationName == myLocationLabel
    if (destinationName.isEmpty() && !isMyLocation) return
    val destination = StartSwap.Place(destinationName.substringBefore(" · "), point.latitude, point.longitude,
        isMyLocation = isMyLocation)
    val start = priorStart?.let { StartSwap.Place(it.name, it.point.latitude, it.point.longitude) }
    swapJob?.cancel()
    swapJob = lifecycleScope.launch {
        // Only a swap away from My location needs a fix, to make it the destination.
        val here = if (start != null) null else {
            val fix = obtainLocation()
            if (fix == null) {
                showLocationHint()
                return@launch
            }
            StartSwap.Place(myLocationLabel, fix.latitude, fix.longitude, isMyLocation = true)
        }
        if (directDestination != point || customStart != priorStart) return@launch
        val (newStart, newDestination) = StartSwap.swap(start, destination, here) ?: return@launch
        customStart = newStart?.let { CustomStart(it.name, GeoPoint(it.latitude, it.longitude)) }
        val spot = newDestination.latitude to newDestination.longitude
        lastGeocodedAddress = newDestination.name to spot
        lastResolvedPlace = null
        binding.destinationInput.dismissDropDown()
        binding.destinationInput.setText(newDestination.name, false)
        showDestination(OfflinePlace(newDestination.name, newDestination.name,
            spot.first, spot.second, "pin", true))
    }
}

internal fun MainActivity.requestAlert() {
    if (boardingInSeconds() == null) {
        binding.sharedDirections.text = getString(R.string.alert_requires_direction)
        binding.sharedDirections.visibility = View.VISIBLE
        return
    }
    if (Build.VERSION.SDK_INT >= 33 &&
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    } else if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
        showNotificationsBlocked()
    } else {
        enableAlert()
    }
}

internal fun MainActivity.showNotificationsBlocked() {
    snackbar(R.string.notifications_blocked, Snackbar.LENGTH_LONG)
        .setAction(R.string.notification_settings) {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }.show()
}

/** The metro or train the ride on screen starts with, if it does not start with a bus. */
internal fun MainActivity.firstTrain(): ScheduledTrainJourney? =
    trainJourneyChoice?.takeIf { mixedJourneyChoice?.busFirst != true }

/** What a reminder for [train] goes by: any metro between the two stations will do, a train is that one. */
private fun alertKey(train: ScheduledTrainJourney) =
    "rail:${if (train.isMetro) "" else train.number}:${train.boardAt.id}:${train.destination.id}"

/** Whether the journey on screen is the one an alert is running for. */
internal fun MainActivity.isAlertActive(): Boolean {
    // On foot, from somewhere else or at another time, it is not the ride being watched.
    if (walkingMode || customStart != null || travelTime != null) return false
    val alert = AlertPreferences.load(this) ?: return false
    firstTrain()?.let { return alert.patternId == alertKey(it) }
    val choice = journeyChoice ?: return false
    // One set by the timetable does not follow the live bus that has taken its place, nor the other way round —
    // except when the rider set a reminder for a live bus behind a too-soon timetable run.
    if (alert.patternId != choice.pattern.id || alert.stopId != choice.boardAt.id) return false
    return alert.isScheduled == choice.scheduled ||
        (!alert.isScheduled && choice.scheduled && alert.vehicleId != null &&
            laterBuses.any { it.vehicleId == alert.vehicleId })
}

internal fun MainActivity.stopAlert() {
    AlertPreferences.clear(this)
    stopService(Intent(this, BusAlertService::class.java))
    updateAlertButton()
}

/** The buses of the line in [tracked] that could take the rider instead of the one planned, soonest first. */
internal fun MainActivity.laterBuses(tracked: List<TrackedVehicle>): List<DepartureTiming.Arrival> {
    val choice = journeyChoice ?: return emptyList()
    if (firstTrain() != null) return emptyList()
    return arrivalsFor(tracked, choice.pattern, choice.boardAt, choice.transferAt ?: choice.destination)
        .filter { it.vehicleId != choice.vehicle.id }
}

/** When the buses in [tracked] of [pattern]'s line and direction that go from [board] on to [exit] are at [board]. */
private fun arrivalsFor(tracked: List<TrackedVehicle>, pattern: TransitPattern, board: TransitStop, exit: TransitStop):
    List<DepartureTiming.Arrival> {
    val sameWay = tracked.filter { run ->
        val stops = run.pattern.stops
        if (run.pattern.routeId != pattern.routeId || run.pattern.directionId != pattern.directionId) return@filter false
        val at = stops.indices.firstOrNull { it > run.progress && stops[it].id == board.id } ?: return@filter false
        stops.drop(at + 1).any { it.id == exit.id }
    }
    return StopArrivals.upcoming(sameWay, board.id).map { DepartureTiming.Arrival(it.vehicleId, it.etaSeconds) }
}

/**
 * Whether a ride by the timetable has had its day: the positions it stood in for are back, or live
 * buses the rider can catch now do each part of it. Then it is time to plan again, from those.
 */
internal fun MainActivity.liveBusTakesOver(tracked: List<TrackedVehicle>): Boolean {
    if (!ridesByTimetable || walkingMode) return false
    if (timetableReason == R.string.timetable_feed_down) return true
    val choice = journeyChoice ?: return false
    // Free to walk to the stop now, or once off the train before it.
    val free = trainJourneyChoice?.takeIf { firstTrain() != null }?.estimatedTotalSeconds ?: 0f
    val atStop = free + DepartureTiming.walkSeconds(choice.walkingMetres)
    val first = arrivalsFor(tracked, choice.pattern, choice.boardAt, choice.transferAt ?: choice.destination)
        .firstOrNull { it.etaSeconds >= atStop } ?: return false
    val later = first.etaSeconds - choice.boardingEtaSeconds
    val leg = choice.secondLeg
    val second = if (leg == null) null else arrivalsFor(tracked, leg.pattern, leg.boardAt, leg.exitAt)
        .firstOrNull { it.etaSeconds >= leg.boardingEtaSeconds - leg.waitSeconds + later } ?: return false
    // One due so late that it would lose to the walk is no reason to look again.
    val total = transitSeconds() + if (leg != null && second != null) second.etaSeconds - leg.boardingEtaSeconds else later
    return worthTaking(total, directWalkingSeconds)
}

/** The same for the ride on screen, from the newest positions known, moved on to now. */
internal fun MainActivity.refreshLaterBuses() {
    val age = (SystemClock.elapsedRealtime() - trackedAt) / 1000f
    laterBuses = if (travelTime != null) emptyList()
        else laterBuses(trackedFleet).map { DepartureTiming.Arrival(it.vehicleId, it.etaSeconds - age) }
}

/** The first bus after the one planned that still leaves the rider something to be reminded of. */
private fun MainActivity.nextToRemind(): DepartureTiming.Arrival? {
    val choice = journeyChoice ?: return null
    val spare = AlertPreferences.spareMinutes(this)
    return laterBuses.firstOrNull { DepartureTiming.worthReminding(it.etaSeconds, choice.walkingMetres, spare) }
}

private fun MainActivity.worthReminding(): Boolean {
    val boardsIn = boardingInSeconds() ?: return false
    val walk = firstTrain()?.walkingMetres ?: journeyChoice?.walkingMetres ?: return false
    return DepartureTiming.worthReminding(boardsIn, walk, AlertPreferences.spareMinutes(this))
}

/**
 * The reminder is offered only when it makes sense: with the spare time chosen there is still a
 * while to wait before setting off. Otherwise it is offered for the next bus of the line, if one is
 * on its way; failing that the rider just has to go, and the steps say so.
 * The alert can also end on its own, or from its notification, while the app is away.
 */
internal fun MainActivity.updateAlertButton() {
    updateReminderPill()
    binding.spareButton.text = getString(R.string.spare_option_short, AlertPreferences.spareMinutes(this))
    if (isAlertActive()) {
        binding.alertButton.setText(R.string.stop_reminder)
        binding.alertButton.isEnabled = true
        binding.spareButton.visibility = View.GONE
        return
    }
    binding.spareButton.visibility = View.VISIBLE
    val worthIt = worthReminding()
    val next = if (worthIt) null else nextToRemind()
    binding.alertButton.text = when {
        worthIt -> getString(R.string.remind_me)
        next != null -> getString(R.string.remind_next, ceilMinutes(next.etaSeconds))
        else -> getString(R.string.reminder_too_soon)
    }
    binding.alertButton.isEnabled = worthIt || next != null
}

/** A reminder whose journey is not on screen still shows that it runs, and can be stopped there. */
internal fun MainActivity.updateReminderPill() {
    val alert = AlertPreferences.load(this)
    val hidden = alert == null || (binding.journeyCard.visibility == View.VISIBLE &&
        (rideShown || panelView == PanelView.STEPS && isAlertActive()))
    binding.reminderPill.visibility = if (hidden) View.GONE else View.VISIBLE
    if (alert == null || hidden) return
    binding.reminderPill.text = if (rideAboard() != null) rideStatus(alert) else getString(R.string.reminder_running,
        getString(R.string.watching_scheduled, alert.route, alert.headsign))
    binding.reminderPill.closeIconContentDescription = getString(R.string.stop_reminder)
    binding.reminderPill.setOnClickListener { alert.destination?.let(::reopenJourney) }
    binding.reminderPill.setOnCloseIconClickListener { stopAlert() }
}

internal fun MainActivity.enableAlert() {
    if (!hasLocationPermission()) {
        requestLocation()
        return
    }
    val alert = alertForJourney() ?: return
    planningJob?.cancel()
    AlertPreferences.save(this, alert)
    ContextCompat.startForegroundService(this, Intent(this, BusAlertService::class.java))
    updateAlertButton()
}

/** The reminder for the first ride of the journey on screen, or for the next bus when that one is too soon. */
internal fun MainActivity.alertForJourney(): BusAlert? {
    val destination = directDestination?.let {
        AlertPlace(binding.destinationInput.text.toString().substringBefore(" · ").trim(), it.latitude, it.longitude)
    }?.takeIf { it.name.isNotEmpty() }
    val spare = AlertPreferences.spareMinutes(this)
    firstTrain()?.let { train ->
        val departsAt = System.currentTimeMillis() + (train.departsInSeconds * 1000).toLong()
        val exit = train.destination
        return BusAlert(
            route = if (train.isMetro) train.number else "${JourneySteps.trainCategory(train.category)} ${train.number}",
            routeId = "", patternId = alertKey(train),
            headsign = TransitIndex.readableCase(train.headsign),
            stopId = train.boardAt.id,
            stopName = TransitIndex.cleanStopName(train.boardAt.name),
            latitude = train.boardAt.latitude,
            longitude = train.boardAt.longitude,
            spareMinutes = spare,
            destination = destination,
            exitStopId = exit.id,
            exit = AlertPlace(TransitIndex.cleanStopName(exit.name), exit.latitude, exit.longitude),
            departsAt = departsAt,
            arrivesAt = departsAt + (train.arrivalSeconds - train.departureSeconds) * 1000L,
            walkMetres = train.walkingMetres
        )
    }
    val choice = journeyChoice ?: return null
    val pattern = choice.pattern
    val stop = choice.boardAt
    val exit = choice.transferAt ?: choice.destination
    // A run out of the timetable is no bus the reminder could follow: it goes by the clock, as for a train.
    // When that one is too soon, the reminder is for a live bus behind it.
    val followed = if (worthReminding()) choice.vehicle.id else nextToRemind()?.vehicleId ?: choice.vehicle.id
    val byClock = BusTimetable.isRun(followed)
    val planned = System.currentTimeMillis() -
        (journeyTimesAsOf?.let { SystemClock.elapsedRealtime() - it } ?: 0L)
    return BusAlert(
        route = pattern.route,
        routeId = pattern.routeId,
        patternId = pattern.id,
        headsign = TransitIndex.readableCase(pattern.headsign),
        vehicleId = followed.takeUnless { byClock },
        stopId = stop.id,
        stopName = TransitIndex.cleanStopName(stop.name),
        latitude = stop.latitude,
        longitude = stop.longitude,
        spareMinutes = spare,
        destination = destination,
        exitStopId = exit.id,
        exit = AlertPlace(TransitIndex.cleanStopName(exit.name), exit.latitude, exit.longitude),
        departsAt = if (byClock) planned + (choice.boardingEtaSeconds * 1000).toLong() else 0,
        arrivesAt = if (byClock) planned + (choice.firstExitSeconds * 1000).toLong() else 0,
        walkMetres = choice.walkingMetres
    )
}
