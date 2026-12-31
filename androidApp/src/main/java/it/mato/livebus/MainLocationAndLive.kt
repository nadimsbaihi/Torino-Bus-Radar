package it.mato.livebus

import androidx.annotation.StringRes
import androidx.core.view.GravityCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.IOException
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.channels.awaitClose
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationCallback
import android.os.Looper
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.osmdroid.util.GeoPoint
import kotlin.coroutines.resume
import kotlin.math.roundToInt

private const val STALE_NOTICE_VERSION = "stale_notice_version"
private const val MISSING_REFRESHES_BEFORE_REPLAN = 3
private const val LOCATE_MIN_ZOOM = 14.0
private const val FOLLOW_INTERVAL_MILLIS = 10_000L
private const val FOLLOW_MIN_METRES = 5f
private const val LATE_POSITION_SECONDS = 120
private const val SAME_PLACE_METRES = 30.0
private const val REMEASURE_WALK_METRES = 25.0
private const val ROUGH_FIX_METRES = 100f
private const val ROUGH_FIX_PATIENCE_NANOS = 60_000_000_000L
private const val FRESHNESS_TICK_MILLIS = 5_000L
private const val FRESHNESS_QUIET_SECONDS = 30
private const val CHANGE_REPLAN_MILLIS = 60_000L
private const val TURNAROUND_GRACE_MILLIS = 5 * 60_000L
private val TRAILING_LETTERS = Regex("[A-Za-z]+$")

internal suspend fun MainActivity.geocode(query: String): Pair<Double, Double>? {
    lastGeocodedAddress?.takeIf { it.first == query }?.let { return it.second }
    // The rider's own names come first, and need no bundled data to resolve.
    savedPlaces.byName(query)?.let { saved ->
        lastResolvedPlace = saved.asOfflinePlace(exactMatch = true)
        return (saved.latitude to saved.longitude).also { lastGeocodedAddress = query to it }
    }
    MapPin.parse(query)?.let { return it.also { spot -> lastGeocodedAddress = query to spot } }
    val matches = withContext(Dispatchers.IO) {
        offlineCity.search(query, currentLocation.latitude, currentLocation.longitude)
    }
    val place = matches.firstOrNull { it.exactMatch } ?: matches.singleOrNull()
    if (place == null) return null
    lastResolvedPlace = place
    return (place.latitude to place.longitude).also { lastGeocodedAddress = query to it }
}

internal fun MainActivity.startRefreshing(forceRefresh: Boolean = false) {
    refreshJob?.cancel()
    refreshJob = lifecycleScope.launch {
        var forceNextFetch = forceRefresh
        // Polling stops in the background (BusAlertService does its own) and fetches at once on return.
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch {
                while (isActive) {
                    delay(FRESHNESS_TICK_MILLIS)
                    if (liveStatusFetchedAt != null) updateLiveStatus()
                    // Also while the feed is down: minutes that stand still mislead more than ones that count.
                    val lost = updateJourneyTimes()
                    // The metro, the trains and a bus by the timetable leave by the clock; for a live bus the
                    // next positions say more.
                    if (firstTrain() != null || ridesByTimetable || panelView == PanelView.TRIPS) replanIfLost(lost)
                    // A reminder can end by itself, or from its notification.
                    followRide()
                    updateReminderPill()
                    refreshRadar()
                }
            }
            while (isActive) {
                fetchVehicles(forceNextFetch)
                forceNextFetch = false
                delay(15_000)
            }
        }
    }
}

/**
 * The buses in service among [vehicles]. The bus index is several megabytes of timetable: reading
 * it on the main thread held the splash screen for seconds, so it is read, and used, off it.
 */
internal suspend fun MainActivity.inService(vehicles: List<LiveVehicle>) =
    withContext(Dispatchers.Default) { transitIndex.inService(vehicles) }

/**
 * Follows the buses of every feed: the planner's speeds learn from how far each got since the last one,
 * and the journey on screen takes its times from where they are now.
 */
