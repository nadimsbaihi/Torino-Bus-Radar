package it.mato.livebus

import android.content.SharedPreferences
import android.content.Context

/** A reminder to leave for one ride: a bus line's stop, or a metro, train or bus out of the timetable. */
data class BusAlert(
    val route: String,
    val routeId: String,
    val patternId: String,
    val headsign: String,
    // The bus the journey planned with; another one of the line is chosen when it cannot be caught.
    val vehicleId: String? = null,
    val stopId: String,
    val stopName: String,
    val latitude: Double,
    val longitude: Double,
    // How early the rider wants to be at the stop before the bus.
    val spareMinutes: Int = AlertPreferences.DEFAULT_SPARE,
    // Replans keep this, so the whole reminder, not each bus, is what ages out.
    val startedAt: Long = System.currentTimeMillis(),
    // Where the journey goes, to open it again from the reminder.
    val destination: AlertPlace? = null,
    // Where the rider gets off this ride, to be told in time.
    val exitStopId: String? = null,
    val exit: AlertPlace? = null,
    // The timetable's times when it goes by them, in epoch milliseconds; 0 for a live bus.
    val departsAt: Long = 0,
    val arrivesAt: Long = 0,
    // The walk as planned, to go by while the phone gives no position; negative when unknown.
    val walkMetres: Float = -1f
) {
    val isScheduled get() = departsAt > 0
    /** A metro or train, which names itself; a bus is told by its line. */
    val isRail get() = routeId.isEmpty()
    /** When the reminder has outlived its use, whatever became of it. */
    val expiresAt get() = if (isScheduled) arrivesAt + AlertPreferences.LATE_MILLIS else startedAt + AlertPreferences.MAX_AGE_MILLIS
}

/** How far a reminder has come, kept so that a service Android stops and starts again goes on from there. */
enum class AlertStage { WAITING, HEADING, RIDING }

data class AlertPlace(val name: String, val latitude: Double, val longitude: Double)

object AlertPreferences {
    private const val STORE = "bus_alert"
    // Apart from STORE, which is wiped whenever an alert ends; this is the rider's standing choice.
    private const val SETTINGS = "bus_alert_settings"
    const val DEFAULT_SPARE = 1
    val SPARE_MINUTES = listOf(DEFAULT_SPARE, 5, 10)
    // No bus journey in Turin takes this long; an alert still around is one that was never ended.
    const val MAX_AGE_MILLIS = 2 * 60 * 60_000L

    // How much later than its timetable a train may still bring the rider in.
    const val LATE_MILLIS = 30 * 60_000L

    /** Minutes the rider wants to be at the stop before the bus; the last choice is kept. */
    fun spareMinutes(context: Context): Int {
        val stored = context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
            .getInt("spareMinutes", DEFAULT_SPARE)
        return stored.takeIf { it in SPARE_MINUTES } ?: DEFAULT_SPARE
    }

    fun setSpareMinutes(context: Context, minutes: Int) {
        if (minutes !in SPARE_MINUTES) return
        context.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE).edit().putInt("spareMinutes", minutes).apply()
    }

    fun save(context: Context, alert: BusAlert) {
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
            .clear()
            .putBoolean("enabled", true)
            .putString("route", alert.route)
            .putString("routeId", alert.routeId)
            .putString("patternId", alert.patternId)
            .putString("headsign", alert.headsign)
            .putString("vehicleId", alert.vehicleId)
            .putString("stopId", alert.stopId)
            .putString("stopName", alert.stopName)
            .putLong("latitude", alert.latitude.toBits())
            .putLong("longitude", alert.longitude.toBits())
            .putInt("spareMinutes", alert.spareMinutes)
            .putLong("startedAt", alert.startedAt)
            .putString("exitStopId", alert.exitStopId)
            .putLong("departsAt", alert.departsAt)
            .putLong("arrivesAt", alert.arrivesAt)
            .putFloat("walkMetres", alert.walkMetres)
            .putPlace("destination", alert.destination)
            .putPlace("exit", alert.exit)
            .apply()
    }

    private fun SharedPreferences.Editor.putPlace(key: String, place: AlertPlace?) = apply {
        if (place == null) return@apply
        putString("${key}Name", place.name)
        putLong("${key}Latitude", place.latitude.toBits())
        putLong("${key}Longitude", place.longitude.toBits())
    }

    private fun SharedPreferences.place(key: String): AlertPlace? {
        val name = getString("${key}Name", null) ?: return null
        return AlertPlace(name, Double.fromBits(getLong("${key}Latitude", 0)), Double.fromBits(getLong("${key}Longitude", 0)))
    }

    fun load(context: Context): BusAlert? {
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", false)) return null
        // A restarted service must not bring back yesterday's alert; one saved before this was
        // recorded has no start time and is stale too.
        val startedAt = prefs.getLong("startedAt", 0)
        val alert = read(prefs, startedAt) ?: run {
            clear(context)
            return null
        }
        if (System.currentTimeMillis() !in startedAt..alert.expiresAt) {
            clear(context)
            return null
        }
        return alert
    }

    private fun read(prefs: SharedPreferences, startedAt: Long): BusAlert? {
        return BusAlert(
            route = prefs.getString("route", null) ?: return null,
            routeId = prefs.getString("routeId", null) ?: return null,
            patternId = prefs.getString("patternId", null) ?: return null,
            headsign = prefs.getString("headsign", null) ?: return null,
            vehicleId = prefs.getString("vehicleId", null),
            stopId = prefs.getString("stopId", null) ?: return null,
            stopName = prefs.getString("stopName", null) ?: return null,
            latitude = Double.fromBits(prefs.getLong("latitude", 0)),
            longitude = Double.fromBits(prefs.getLong("longitude", 0)),
            spareMinutes = prefs.getInt("spareMinutes", DEFAULT_SPARE).takeIf { it in SPARE_MINUTES }
                ?: DEFAULT_SPARE,
            startedAt = startedAt,
            destination = prefs.place("destination"),
            exitStopId = prefs.getString("exitStopId", null),
            exit = prefs.place("exit"),
            departsAt = prefs.getLong("departsAt", 0),
            arrivesAt = prefs.getLong("arrivesAt", 0),
            walkMetres = prefs.getFloat("walkMetres", -1f)
        )
    }

    /** Remembers that the reminder reached [stage], with the bus it is about; a new reminder starts over. */
    fun saveStage(context: Context, stage: AlertStage, vehicleId: String? = null) {
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", false)) return
        prefs.edit().putString("stage", stage.name).putString("stageVehicleId", vehicleId).apply()
    }

    fun loadStage(context: Context): Pair<AlertStage, String?> {
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        val stage = AlertStage.entries.firstOrNull { it.name == prefs.getString("stage", null) } ?: AlertStage.WAITING
        return stage to prefs.getString("stageVehicleId", null)
    }

    /** Saves a delayed timetable arrival so expiry and service restarts honor it. */
    fun updateArrivesAt(context: Context, arrivesAt: Long) {
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", false)) return
        prefs.edit().putLong("arrivesAt", arrivesAt).apply()
    }

    /** Clears the stored alert only if it is still the one started at [startedAt]. */
    fun clearIfSame(context: Context, startedAt: Long) {
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        if (prefs.getLong("startedAt", -1L) == startedAt) prefs.edit().clear().apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
