package it.mato.livebus

import android.location.Location

/** The reminder following the ride the rider is on, if they are on one. */
internal fun MainActivity.rideAboard(): BusAlert? =
    AlertPreferences.load(this)?.takeIf { AlertPreferences.loadStage(this).first == AlertStage.RIDING }

/** Where the ride is taking them, and in how long when positions or the timetable say. */
internal fun MainActivity.rideStatus(alert: BusAlert): String {
    val exit = alert.exit?.name ?: alert.stopName
    val seconds = if (alert.isScheduled) (alert.arrivesAt - System.currentTimeMillis()) / 1000f else {
        val vehicleId = AlertPreferences.loadStage(this).second
        val age = (android.os.SystemClock.elapsedRealtime() - trackedAt) / 1000f
        alert.exitStopId?.let { stopId ->
            trackedFleet.filter { it.vehicle.id == vehicleId && it.pattern.routeId == alert.routeId }
                .mapNotNull { BusAlertService.etaAt(it, stopId) }.filter { it.isFinite() }.minOrNull()?.minus(age)
        }
    }
    return getString(R.string.ride_line, alert.route,
        if (seconds != null && seconds > 0f) getString(R.string.status_riding, exit, ceilMinutes(seconds))
        else getString(R.string.status_riding_unknown, exit))
}

/** Whether the journey to [address] is the one the rider is riding: then no other way there is wanted. */
internal fun MainActivity.ridingTo(address: Pair<Double, Double>): Boolean {
    val to = rideAboard()?.destination ?: return false
    val apart = FloatArray(1)
    Location.distanceBetween(to.latitude, to.longitude, address.first, address.second, apart)
    return apart[0] < SAME_RIDE_METRES && customStart == null && travelTime == null
}

/** Puts the ride in the panel, instead of ways to get somewhere from a bus that is already going there. */
internal fun MainActivity.showRide() {
    val alert = rideAboard() ?: return
    trips = emptyList()
    openRide = null
    showJourneyMessage(rideStatus(alert), null, MessageAction(R.string.stop_reminder) {
        stopAlert()
        followRide()
    })
    rideShown = true
    showPanelParts()
    renderVehicles()
}

/** Keeps the panel in step with the reminder: boarding brings the ride up, getting off puts it away. */
internal fun MainActivity.followRide() {
    val destination = plannedDestination ?: return
    if (binding.journeyCard.visibility != android.view.View.VISIBLE) return
    if (ridingTo(destination.second)) {
        if (!rideShown) showRide() else rideAboard()?.let { binding.sharedDirections.text = rideStatus(it) }
    } else if (rideShown) {
        rideShown = false
        refreshJourney()
    }
}

private const val SAME_RIDE_METRES = 60f
