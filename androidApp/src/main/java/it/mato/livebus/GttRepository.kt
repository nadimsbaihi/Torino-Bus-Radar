package it.mato.livebus

import java.util.concurrent.atomic.AtomicInteger
import java.util.Locale
import com.google.transit.realtime.GtfsRealtime
import android.util.Log
import android.os.SystemClock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.Duration

data class LiveVehicle(
    val id: String,
    val routeId: String,
    val tripId: String?,
    val latitude: Double,
    val longitude: Double,
    val bearing: Float?,
    val timestampSeconds: Long,
    /** The fleet number painted on the bus, when the feed gives one. */
    val label: String? = null,
    /**
     * For a bus whose position comes without a trip, the trips GTT's trip updates name for it,
     * soonest first: the one it is on, or the next one when it is about to finish. A shortlist
     * for working out its direction, never its trip.
     */
    val tripHints: List<String> = emptyList(),
    /**
     * Set for a bus the trip updates follow but the position feed leaves out: the stop number its
     * trip is heading for. Its position is then only an estimate along the route (see
     * [TransitIndex.inService]), never a fix.
     */
    val nextStopSequence: Int? = null,
    /** The way the bus goes, as the MATO live feed says: the timetable's direction ("0" or "1"). */
    val directionId: String? = null,
    /** The number on the sign of the stop the bus heads for, as the MATO live feed says. */
    val nextStopCode: String? = null
) {
    val estimated: Boolean get() = nextStopSequence != null

    val ageSeconds: Long get() = ageSecondsAt(System.currentTimeMillis() / 1000)

    /** Age against a fixed clock reading, so one planning run sees one consistent "now". */
    fun ageSecondsAt(nowSeconds: Long): Long = (nowSeconds - timestampSeconds).coerceAtLeast(0)
}

/** What GTT's alerts say about its lines now; only short-lived ones, such as a closure or a detour, count. */
object LineAlerts {
    // GTT's metro in its feeds; the live positions never carry it, but the alerts do.
    const val METRO = "METROU"
    // A bulletin that stands for months ("lift status", posted for ten years) is not news.
    private const val MAX_SPAN_SECONDS = 60L * 24 * 3600

    /** The headline of every current notice, by the route it is about; one about no route in particular is left out. */
    fun from(feed: GtfsRealtime.FeedMessage, nowSeconds: Long,
        language: String = Locale.getDefault().language): Map<String, List<String>> {
        val byRoute = LinkedHashMap<String, MutableSet<String>>()
        for (entity in feed.entityList) {
            val alert = entity.alert.takeIf { entity.hasAlert() } ?: continue
            val periods = alert.activePeriodList
            // Judged by the period it is in: a notice may have a short one now and others before or after.
            val news = periods.any { period ->
                period.hasStart() && period.hasEnd() && nowSeconds in period.start until period.end &&
                    period.end - period.start <= MAX_SPAN_SECONDS
            }
            if (!news) continue
            val texts = alert.headerText.translationList.filter { it.text.isNotBlank() }
            val header = (texts.firstOrNull { it.language.substringBefore('-').equals(language, ignoreCase = true) }
                ?: texts.firstOrNull())?.text?.trim() ?: continue
            alert.informedEntityList.map { it.routeId.ifEmpty { it.trip.routeId }.removePrefix("gtt:") }.filter(String::isNotEmpty).forEach { route ->
                byRoute.getOrPut(route, ::LinkedHashSet).add(header)
            }
        }
        return byRoute.mapValues { it.value.toList() }
    }
}

class GttRepository {
    private val refreshLock = Mutex()
    /** What a fetch brought, and when; replaced as one, as it is read from the screen and the reminder alike. */
    private class Fetched<T>(val value: T, val atMillis: Long)
    @Volatile private var cachedVehicles: Fetched<List<LiveVehicle>>? = null
    @Volatile private var cachedAlerts: Fetched<Map<String, List<String>>>? = null
    // Counts the changes of source: what an old one still sends must not be kept as the new one's.
    private val source = AtomicInteger()
    // GTT's server can think for half a minute before sending its first byte, so waiting less gives no buses at all.
    private val client = OkHttpClient.Builder()
        .connectTimeout(Duration.ofSeconds(5))
        .readTimeout(Duration.ofSeconds(45))
        .callTimeout(Duration.ofSeconds(50))
        .apply {
            // Unit tests never reach GTT: a live answer arriving mid-test would change the screen under them.
            if (System.getProperty(OFFLINE_PROPERTY) == "true") addInterceptor { throw IOException("Offline for tests") }
        }
        .build()