private fun MainActivity.trackLiveBuses(vehicles: List<LiveVehicle>) {
    trackingJob?.cancel()
    trackingJob = lifecycleScope.launch {
        val at = SystemClock.elapsedRealtime()
        val tracked = withContext(Dispatchers.Default) {
            runCatching { transitIndex.trackVehicles(vehicles) }.getOrNull()
        }
        withContext(Dispatchers.Default) {
            BusSpeedStore.save(applicationContext)
            TerminusWaitStore.save(applicationContext)
        }
        if (tracked == null || planningJob?.isActive == true) return@launch
        trackedFleet = tracked
        trackedAt = at
        refreshRadar()
        // Out of sight there is nobody to plan again for; the next positions come with the next visit.
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
        val lost = updateJourneyTimes(tracked)
        if (liveBusTakesOver(tracked)) replanIfLost(true, R.string.live_again_replanning) else replanIfLost(lost)
    }
}

/** Plans again when the ride or a change in it is [lost], though not at every feed: a new plan starts from the same estimates. */
private fun MainActivity.replanIfLost(lost: Boolean, @StringRes message: Int = R.string.bus_passed_replanning) {
    val now = SystemClock.elapsedRealtime()
    if (!lost || planningJob?.isActive == true || now - lastChangeReplanAt <= CHANGE_REPLAN_MILLIS) return
    if (requestAutomaticReplan(message)) lastChangeReplanAt = now
}

private suspend fun MainActivity.fetchVehicles(forceRefresh: Boolean) {
    // A screen rebuilt by a theme change starts with the buses the app already has, not an empty
    // map for the half minute GTT can take to answer.
    if (liveVehicles.isEmpty()) repository.lastFetch()?.let { (vehicles, fetchedAt) ->
        try {
            liveVehicles = inService(vehicles)
            liveStatusFetchedAt = fetchedAt
            updateLiveStatus()
            renderVehicles()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(MainActivity.TAG, "Could not show cached vehicles", error)
        }
    }
    // The routine refresh keeps the label as it is: "Connecting…" every 15 s would read as trouble.
    // Only a first fetch, or one the rider asked for, says it is under way.
    if (forceRefresh || liveVehicles.isEmpty()) {
        liveStatusFetchedAt = null
        setLiveStatus(getString(R.string.connecting), R.color.ink)
    }
    runCatching {
        val raw = repository.vehicles(forceRefresh)
        raw to inService(raw)
    }
        .onSuccess { (raw, filtered) ->
            liveVehicles = filtered
            feedDown = false
            updateJourneyNotice()
            liveStatusFetchedAt = SystemClock.elapsedRealtime()
            updateLiveStatus()
            warnIfDataOutOfDate(raw)
            trackLiveBuses(filtered)
            if (!activeBusNeedsReplan(filtered) || !requestAutomaticReplan()) renderVehicles()
            refreshStopArrivals()
            refreshIncomingBuses?.invoke()
        }
        .onFailure {
            if (it is CancellationException) throw it
            Log.e(MainActivity.TAG, "Unable to refresh GTT live positions", it)
            // One failed refresh does not empty the map: the last buses stay, fading as they age, until too old.
            liveVehicles = liveVehicles.filter { vehicle ->
                vehicle.ageSeconds <= GttRepository.MAX_POSITION_AGE_SECONDS }
            liveStatusFetchedAt = null
            feedDown = true
            updateJourneyNotice()
            renderVehicles()
            refreshStopArrivals()
            refreshIncomingBuses?.invoke()
            setLiveStatus(getString(R.string.feed_unavailable), R.color.warning)
        }
}

/** Tells the rider once per app version that the bundled bus data no longer matches the feed. */
private fun MainActivity.warnIfDataOutOfDate(vehicles: List<LiveVehicle>) {
    if (!transitIndex.looksOutOfDate(vehicles)) return
    val preferences = getSharedPreferences(MainActivity.JOURNEY_STORE, Context.MODE_PRIVATE)
    if (preferences.getInt(STALE_NOTICE_VERSION, 0) == BuildConfig.VERSION_CODE) return
    if (staleDataChecked) return
    staleDataChecked = true
    // A newer timetable may be out already; only without one is there anything to tell the rider.
    updates.checkForData(stale = true) {
        preferences.edit().putInt(STALE_NOTICE_VERSION, BuildConfig.VERSION_CODE).apply()
        showLingering {
            snackbar(R.string.data_out_of_date, Snackbar.LENGTH_INDEFINITE).setAction(android.R.string.ok) {}
        }
    }
}

