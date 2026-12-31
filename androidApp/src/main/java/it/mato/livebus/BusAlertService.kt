package it.mato.livebus

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import android.app.Notification
import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resume

/**
 * Tells the rider when to set off for their bus, so they reach the stop with the spare time they
 * asked for, then follows that bus until it has taken them. A bus that leaves without them hands
 * over to the next one of the line, and the reminder starts again for it. Once on board, it says
 * when to get off. A metro or train is followed by its timetable instead, having no live position.
 */
class BusAlertService : Service() {
    private enum class Phase {
        // The rider has not been told to go yet; the bus to go for can still change.
        WAITING,
        // Told to go (or already at the stop): only this bus is followed.
        HEADING,
        // The bus has just passed the stop: is the rider on it?
        CHECKING
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repository = GttRepository.shared
    // The app's own, so a timetable reloaded meanwhile is used here too. Its first reading takes
    // seconds: ask for it only from the polling, never on the main thread.
    private val transitIndex: TransitIndex get() = (application as MatoApplication).transitIndex
    private val locationClient by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var pollingJob: Job? = null
    // The waits between checks run on a clock that pauses during deep sleep, so keep the CPU awake while running.
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MatoLiveBus:reminder")
            .apply { setReferenceCounted(false) }
    }
    // Held to post/stop notifications and swap the active reminder, so an ending run cannot cancel a newer one.
    private val noticeLock = Any()
    private var activeToken = 0L
    private var latestStartId = 0
    // Vehicle IDs are reused all day, so "has passed" is forgotten after a while.
    private val passedVehicles = mutableMapOf<String, Long>()
    private var lastStatus = ""