    suspend fun vehicles(forceRefresh: Boolean = false): List<LiveVehicle> = refreshLock.withLock {
        cachedVehicles?.takeIf { !forceRefresh && SystemClock.elapsedRealtime() - it.atMillis < 15_000 }
            ?.let { return@withLock freshVehicles(it.value) }
        val asked = source.get()
        val vehicles = withContext(Dispatchers.IO) { fetchVehicles(asked) }
        if (asked == source.get()) cachedVehicles = Fetched(vehicles, SystemClock.elapsedRealtime())
        freshVehicles(vehicles)
    }

    /** Forgets what was fetched, so the next call asks the feeds afresh (after the rider changes source). */
    fun reset() {
        source.incrementAndGet()
        matoLive.close()
        cachedVehicles = null
        cachedAlerts = null
    }

    /** The buses last fetched, still young enough to show, and when they came; null before any fetch. */
    fun lastFetch(): Pair<List<LiveVehicle>, Long>? =
        cachedVehicles?.let { freshVehicles(it.value) to it.atMillis }?.takeIf { it.first.isNotEmpty() }

    private fun freshVehicles(vehicles: List<LiveVehicle>): List<LiveVehicle> {
        val now = System.currentTimeMillis() / 1000
        return vehicles.filter { now - it.timestampSeconds in -30..MAX_POSITION_AGE_SECONDS }
    }

    private val alertsLock = Mutex()

    /** GTT's current notices by route, refreshed every few minutes. */
    suspend fun lineAlerts(): Map<String, List<String>> = alertsLock.withLock {
        cachedAlerts?.takeIf { SystemClock.elapsedRealtime() - it.atMillis < 300_000 }
            ?.let { return@withLock it.value }
        val asked = source.get()
        val alerts = withContext(Dispatchers.IO) {
            fetch(DataSource.url(DataSource.Feed.ALERTS)).use { response ->
                check(response.isSuccessful) { "GTT alerts returned ${response.code}" }
                LineAlerts.from(GtfsRealtime.FeedMessage.parseFrom(requireNotNull(response.body).byteStream()),
                    System.currentTimeMillis() / 1000)
            }
        }
        if (asked == source.get()) cachedAlerts = Fetched(alerts, SystemClock.elapsedRealtime())
        alerts
    }

    private suspend fun fetchVehicles(asked: Int): List<LiveVehicle> = coroutineScope {
        // Positions often come without their trip (most buses, some evenings); the trip updates
        // still name the trips each vehicle is on or about to start, and follow buses the position
        // feed leaves out altogether (two thirds of them on a bad day).
        val updatesTask = async { fetchTripUpdates() }
        val vehicles = if (DataSource.matoLive()) {
            // Both feeds at once: the MATO website's buses first (they move every few seconds), then
            // any GTT's position feed has that the website does not. Either one alone still gives a map.
            val gttTask = async {
                try { Result.success(fetchPositions()) } catch (cancelled: CancellationException) { throw cancelled } catch (error: Exception) {
                    Log.w(TAG, "GTT vehicle positions unavailable; MATO live only", error)
                    Result.failure(error)
                }
            }
            val mato = matoLiveVehicles(asked)
            val gtt = gttTask.await()
            // Neither: GTT's own failure is the one to report. It took long enough not to be asked twice.
            if (mato == null) gtt.getOrThrow() else gtt.getOrNull()?.let { mergePositions(mato, it) } ?: mato
        } else fetchPositions()
        val updates = updatesTask.await() ?: return@coroutineScope vehicles
        val hints = tripHints(updates)
        val positioned = vehicles.map { vehicle ->
            if (vehicle.tripId != null) vehicle
            else hints[vehicle.id]?.let { vehicle.copy(tripHints = it) } ?: vehicle
        }
        val unplaced = unplaced(updates, positioned.mapTo(HashSet()) { it.id }, System.currentTimeMillis() / 1000)
        Log.i(TAG, "${unplaced.size} more buses known only from trip updates")
        positioned + unplaced
    }