/** How far a bus is and how much its place can be trusted: a fix's age, or that it is estimated. */
internal fun MainActivity.busDetails(vehicle: LiveVehicle) =
    // How far from nowhere in particular would be a made-up number.
    (if (originLocation == null && customStart == null) ""
        else getString(R.string.distance_away, formatDistance(this, distanceTo(vehicle))) + " · ") +
        if (vehicle.estimated) getString(R.string.bus_position_estimated)
        else if (vehicle.ageSeconds < 60) getString(R.string.position_just_now)
        else getString(R.string.bus_position_age, (vehicle.ageSeconds + 59) / 60)

// A late bus is already faded on the map; the label only counts them, the estimated ones apart.
internal fun MainActivity.updateLiveStatus() {
    val ago = liveStatusFetchedAt?.let { freshnessSuffix((SystemClock.elapsedRealtime() - it) / 1000) }.orEmpty()
    val estimated = liveVehicles.count { it.estimated }
    // GTT can answer promptly with positions minutes old: that is not live, whenever they were fetched.
    val late = liveVehicles.count { !it.estimated && it.ageSeconds > LATE_POSITION_SECONDS } * 2 > liveVehicles.size
    val count = if (late) R.plurals.delayed_bus_count else R.plurals.live_bus_count
    val status = if (liveVehicles.isEmpty()) getString(R.string.no_bus_positions)
        else if (estimated == liveVehicles.size) resources.getQuantityString(R.plurals.estimated_bus_count, estimated, estimated)
        else (liveVehicles.size - estimated).let { resources.getQuantityString(count, it, it) } +
            if (estimated > 0) " · " + resources.getQuantityString(R.plurals.estimated_bus_count, estimated, estimated) else ""
    setLiveStatus(status + ago, if (liveVehicles.isEmpty() || late) R.color.warning else R.color.live_green)
}

/** " · updated 45 s ago"; quiet while the 15-second refresh keeps up, so it shows only when one is overdue. */
internal fun MainActivity.freshnessSuffix(seconds: Long): String = when {
    seconds < FRESHNESS_QUIET_SECONDS -> ""
    seconds < 60 -> " · " + getString(R.string.updated_seconds_ago, seconds.toInt())
    else -> " · " + getString(R.string.updated_minutes_ago, (seconds / 60).toInt())
}

internal fun MainActivity.setLiveStatus(status: String, color: Int) {
    binding.liveStatus.text = status
    binding.liveStatus.setTextColor(getColor(color))
    // The refresh icon is always there, so the label reads as the button it is: a tap fetches the buses again.
    binding.liveStatus.setCompoundDrawablesRelative(null, null,
        JourneyGuideRenderer.sizedIcon(this, R.drawable.ic_refresh, binding.liveStatus.textSize * 1.2f, color), null)
    binding.liveStatus.contentDescription = getString(R.string.live_status_retry, status)
}

internal fun MainActivity.activeBusNeedsReplan(vehicles: List<LiveVehicle>): Boolean {
    val journey = journeyChoice ?: return false
    // One planned for later rides no bus that is out there now.
    if (travelTime != null) return false
    // Nor does one the timetable stands in for: no feed will ever list it. See [liveBusTakesOver].
    if (journey.scheduled) return false
    if (walkingMode || automaticReplanPending || planningJob?.isActive == true) return false
    // A bus changed to counts as much as the first one: without it the times on screen are guesses.
    val trainFirst = mixedJourneyChoice?.busFirst == false
    val connecting = if (trainFirst) journey.vehicle.id else journey.secondLeg?.vehicle?.id
    if (connecting == null || vehicles.any { it.id == connecting }) missingConnectionRefreshes = 0
    else if (++missingConnectionRefreshes >= MISSING_REFRESHES_BEFORE_REPLAN) return true
    // Whether it has gone past the change is for LiveTimes to say.
    if (trainFirst) return false
    val vehicle = vehicles.firstOrNull { it.id == journey.vehicle.id }
    if (vehicle == null) {
        // One refresh without the bus is usually the feed hiccuping, not the bus leaving.
        return ++missingBusRefreshes >= MISSING_REFRESHES_BEFORE_REPLAN
    }
    missingBusRefreshes = 0
    val pattern = transitIndex.matchDirection(vehicle) ?: return true
    // A bus planned to turn around is still on its last run, not past the stop; give it a few
    // minutes beyond the timetable before deciding it went to the depot instead.
    journey.turnaround?.let {
        if (pattern.id == it.previousPatternId &&
            !it.overdue(System.currentTimeMillis(), TURNAROUND_GRACE_MILLIS)) return false
    }
    // Another variant of the same line can serve the stop just as well.
    return if (pattern.id == journey.pattern.id)
        !transitIndex.isStopIndexAhead(vehicle, pattern, journey.boardStopIndex)
    else !transitIndex.isBoardingStopAhead(vehicle, pattern, journey.boardAt.id)
}