    // The last walk worked out, kept while the rider has not moved much since.
    private var walkFrom: Location? = null
    private var walkMetres = 0f

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            finish()
            return START_NOT_STICKY
        }
        val alert = AlertPreferences.load(this)
        val status = when {
            alert == null -> ""
            alert.isScheduled -> getString(R.string.status_departs, alert.stopName, clock(alert.departsAt))
            else -> getString(R.string.status_looking, alert.route, alert.stopName)
        }
        // Android wants every service started this way in the foreground, if only to end at once.
        val entered = enterForeground(alert?.let { ongoingNotification(it, status) } ?: plainNotification())
        if (alert == null) {
            finish()
            return START_NOT_STICKY
        }
        if (!entered) {
            interrupt()
            return START_NOT_STICKY
        }
        synchronized(noticeLock) {
            latestStartId = startId
            val token = ++activeToken
            val previous = pollingJob
            previous?.cancel()
            wakeLock.acquire(awakeMillis(alert, System.currentTimeMillis()))
            pollingJob = scope.launch {
                // What one reminder keeps in this service is not for two to write in.
                previous?.join()
                if (synchronized(noticeLock) { activeToken != token }) return@launch
                lastStatus = status
                walkFrom = null
                passedVehicles.clear()
                if (alert.isScheduled) pollTimetable(alert, token) else poll(alert, token)
            }
        }
        return START_STICKY
    }

    /**
     * Goes to the foreground, with the rider's position if Android lets it. It does not without the
     * permission, nor for a service it starts again by itself with the app closed; the reminder then
     * goes by the walk as planned. False when it may not run at all.
     */
    private fun enterForeground(notification: Notification): Boolean {
        val types = if (Build.VERSION.SDK_INT < 29) listOf(0) else listOfNotNull(
            (ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                .takeIf { mayLocate() },
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        for (type in types) {
            try {
                ServiceCompat.startForeground(this, ONGOING_ID, notification, type)
                return true
            } catch (error: SecurityException) {
                Log.w(TAG, "Foreground type $type refused", error)
            } catch (error: IllegalStateException) {
                // Android 12 and later: not from the background.
                Log.w(TAG, "Foreground start refused", error)
                return false
            }
        }
        return false
    }

    /** Android 15 gives a service of this kind six hours a day; past them it has to stop within seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) = interrupt()

    /** Ends a reminder that Android will not let run on, and says so: the rider is counting on it. */
    private fun interrupt() {
        val alert = AlertPreferences.load(this)
        finish()
        if (alert == null) return
        getSystemService(NotificationManager::class.java).notify(MISSED_ID,
            NotificationCompat.Builder(this, LEAVE_CHANNEL)
                .setSmallIcon(R.drawable.ic_bus_notification)
                .setContentTitle(getString(R.string.reminder_interrupted, alert.route))
                .setContentText(getString(R.string.reminder_interrupted_detail))
                .setContentIntent(openAppIntent(alert))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build())
    }

    /** Ends the alert for good: nothing is left to restart it, and its notification goes away. */
    private fun finish() = synchronized(noticeLock) {
        activeToken++
        pollingJob?.cancel()
        pollingJob = null
        AlertPreferences.clear(this)
        letSleep()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun letSleep() {
        if (wakeLock.isHeld) wakeLock.release()
    }

    /** [finish] from within the polling, unless a newer reminder has already taken over from this one. */
    private suspend fun end(token: Long, startedAt: Long) {
        val context = currentCoroutineContext()
        synchronized(noticeLock) {
            if (activeToken != token || !context.isActive) return
            activeToken++
            pollingJob = null
            AlertPreferences.clearIfSame(this, startedAt)
            letSleep()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelfResult(latestStartId)
        }
    }

    private suspend fun poll(alert: BusAlert, token: Long) {
        val (stage, stageVehicleId) = AlertPreferences.loadStage(this)
        if (stage == AlertStage.RIDING && stageVehicleId != null) {
            ride(alert, stageVehicleId)
            end(token, alert.startedAt)
            return
        }
        // Started again after telling the rider to leave: that is not said twice.
        var phase = if (stage == AlertStage.HEADING) Phase.HEADING else Phase.WAITING
        // A run out of the timetable is never in the feed: looking for it would only hold up the bus that is.
        var targetId: String? = (stageVehicleId ?: alert.vehicleId)?.takeUnless(BusTimetable::isRun)
        // The bus the rider planned on and, once told to leave, the one they were told to leave for.
        var plannedId: String? = targetId
        var knownDirection: String? = null
        var lastTargetEta = Float.MAX_VALUE
        var lastTargetAt = 0L
        var lostPolls = 0
        var boarding = BoardingCheck()
        while (scope.isActive) {
            var nextDelay = POLL_MILLIS
            try {
                if (System.currentTimeMillis() > alert.expiresAt) {
                    end(token, alert.startedAt)
                    return
                }
                val index = transitIndex
                val direction = directionOf(index, alert) ?: knownDirection
                if (direction != null) knownDirection = direction
                val vehicles = index.inService(repository.vehicles())
                val tracked = index.trackVehicles(vehicles)
                BusSpeedStore.save(applicationContext)
                TerminusWaitStore.save(applicationContext)
                val onLine = tracked.filter {
                    it.pattern.routeId == alert.routeId && (direction == null || it.pattern.directionId == direction)
                }
                // A bus can be listed twice (its trip now and the one after turning round): the
                // soonest it reaches the stop is what counts.
                var arrivals = onLine
                    // One that turns back before the rider's stop comes too, but is no use to them.
                    .mapNotNull { entry -> etaAt(entry, alert.stopId, alert.exitStopId)?.let { entry.vehicle.id to it } }
                    .groupBy({ it.first }, { it.second })
                    .map { (id, etas) -> DepartureTiming.Arrival(id, etas.min()) }
                    .filterNot { hasPassed(it.vehicleId) }

                if (phase == Phase.CHECKING) {
                    val id = targetId
                    val bus = vehicles.firstOrNull { it.id == id }
                    val location = currentLocation(Priority.PRIORITY_HIGH_ACCURACY, FRESH_FIX_MILLIS)
                    val verdict = boarding.record(
                        location?.let { metresBetween(it, alert.latitude, alert.longitude) },
                        if (location != null && bus != null) metresBetween(location, bus.latitude, bus.longitude) else null
                    )
                    when (verdict) {
                        BoardingCheck.Verdict.ON_BOARD -> {
                            if (id != null) {
                                AlertPreferences.saveStage(this, AlertStage.RIDING, id)
                                ride(alert, id)
                            }
                            end(token, alert.startedAt)
                            return
                        }
                        BoardingCheck.Verdict.MISSED -> {
                            notifyMissed(alert, arrivals.minByOrNull { it.etaSeconds })
                            phase = Phase.WAITING
                            AlertPreferences.saveStage(this, AlertStage.WAITING)
                            targetId = null
                            plannedId = null
                            lastTargetEta = Float.MAX_VALUE
                        }
                        BoardingCheck.Verdict.UNSURE -> {
                            updateStatus(alert, getString(R.string.status_checking, alert.stopName))
                            delay(NEAR_POLL_MILLIS)
                            continue
                        }
                    }
                }

                targetId = DepartureTiming.follow(arrivals, plannedId, targetId)
                val followedId = targetId
                val target = arrivals.firstOrNull { it.vehicleId == followedId }
                if (phase == Phase.HEADING && target == null && followedId != null) {
                    val stillOnLine = onLine.any { it.vehicle.id == followedId }
                    if (stillOnLine && lastTargetEta <= PASS_WINDOW_SECONDS) {
                        // It was due and the stop is now behind it: it has come.
                        passedVehicles[followedId] = SystemClock.elapsedRealtime()
                        phase = Phase.CHECKING
                        boarding = BoardingCheck()
                        updateStatus(alert, getString(R.string.status_checking, alert.stopName))
                        delay(NEAR_POLL_MILLIS)
                        continue
                    }
                    // Out of the feed for a moment, or matched to the wrong trip: give it a few polls.
                    if (++lostPolls < LOST_POLLS_BEFORE_SWITCH) {
                        delay(POLL_MILLIS)
                        continue
                    }
                }
                val synthetic = phase == Phase.WAITING && target == null && followedId != null &&
                    lostPolls < LOST_POLLS_BEFORE_SWITCH - 1
                if (phase == Phase.WAITING && target == null && followedId != null && ++lostPolls < LOST_POLLS_BEFORE_SWITCH) {
                    // A bus standing at the terminus is on its next run in one feed and its last in another.
                    // Sent off for another bus for that, a rider would leave far too early.
                    if (lastTargetEta == Float.MAX_VALUE) {
                        updateStatus(alert, getString(R.string.status_looking, alert.route, alert.stopName))
                        delay(NEAR_POLL_MILLIS)
                        continue
                    }
                    val since = (SystemClock.elapsedRealtime() - lastTargetAt) / 1000f
                    arrivals = arrivals + DepartureTiming.Arrival(followedId, lastTargetEta - since)
                } else lostPolls = 0

                when (phase) {
                    Phase.WAITING -> {
                        val walk = walkToStop(alert)
                        if (walk == null) {
                            updateStatus(alert, getString(R.string.status_locating))
                            delay(POLL_MILLIS)
                            continue
                        }
                        val bus = DepartureTiming.chooseBus(arrivals, targetId, walk, alert.spareMinutes)
                        if (bus == null) {
                            targetId = null
                            updateStatus(alert, getString(R.string.status_looking, alert.route, alert.stopName))
                        } else {
                            targetId = bus.vehicleId
                            lastTargetEta = bus.etaSeconds
                            lastTargetAt = SystemClock.elapsedRealtime()
                            val leaveIn = DepartureTiming.leaveInSeconds(bus.etaSeconds, walk, alert.spareMinutes)
                            if (walk < DepartureTiming.AT_STOP_METRES) {
                                // Already at the stop: nothing to set off for, just the bus to wait for.
                                phase = Phase.HEADING
                                plannedId = targetId
                                AlertPreferences.saveStage(this, AlertStage.HEADING, targetId)
                                updateStatus(alert, busStatus(alert, bus.etaSeconds))
                            } else if (leaveIn <= FIRE_EARLY_SECONDS && !(synthetic && bus.vehicleId == followedId)) {
                                notifyLeave(alert, bus.etaSeconds, walk)
                                phase = Phase.HEADING
                                plannedId = targetId
                                AlertPreferences.saveStage(this, AlertStage.HEADING, targetId)
                                updateStatus(alert, busStatus(alert, bus.etaSeconds))
                            } else {
                                updateStatus(alert, getString(R.string.status_leave_in,
                                    ceilMinutes(leaveIn), alert.stopName, ceilMinutes(bus.etaSeconds)))
                                if (leaveIn < NEAR_SECONDS) nextDelay = NEAR_POLL_MILLIS
                            }
                        }
                    }
                    Phase.HEADING -> {
                        // The bus followed was lost for good: follow the soonest one instead.
                        val previousTargetId = targetId
                        val bus = target ?: arrivals.minByOrNull { it.etaSeconds }
                        targetId = bus?.vehicleId
                        if (bus == null) {
                            updateStatus(alert, getString(R.string.status_looking, alert.route, alert.stopName))
                        } else {
                            if (bus.vehicleId != previousTargetId) {
                                AlertPreferences.saveStage(this, AlertStage.HEADING, bus.vehicleId)
                            }
                            lastTargetEta = bus.etaSeconds
                            updateStatus(alert, busStatus(alert, bus.etaSeconds))
                            if (bus.etaSeconds < NEAR_SECONDS) nextDelay = NEAR_POLL_MILLIS
                        }
                    }
                    Phase.CHECKING -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Background bus alert refresh failed", error)
            }
            delay(nextDelay)
        }
    }

    /**
     * Follows bus [vehicleId] with the rider on it until their stop is near, and tells them. Their own
     * position counts as much as the bus's: the feed can lose a bus halfway.
     */
    private suspend fun ride(alert: BusAlert, vehicleId: String) {
        val exit = alert.exit ?: return
        val exitStopId = alert.exitStopId ?: return
        var gone = 0
        var knownDirection: String? = null
        while (scope.isActive && System.currentTimeMillis() <= alert.expiresAt) {
            try {
                val index = transitIndex
                val vehicles = index.inService(repository.vehicles())
                val direction = directionOf(index, alert) ?: knownDirection
                if (direction != null) knownDirection = direction
                // Not the run back it will make after this one, which may call at the same stop.
                val runs = index.trackVehicles(vehicles).filter {
                    it.vehicle.id == vehicleId && it.pattern.routeId == alert.routeId && it.turnaround == null &&
                        (direction == null || it.pattern.directionId == direction)
                }
                val bus = vehicles.firstOrNull { it.id == vehicleId }
                val eta = runs.mapNotNull { etaAt(it, exitStopId) }.filter { it.isFinite() }.minOrNull()
                val location = currentLocation(Priority.PRIORITY_HIGH_ACCURACY, FRESH_FIX_MILLIS)
                val toExit = location?.let { metresBetween(it, exit.latitude, exit.longitude) }
                if ((eta != null && eta <= GET_OFF_SECONDS) || (toExit != null && toExit <= GET_OFF_METRES)) {
                    // Near the stop by the rider's own position, what is left cannot be more than this.
                    notifyGetOff(alert, exit, (eta ?: 0f).coerceIn(0f, GET_OFF_SECONDS))
                    return
                }
                // The stop is behind the bus, or the rider is no longer on it: nothing left to say.
                val left = location != null && bus != null &&
                    metresBetween(location, bus.latitude, bus.longitude) > OFF_BUS_METRES
                if (left || (runs.isNotEmpty() && eta == null)) {
                    if (++gone >= LOST_POLLS_BEFORE_SWITCH) return
                } else gone = 0
                updateStatus(alert, if (eta != null) getString(R.string.status_riding, exit.name, ceilMinutes(eta))
                    else getString(R.string.status_riding_unknown, exit.name))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Could not follow the ride", error)
            }
            delay(NEAR_POLL_MILLIS)
        }
    }

    /** The same reminder for a metro, a train or a bus known from the timetable, by the clock: when to leave, then when to get off. */
    private suspend fun pollTimetable(alert: BusAlert, token: Long) {
        val rideMillis = alert.arrivesAt - alert.departsAt
        var told = AlertPreferences.loadStage(this).first != AlertStage.WAITING
        var seenAtStation = false
        var arrivesAt = alert.arrivesAt
        while (scope.isActive && System.currentTimeMillis() <= arrivesAt + AlertPreferences.LATE_MILLIS) {
            var nextDelay = POLL_MILLIS
            try {
                val now = System.currentTimeMillis()
                val departsIn = (alert.departsAt - now) / 1000f
                if (departsIn > 0f) {
                    val departs = getString(R.string.status_departs, alert.stopName, clock(alert.departsAt))
                    if (told) {
                        updateStatus(alert, departs)
                        // Seen at the station before the train goes, a rider who then has no fix is on it.
                        currentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, WALK_FIX_MILLIS)?.let {
                            if (metresBetween(it, alert.latitude, alert.longitude) < DepartureTiming.AT_STATION_METRES) {
                                seenAtStation = true
                            }
                        }
                    } else {
                        val walk = walkToStop(alert)
                        val leaveIn = walk?.let { DepartureTiming.leaveInSeconds(departsIn, it, alert.spareMinutes) }
                        if (walk == null || leaveIn == null) {
                            updateStatus(alert, getString(R.string.status_locating))
                        } else if (walk < DepartureTiming.AT_STOP_METRES || leaveIn <= FIRE_EARLY_SECONDS) {
                            if (walk < DepartureTiming.AT_STATION_METRES) seenAtStation = true
                            if (walk >= DepartureTiming.AT_STOP_METRES) notifyLeave(alert, departsIn, walk)
                            told = true
                            AlertPreferences.saveStage(this, AlertStage.HEADING)
                            updateStatus(alert, departs)
                        } else {
                            updateStatus(alert, getString(R.string.status_leave_in_scheduled,
                                ceilMinutes(leaveIn), alert.stopName, clock(alert.departsAt)))
                            if (leaveIn < NEAR_SECONDS) nextDelay = NEAR_POLL_MILLIS
                        }
                    }
                    // Look as the train goes: a moment later nobody can tell who is on it.
                    nextDelay = minOf(nextDelay, (alert.departsAt - System.currentTimeMillis()).coerceAtLeast(0) + 1_000)
                } else {
                    val exit = alert.exit ?: break
                    // No fix is the normal case underground; one at the station means it runs late.
                    val location = currentLocation(Priority.PRIORITY_HIGH_ACCURACY, FRESH_FIX_MILLIS)
                    val toStation = location?.let { metresBetween(it, alert.latitude, alert.longitude) }
                    if (DepartureTiming.leftWithout(toStation, seenAtStation, -departsIn)) {
                        notifyMissed(alert, null)
                        break
                    }
                    val waiting = toStation != null && toStation < DepartureTiming.AT_STATION_METRES
                    if (waiting) {
                        seenAtStation = true
                        // Still there long after, they are not waiting for this train any more.
                        if (-departsIn * 1000 > AlertPreferences.LATE_MILLIS) break
                        val extended = maxOf(arrivesAt, now + rideMillis)
                        if (extended != arrivesAt) {
                            arrivesAt = extended
                            AlertPreferences.updateArrivesAt(this, arrivesAt)
                        }
                    }
                    val left = (arrivesAt - now) / 1000f
                    val near = location != null && !waiting &&
                        metresBetween(location, exit.latitude, exit.longitude) <= GET_OFF_METRES
                    if (near || (!waiting && left <= GET_OFF_SECONDS)) {
                        notifyGetOff(alert, exit, left.coerceIn(0f, GET_OFF_SECONDS))
                        break
                    }
                    updateStatus(alert, if (waiting) getString(R.string.status_departs, alert.stopName, clock(alert.departsAt))
                        else getString(R.string.status_riding, exit.name, ceilMinutes(left)))
                    nextDelay = NEAR_POLL_MILLIS
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Timetable reminder failed", error)
            }
            delay(nextDelay)
        }
        end(token, alert.startedAt)
    }

    private fun directionOf(index: TransitIndex, alert: BusAlert): String? =
        index.patterns.firstOrNull { it.id == alert.patternId }?.directionId

    private fun clock(epochMillis: Long): String =
        Instant.ofEpochMilli(epochMillis).atZone(TrainIndex.ROME).format(CLOCK)

    /** Metres the rider has to walk to the stop from where they are now, or were when last known. */
    private suspend fun walkToStop(alert: BusAlert): Float? {
        val location = currentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, WALK_FIX_MILLIS,
            maxAccuracyMetres = MAX_WALK_ACCURACY_METRES)
            // Indoors there may be none: better told by the walk as planned than not told at all.
            ?: return if (walkFrom != null) walkMetres else alert.walkMetres.takeIf { it >= 0f }
        val previous = walkFrom
        if (previous != null && previous.distanceTo(location) < WALK_RECOMPUTE_METRES) return walkMetres
        val city = (application as MatoApplication).offlineCity
        walkMetres = city.shortWalkMetres(location.latitude, location.longitude, alert.latitude, alert.longitude)
            ?: metresBetween(location, alert.latitude, alert.longitude) * STREET_FACTOR
        walkFrom = location
        return walkMetres
    }

    private fun mayLocate() = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        .any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    @SuppressLint("MissingPermission")
    private suspend fun currentLocation(
        priority: Int,
        maxAgeMillis: Long,
        maxAccuracyMetres: Float = MAX_CHECK_ACCURACY_METRES
    ): Location? {
        if (!mayLocate()) return null
        return withTimeoutOrNull(12_000) {
            suspendCancellableCoroutine<Location?> { continuation ->
                val cancellation = CancellationTokenSource()
                continuation.invokeOnCancellation { cancellation.cancel() }
                val request = CurrentLocationRequest.Builder()
                    .setMaxUpdateAgeMillis(maxAgeMillis)
                    .setDurationMillis(10_000)
                    .setPriority(priority)
                    .build()
                locationClient.getCurrentLocation(request, cancellation.token)
                    .addOnSuccessListener { location ->
                        if (continuation.isActive) continuation.resume(location?.takeIf {
                            it.hasAccuracy() && it.latitude.isFinite() && it.longitude.isFinite() &&
                                it.accuracy <= maxAccuracyMetres &&
                                SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos in
                                    0..maxAgeMillis * 1_000_000L
                        })
                    }
                    .addOnFailureListener { if (continuation.isActive) continuation.resume(null) }
            }
        }
    }

    private fun metresBetween(location: Location, latitude: Double, longitude: Double): Float {
        val result = FloatArray(1)
        Location.distanceBetween(location.latitude, location.longitude, latitude, longitude, result)
        return result[0]
    }

    private fun hasPassed(vehicleId: String): Boolean {
        val since = passedVehicles[vehicleId] ?: return false
        if (SystemClock.elapsedRealtime() - since <= PASSED_MEMORY_MILLIS) return true
        passedVehicles.remove(vehicleId)
        return false
    }

    private fun busStatus(alert: BusAlert, etaSeconds: Float) =
        if (etaSeconds < 60f) getString(R.string.status_bus_due, alert.stopName)
        else getString(R.string.status_bus_in, alert.stopName, ceilMinutes(etaSeconds))

    /** Keeps the one live notification current, as navigation apps do, without buzzing for it. */
    private suspend fun updateStatus(alert: BusAlert, status: String) {
        if (status == lastStatus) return
        post(ONGOING_ID, ongoingNotification(alert, status))
        lastStatus = status
    }

    /** Shows [notification], unless the reminder it is from has been stopped. */
    private suspend fun post(id: Int, notification: Notification) {
        val context = currentCoroutineContext()
        synchronized(noticeLock) {
            context.ensureActive()
            getSystemService(NotificationManager::class.java).notify(id, notification)
        }
    }

    private fun plainNotification() = NotificationCompat.Builder(this, MONITOR_CHANNEL)
        .setSmallIcon(R.drawable.ic_bus_notification).setSilent(true).build()

    private fun ongoingNotification(alert: BusAlert, status: String) =
        NotificationCompat.Builder(this, MONITOR_CHANNEL)
            .setSmallIcon(R.drawable.ic_bus_notification)
            .setContentTitle(getString(
                if (alert.isRail) R.string.watching_scheduled else R.string.watching_bus, alert.route, alert.headsign))
            .setContentText(status)
            .setContentIntent(openAppIntent(alert))
            .addAction(R.drawable.ic_close, getString(R.string.alert_stop_action), stopIntent())
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()

    private fun stopIntent(): PendingIntent = PendingIntent.getService(
        this,
        0,
        Intent(this, BusAlertService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private suspend fun notifyLeave(alert: BusAlert, etaSeconds: Float, walkMetres: Float) {
        val notification = NotificationCompat.Builder(this, LEAVE_CHANNEL)
            .setSmallIcon(R.drawable.ic_bus_notification)
            .setContentTitle(getString(
                if (alert.isRail) R.string.leave_now_title_scheduled else R.string.leave_now_title, alert.route))
            .setContentText(ceilMinutes(DepartureTiming.walkSeconds(walkMetres)).let { walk ->
                if (alert.isScheduled) getString(R.string.leave_now_scheduled, alert.stopName, clock(alert.departsAt), walk)
                else getString(R.string.leave_now_detail, alert.stopName, ceilMinutes(etaSeconds), walk)
            })
            .setContentIntent(openAppIntent(alert))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            // Old news once the bus has come; don't leave it in the shade.
            .setTimeoutAfter((etaSeconds * 1000).toLong() + LEAVE_NOTICE_EXTRA_MILLIS)
            .build()
        post(LEAVE_ID, notification)
    }

    private suspend fun notifyGetOff(alert: BusAlert, exit: AlertPlace, etaSeconds: Float) {
        val notification = NotificationCompat.Builder(this, LEAVE_CHANNEL)
            .setSmallIcon(R.drawable.ic_bus_notification)
            .setContentTitle(getString(R.string.get_off_title, exit.name))
            .setContentText(getString(R.string.get_off_detail, ceilMinutes(etaSeconds)))
            .setContentIntent(openAppIntent(alert))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setTimeoutAfter(GET_OFF_NOTICE_MILLIS)
            .build()
        post(GET_OFF_ID, notification)
    }

    private suspend fun notifyMissed(alert: BusAlert, next: DepartureTiming.Arrival?) {
        val notification = NotificationCompat.Builder(this, LEAVE_CHANNEL)
            .setSmallIcon(R.drawable.ic_bus_notification)
            .setContentTitle(getString(
                if (alert.isRail) R.string.missed_title_scheduled else R.string.missed_title, alert.route))
            .setContentText(when {
                alert.isScheduled -> getString(R.string.missed_scheduled, alert.stopName, clock(alert.departsAt))
                next != null -> getString(R.string.missed_next, alert.stopName, ceilMinutes(next.etaSeconds))
                else -> getString(R.string.missed_none)
            })
            .setContentIntent(openAppIntent(alert))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        post(MISSED_ID, notification)
    }

    private fun openAppIntent(alert: BusAlert): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        PlaceShortcuts.reminderIntent(this, alert),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                MONITOR_CHANNEL,
                getString(R.string.monitor_channel),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        manager.createNotificationChannel(
            NotificationChannel(
                LEAVE_CHANNEL,
                getString(R.string.leave_channel),
                NotificationManager.IMPORTANCE_HIGH
            )
        )
    }

    override fun onDestroy() {
        synchronized(noticeLock) {
            activeToken++
            scope.cancel()
            letSleep()
            getSystemService(NotificationManager::class.java).cancel(ONGOING_ID)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "BusAlertService"
        private const val MONITOR_CHANNEL = "bus_monitor"
        // The id of the old approach channel, so riders keep the sound they set for it.
        private const val LEAVE_CHANNEL = "bus_approach"
        private const val ONGOING_ID = 210
        private const val LEAVE_ID = 211
        private const val MISSED_ID = 213
        private const val GET_OFF_ID = 214
        // Time to get to the doors: about a stop ahead.
        private const val GET_OFF_SECONDS = 90f
        private const val GET_OFF_METRES = 350f
        private const val GET_OFF_NOTICE_MILLIS = 5 * 60_000L
        // Further from the bus than its position can be out of date by: no longer on it.
        private const val OFF_BUS_METRES = 800f
        private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
        private const val POLL_MILLIS = 30_000L
        // Within this of setting off, or of the bus coming, look more often.
        private const val NEAR_POLL_MILLIS = 15_000L
        private const val NEAR_SECONDS = 180f
        // Half a quick poll: going off a little early beats going off a little late.
        private const val FIRE_EARLY_SECONDS = 10f
        // Only a bus this close to the stop that then has it behind it counts as having come.
        private const val PASS_WINDOW_SECONDS = 300f
        private const val LOST_POLLS_BEFORE_SWITCH = 3
        private const val PASSED_MEMORY_MILLIS = 20 * 60_000L
        private const val LEAVE_NOTICE_EXTRA_MILLIS = 2 * 60_000L
        private const val WALK_FIX_MILLIS = 60_000L
        private const val FRESH_FIX_MILLIS = 15_000L
        private const val WALK_RECOMPUTE_METRES = 25f
        private const val MAX_WALK_ACCURACY_METRES = 300f
        private const val MAX_CHECK_ACCURACY_METRES = 150f
        private const val STREET_FACTOR = 1.3f

        /** How long a reminder may hold a partial wake lock: what is left of its window, capped at 2 hours. */
        internal fun awakeMillis(alert: BusAlert, now: Long): Long =
            (alert.expiresAt - now).coerceIn(1L, AlertPreferences.MAX_AGE_MILLIS)

        /**
         * Seconds until [entry] reaches [stopId], or null when the stop is not ahead of it, or when it goes
         * no further than there or not to [exitStopId], where the rider wants to get off.
         */
        internal fun etaAt(entry: TrackedVehicle, stopId: String, exitStopId: String? = null): Float? {
            val stops = entry.pattern.stops
            val index = ((entry.progress + 1).coerceAtLeast(0) until stops.size).firstOrNull { stops[it].id == stopId }
                ?: return null
            if (exitStopId != null && (index + 1 until stops.size).none { stops[it].id == exitStopId }) return null
            return entry.arrivalSeconds[index].coerceAtLeast(0f)
        }

        const val ACTION_STOP = "it.mato.livebus.STOP_ALERT"
    }
}