    private suspend fun fetchPositions(): List<LiveVehicle> {
        Log.d(TAG, "Requesting GTT vehicle positions")
        val response = fetch(DataSource.url(DataSource.Feed.POSITIONS))
        return response.use {
            check(response.isSuccessful) { "GTT feed returned ${response.code}" }
            decodeVehicles(GtfsRealtime.FeedMessage.parseFrom(requireNotNull(response.body).byteStream()))
        }
    }

    private val matoLive by lazy { MatoLiveFeed(client) }

    /** The buses the MATO website shows, or null when that feed gives none so GTT's stand in. */
    private suspend fun matoLiveVehicles(asked: Int): List<LiveVehicle>? {
        if (asked != source.get() || !DataSource.matoLive()) return null
        // A feed just opened has the whole fleet within a few seconds, not at once.
        if (matoLive.connect()) {
            repeat(12) {
                if (asked != source.get() || !DataSource.matoLive()) return null
                if (matoLive.vehicles().isEmpty()) delay(500) else return@repeat
            }
        }
        if (asked != source.get() || !DataSource.matoLive()) return null
        return matoLive.vehicles().takeIf { it.isNotEmpty() }.also {
            if (it == null) Log.w(TAG, "MATO live feed gave no buses; using GTT's")
        }
    }