/** Plans the journey on screen again; not over another destination being typed, which false says. */
internal fun MainActivity.requestAutomaticReplan(@StringRes message: Int = R.string.bus_passed_replanning): Boolean {
    if (plannedDestination?.let { ridingTo(it.second) } == true) return false
    val typed = binding.destinationInput.text.toString().trim()
    if (automaticReplanPending || typed.isEmpty() || typed != plannedDestination?.first ||
        binding.destinationInput.isPopupShowing) return false
    automaticReplanPending = true
    findDestinationRoute(message, keepOpen = true)
    return true
}

private fun MainActivity.distanceTo(vehicle: LiveVehicle): Float {
    val output = FloatArray(1)
    Location.distanceBetween(
        startPoint.latitude, startPoint.longitude,
        vehicle.latitude, vehicle.longitude, output
    )
    return output[0]
}

internal fun MainActivity.deviceLocationEnabled() =
    LocationManagerCompat.isLocationEnabled(getSystemService(LocationManager::class.java))

internal fun MainActivity.openLocationSettings() {
    locationSettings.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
}

internal fun MainActivity.hasLocationPermission() =
    ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED ||
    ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

internal fun MainActivity.requestLocation(moveMap: Boolean = true) {
    lifecycleScope.launch {
        binding.locationButton.isEnabled = false
        try {
            val location = obtainLocation()
            if (location == null) {
                showLocationHint()
            } else if (planningJob?.isActive != true) {
                followLocation()
                val here = GeoPoint(location.latitude, location.longitude)
                if (customStart == null && binding.journeyCard.visibility == View.VISIBLE && journeyTimesAsOf != null) {
                    if (here.distanceToAsDouble(currentLocation) > REMEASURE_WALK_METRES) remeasureWalk(here)
                } else if (customStart != null || binding.journeyCard.visibility != View.VISIBLE || walkingFromOrigin == null) {
                    currentLocation = here
                }
                if (moveMap) {
                    // The zoom is the rider's, unless it shows so much that the way back to them is no help.
                    if (binding.map.zoomLevelDouble < LOCATE_MIN_ZOOM) binding.map.controller.setZoom(16.0)
                    glideTo(here)
                }
                renderVehicles()
            }
        } finally {
            binding.locationButton.isEnabled = true
        }
    }
}

@SuppressLint("MissingPermission")
internal suspend fun MainActivity.obtainLocation(): Location? {
    if (!deviceLocationEnabled()) {
        Log.i(MainActivity.TAG, "Device location is switched off")
        return null
    }
    if (!hasLocationPermission()) {
        val pending = permissionRequest ?: CompletableDeferred<Boolean>().also {
            permissionRequest = it
            locationPermission.launch(arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION
            ))
        }
        if (!pending.await()) return null
    }
    originLocation?.takeIf {
        SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos in 0..30_000_000_000L
    }?.let { return it }
    val pending = locationRequest?.takeIf { it.isActive } ?: lifecycleScope.async {
        val location = withTimeoutOrNull(12_000) {
            suspendCancellableCoroutine<Location?> { continuation ->
                val cancellation = CancellationTokenSource()
                continuation.invokeOnCancellation { cancellation.cancel() }
                val request = CurrentLocationRequest.Builder()
                    .setMaxUpdateAgeMillis(30_000)
                    .setDurationMillis(10_000)
                    .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
                    .build()
                locationClient.getCurrentLocation(request, cancellation.token)
                    .addOnSuccessListener { if (continuation.isActive) continuation.resume(it) }
                    .addOnFailureListener { if (continuation.isActive) continuation.resume(null) }
            }
        }
        location?.takeIf {
            it.hasAccuracy() && it.latitude.isFinite() && it.longitude.isFinite() &&
                SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos in 0..30_000_000_000L
        }?.also { originLocation = it }
    }.also { locationRequest = it }
    return pending.await()
}

/** Keeps the rider's dot, and the walk of the journey on screen, where they are while the app is open. */
internal fun MainActivity.followLocation() {
    if (followJob?.isActive == true || !hasLocationPermission()) return
    followJob = lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            locationUpdates().collect(::onRiderMoved)
        }
    }
}

@SuppressLint("MissingPermission")
private fun MainActivity.locationUpdates() = callbackFlow {
    val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { trySend(it) }
        }
    }
    try {
        locationClient.requestLocationUpdates(
            LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, FOLLOW_INTERVAL_MILLIS)
                .setMinUpdateDistanceMeters(FOLLOW_MIN_METRES).build(),
            callback, Looper.getMainLooper())
    } catch (error: SecurityException) {
        // The permission can be taken back at any moment; the app then goes on without a dot that moves.
        Log.w(MainActivity.TAG, "Location updates refused", error)
        close()
    }
    awaitClose { locationClient.removeLocationUpdates(callback) }
}

internal fun MainActivity.onRiderMoved(location: Location) {
    if (!location.hasAccuracy() || !location.latitude.isFinite() || !location.longitude.isFinite()) return
    val previous = originLocation
    // A rough fix (from the network, indoors) must not throw the dot off a good one from moments ago.
    if (previous != null && location.accuracy > ROUGH_FIX_METRES && previous.accuracy < location.accuracy &&
        location.elapsedRealtimeNanos - previous.elapsedRealtimeNanos < ROUGH_FIX_PATIENCE_NANOS) return
    originLocation = location
    val here = GeoPoint(location.latitude, location.longitude)
    youMarker?.position = here
    binding.map.invalidate()
    if (customStart != null || planningJob?.isActive == true) return
    if (binding.journeyCard.visibility != View.VISIBLE || journeyTimesAsOf == null) {
        if (binding.journeyCard.visibility != View.VISIBLE || walkingFromOrigin == null) currentLocation = here
    } else if (here.distanceToAsDouble(currentLocation) > REMEASURE_WALK_METRES) {
        // The journey is measured and drawn from one point; both move to the new one together.
        remeasureWalk(here)
    }
}

internal fun MainActivity.showLocationHint() {
    val hasDestination = !binding.destinationInput.text.isNullOrBlank()
    // With no journey asked for, a journey panel holding only a complaint is the wrong place:
    // the map stays as it is and a bar at the bottom says what is wrong.
    if (!hasDestination && binding.journeyCard.visibility != View.VISIBLE) {
        val (message, action) = when {
            !deviceLocationEnabled() ->
                R.string.device_location_off to MessageAction(R.string.turn_on_location) { openLocationSettings() }
            !hasLocationPermission() ->
                R.string.location_permission_required to MessageAction(R.string.allow_location) { askForLocationAgain() }
            else -> R.string.location_unavailable to MessageAction(R.string.retry) { requestLocation() }
        }
        snackbar(message, Snackbar.LENGTH_LONG)
            .setAction(action.label) { action() }
            .show()
        return
    }
    when {
        !deviceLocationEnabled() -> showJourneyMessage(getString(R.string.device_location_off),
            R.drawable.ic_my_location, MessageAction(R.string.turn_on_location) { openLocationSettings() },
            offerStart = hasDestination)
        !hasLocationPermission() -> showJourneyMessage(getString(R.string.location_permission_required),
            R.drawable.ic_my_location, MessageAction(R.string.allow_location) { askForLocationAgain() },
            offerStart = hasDestination)
        // No fix yet, often indoors: a journey can still start from somewhere chosen.
        else -> showJourneyMessage(getString(R.string.location_unavailable), R.drawable.ic_my_location,
            if (hasDestination) MessageAction(R.string.choose_start) {
                showStartMenu(binding.locationSettingsButton)
            } else null)
    }
}