    /** GTT's trip updates, or null if that feed fails: the positions stand on their own. */
    private suspend fun fetchTripUpdates(): GtfsRealtime.FeedMessage? = try {
        fetch(DataSource.url(DataSource.Feed.TRIP_UPDATES)).use { response ->
            check(response.isSuccessful) { "GTT trip updates returned ${response.code}" }
            GtfsRealtime.FeedMessage.parseFrom(requireNotNull(response.body).byteStream())
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "GTT trip updates unavailable", error)
        null
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun fetch(url: String): Response {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Torino-Bus-Radar-Android/0.1")
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response) { response.close() }
                }
            })
        }
    }

    private fun decodeVehicles(feed: GtfsRealtime.FeedMessage): List<LiveVehicle> {
        val vehicles = feed.entityList.mapNotNull { entity ->
            if (!entity.hasVehicle() || !entity.vehicle.hasPosition()) return@mapNotNull null
            val update = entity.vehicle
            // A vehicle with no GPS fix reports 0, 0: open sea off Africa, not a bus.
            if (update.position.latitude == 0f && update.position.longitude == 0f) return@mapNotNull null
            LiveVehicle(
                id = update.vehicle.id.takeIf(String::isNotBlank) ?: entity.id,
                routeId = update.trip.routeId.removePrefix("gtt:"),
                tripId = update.trip.tripId.takeIf(String::isNotBlank),
                latitude = update.position.latitude.toDouble(),
                longitude = update.position.longitude.toDouble(),
                bearing = update.position.bearing.takeIf { update.position.hasBearing() },
                timestampSeconds = if (update.hasTimestamp()) update.timestamp else feed.header.timestamp,
                label = update.vehicle.label.takeIf(String::isNotBlank)
            )
        }
        Log.i(TAG, "Decoded ${vehicles.size} live GTT vehicles")
        return vehicles
    }

    companion object {
        private const val TAG = "GttRepository"
        internal const val OFFLINE_PROPERTY = "torinobusradar.offline"

        /**
         * One for the whole app, so the map rebuilt by a theme change and the alert service reuse the
         * buses already fetched instead of waiting on GTT's slow server again.
         */
        val shared by lazy { GttRepository() }

        /**
         * The MATO website's buses, with each trip GTT names that the website left out, plus GTT's
         * buses the website does not have. A bus both know is placed where the website saw it last,
         * unless GTT saw it more recently.
         */
        internal fun mergePositions(mato: List<LiveVehicle>, gtt: List<LiveVehicle>): List<LiveVehicle> {
            val gttById = gtt.associateBy { it.id }
            val merged = mato.map { live ->
                val other = gttById[live.id] ?: return@map live
                val newer = if (other.timestampSeconds > live.timestampSeconds) other else live
                val tripId = newer.tripId ?: live.tripId ?: other.tripId
                // The website's direction and next stop go with its trip; with another one they would mislead.
                val websiteTrip = (live.tripId != null && live.tripId == tripId) ||
                    (newer === live && other.tripId == null && other.routeId == live.routeId)
                newer.copy(
                    tripId = tripId,
                    bearing = newer.bearing ?: live.bearing ?: other.bearing,
                    label = other.label ?: live.label,
                    directionId = live.directionId.takeIf { websiteTrip },
                    nextStopCode = live.nextStopCode.takeIf { websiteTrip }
                )
            }
            val known = mato.mapTo(HashSet()) { it.id }
            Log.i(TAG, "${mato.size} buses from MATO live, ${gtt.count { it.id !in known }} more from GTT")
            return merged + gtt.filter { it.id !in known }
        }

        /** Orders GTFS trip startDate + startTime (supporting hours >= 24); missing values sort last. */
        internal fun tripStartOrder(trip: GtfsRealtime.TripDescriptor): Long {
            val date = trip.startDate.trim()
            val time = trip.startTime.trim()
            if (date.length != 8 || time.isEmpty()) return Long.MAX_VALUE
            val day = try {
                java.time.LocalDate.parse(date, java.time.format.DateTimeFormatter.BASIC_ISO_DATE).toEpochDay()
            } catch (_: Exception) {
                return Long.MAX_VALUE
            }
            val parts = time.split(':')
            if (parts.size != 3) return Long.MAX_VALUE
            val hours = parts[0].toLongOrNull() ?: return Long.MAX_VALUE
            val minutes = parts[1].toLongOrNull() ?: return Long.MAX_VALUE
            val seconds = parts[2].toLongOrNull() ?: return Long.MAX_VALUE
            return day * 86_400L + hours * 3_600L + minutes * 60L + seconds
        }

        /** Each vehicle's trips in the trip updates, by when they start ("20261015" "09:56:00"). */
        internal fun tripHints(feed: GtfsRealtime.FeedMessage): Map<String, List<String>> =
            feed.entityList.asSequence()
                .filter { it.hasTripUpdate() && it.tripUpdate.vehicle.id.isNotBlank() }
                .map { it.tripUpdate }
                .filter { it.trip.tripId.isNotBlank() }
                .groupBy { it.vehicle.id }
                .mapValues { (_, updates) ->
                    updates.sortedBy { tripStartOrder(it.trip) }
                        .map { it.trip.tripId }.distinct()
                }

        /**
         * The buses the trip updates follow that have no position among [positioned]: each on the
         * trip it is running now (its earliest), with the next stop that trip lists. A bus that has
         * not left its first stop is left out (it may still be finishing another run, or in the
         * depot), as is one whose update is too old to place.
         */
        internal fun unplaced(
            feed: GtfsRealtime.FeedMessage,
            positioned: Set<String>,
            nowSeconds: Long
        ): List<LiveVehicle> = feed.entityList.asSequence()
            .filter { it.hasTripUpdate() && it.tripUpdate.vehicle.id.isNotBlank() }
            .map { it.tripUpdate }
            .mapNotNull { update ->
                if (update.vehicle.id in positioned || update.trip.tripId.isBlank() ||
                    update.stopTimeUpdateCount == 0) return@mapNotNull null
                val next = update.stopTimeUpdateList.minOf { it.stopSequence }
                val timestamp = if (update.hasTimestamp()) update.timestamp else feed.header.timestamp
                if (next <= 1 || nowSeconds - timestamp > MAX_POSITION_AGE_SECONDS) return@mapNotNull null
                Triple(update, next, timestamp)
            }
            .groupBy { (update, _, _) -> update.vehicle.id }
            .map { (id, updates) ->
                val (current, next, timestamp) = updates.minBy { (update, _, _) -> tripStartOrder(update.trip) }
                LiveVehicle(id, current.trip.routeId.removePrefix("gtt:"), current.trip.tripId, 0.0, 0.0, null,
                    timestamp, label = current.vehicle.label.takeIf(String::isNotBlank), nextStopSequence = next)
            }

        /** Older than this, a bus position says more about where it was than where it is. */
        const val MAX_POSITION_AGE_SECONDS = 300L

    }
}