/** Asks again while Android still lets the app ask; once it does not, the app's settings page is the way. */
private fun MainActivity.askForLocationAgain() {
    if (shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) {
        if (binding.destinationInput.text.isNullOrBlank()) requestLocation() else findDestinationRoute()
    } else {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)))
    }
}

internal fun MainActivity.consumeSharedDirections(intent: Intent?) {
    if (intent?.action != Intent.ACTION_SEND) return
    val mime = intent.type?.substringBefore(';')?.trim()
    if (!mime.equals("text/plain", ignoreCase = true)) return
    val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().take(2_000)
    intent.action = null
    when (val target = SharedText.parse(shared)) {
        is SharedTarget.Point -> goToSentPoint(target.latitude, target.longitude, target.name)
        is SharedTarget.Line -> showSharedLine(target)
        is SharedTarget.Search -> searchFor(target)
        is SharedTarget.ShortLink -> askToLookUp(target.link)
        null -> snackbar(R.string.shared_not_understood, Snackbar.LENGTH_LONG).show()
    }
}

private fun MainActivity.searchFor(target: SharedTarget.Search) {
    startAfresh()
    sheetPulled = false
    revealRouteCard(0f)
    binding.destinationInput.setText(target.queries.first(), false)
    submitSearch(target.queries.drop(1), target.link?.let { link -> { askToLookUp(link) } }, withLines = false)
}

/** "Linea 451" may be a bookshop: only a line that GTT runs is shown, and anything else is looked for. */
private fun MainActivity.showSharedLine(target: SharedTarget.Line) {
    lifecycleScope.launch {
        val known = try {
            withContext(Dispatchers.Default) { allBusLines() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(MainActivity.TAG, "Lines could not be read", error)
            emptyList()
        }
        val line = SharedText.lineIn(target, known)
        if (line == null) {
            target.otherwise?.let(::searchFor) ?: snackbar(R.string.shared_not_understood, Snackbar.LENGTH_LONG).show()
            return@launch
        }
        startAfresh()
        planningJob?.cancel()
        showOnlyLine(line, frame = true)
        snackbar(getString(R.string.shared_route_found, line), Snackbar.LENGTH_LONG).show()
    }
}

/** What is asked for from outside is a journey of its own: from the rider, now, with the menu out of the way. */
private fun MainActivity.startAfresh() {
    customStart = null
    travelTime = null
    plannedFrom = null
    updateWhenChip()
    binding.drawer.closeDrawer(GravityCompat.START)
}

// As far as GTT's furthest lines go, and a little beyond.
private val SERVED_LATITUDES = 44.3..45.6
private val SERVED_LONGITUDES = 7.1..8.5

/** A place sent by another app, which can be anywhere on earth. */
private fun MainActivity.goToSentPoint(latitude: Double, longitude: Double, name: String?) {
    if (latitude in SERVED_LATITUDES && longitude in SERVED_LONGITUDES) {
        startAfresh()
        goToMapPoint(GeoPoint(latitude, longitude), name)
    } else snackbar(getString(R.string.sent_place_too_far, name?.takeIf { it.isNotBlank() }
        ?: MapPin.format(latitude, longitude)), Snackbar.LENGTH_LONG).show()
}

/** A shortened link is read only by asking its maker, which the rider has to agree to each time. */
internal fun MainActivity.askToLookUp(link: String) {
    if (isFinishing || isDestroyed) return
    val owner = ShortLinks.owner(link)
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.look_up_link)
        .setMessage(getString(R.string.look_up_link_message, owner))
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.look_up) { _, _ -> lookUp(link) }
        .show()
}

private fun MainActivity.lookUp(link: String) {
    lifecycleScope.launch {
        binding.searchProgress.visibility = View.VISIBLE
        val target = try {
            ShortLinks.resolve(link)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(MainActivity.TAG, "Could not look a link up", error)
            snackbar(R.string.look_up_failed, Snackbar.LENGTH_LONG)
                .setAction(R.string.retry) { lookUp(link) }.show()
            return@launch
        } finally {
            if (planningJob?.isActive != true) binding.searchProgress.visibility = View.GONE
        }
        when (target) {
            is SharedTarget.Point -> goToSentPoint(target.latitude, target.longitude, target.name)
            is SharedTarget.Search -> searchFor(target)
            else -> snackbar(R.string.shared_not_understood, Snackbar.LENGTH_LONG).show()
        }
    }
}

private fun validCoordinate(latitude: Double, longitude: Double) =
    latitude.isFinite() && longitude.isFinite() && latitude in -90.0..90.0 && longitude in -180.0..180.0

/** A home-screen shortcut for a saved place: plan a journey there. */
internal fun MainActivity.consumeGoToPlace(intent: Intent?) {
    if (intent?.action != PlaceShortcuts.ACTION_GO_TO_PLACE) return
    intent.action = null
    val name = intent.getStringExtra(PlaceShortcuts.EXTRA_NAME)?.takeIf { it.isNotBlank() } ?: return
    if (!intent.hasExtra(PlaceShortcuts.EXTRA_LATITUDE) || !intent.hasExtra(PlaceShortcuts.EXTRA_LONGITUDE)) return
    val latitude = intent.getDoubleExtra(PlaceShortcuts.EXTRA_LATITUDE, Double.NaN)
    val longitude = intent.getDoubleExtra(PlaceShortcuts.EXTRA_LONGITUDE, Double.NaN)
    if (!validCoordinate(latitude, longitude)) return
    // Follow the saved place if it was moved since the shortcut was made.
    val place = savedPlaces.byName(name)?.asOfflinePlace(exactMatch = true)
        ?: OfflinePlace(name, name, latitude, longitude, SavedPlace.KIND, true)
    startAfresh()
    chooseDestination(place)
}

/** A tapped reminder: back to the journey it is for. */
internal fun MainActivity.consumeReminder(intent: Intent?) {
    if (intent?.action != PlaceShortcuts.ACTION_OPEN_REMINDER) return
    intent.action = null
    val name = intent.getStringExtra(PlaceShortcuts.EXTRA_NAME)?.takeIf { it.isNotBlank() } ?: return
    if (!intent.hasExtra(PlaceShortcuts.EXTRA_LATITUDE) || !intent.hasExtra(PlaceShortcuts.EXTRA_LONGITUDE)) return
    val latitude = intent.getDoubleExtra(PlaceShortcuts.EXTRA_LATITUDE, Double.NaN)
    val longitude = intent.getDoubleExtra(PlaceShortcuts.EXTRA_LONGITUDE, Double.NaN)
    if (!validCoordinate(latitude, longitude)) return
    reopenJourney(AlertPlace(name, latitude, longitude))
}

/** Shows the journey to [place] from where the rider is, unless it is on screen already. */
internal fun MainActivity.reopenJourney(place: AlertPlace) {
    val point = GeoPoint(place.latitude, place.longitude)
    val showing = directDestination?.let { it.distanceToAsDouble(point) < SAME_PLACE_METRES } == true
    if (showing && customStart == null && travelTime == null && binding.journeyCard.visibility == View.VISIBLE) return
    startAfresh()
    goToMapPoint(point, place.name.takeIf { MapPin.parse(it) == null })
}

private fun geoTarget(intent: Intent?): GeoTarget? =
    if (intent?.action == Intent.ACTION_VIEW) intent.data?.toString()?.let(GeoUri::parse) else null

/** A `geo:` link from another app: plan a journey there, as a long press on the map would. */
internal fun MainActivity.consumeGeoLink(intent: Intent?) {
    val target = geoTarget(intent) ?: return
    intent!!.action = null
    when (target) {
        is GeoTarget.Point -> goToSentPoint(target.latitude, target.longitude, target.label)
        is GeoTarget.Search -> {
            startAfresh()
            sheetPulled = false
            revealRouteCard(0f)
            binding.destinationInput.setText(target.query, false)
            submitSearch()
        }
    }
}

// Lines that differ only by a suffix ("13" and "13+", "10" and "10N") must stay apart, so take
// the name from the feed; stripping letters is only the guess for an unknown route.
internal fun MainActivity.normalizeRoute(route: String) = transitIndex.routeName(route)
    ?: route.removePrefix("gtt:").replace(TRAILING_LETTERS, "")
