package it.mato.livebus

import it.mato.livebus.databinding.DialogIncomingBusesBinding
import it.mato.livebus.databinding.ItemIncomingBusBinding
import androidx.core.view.doOnLayout
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.view.View
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Polyline
import java.util.UUID
import kotlin.math.floor
import kotlin.math.roundToInt

private const val STOP_ZOOM = 17.5
// How much longer than the straight line a walk is, when the streets cannot be measured.
private const val STREET_FACTOR = 1.3f

/** Takes the map to [stop] and lists its next buses there. */
internal fun MainActivity.openStop(stop: TransitStop) {
    binding.destinationInput.dismissDropDown()
    if (binding.journeyCard.visibility == View.VISIBLE) closeJourney()
    if (binding.map.zoomLevelDouble < STOP_ZOOM) binding.map.controller.setZoom(STOP_ZOOM)
    glideTo(GeoPoint(stop.latitude, stop.longitude))
    showStopArrivals(stop, 4)
}

/** Opens the stop a search result stands for; false when the timetable does not know it: a place to go then. */
internal suspend fun MainActivity.openAsStop(place: OfflinePlace): Boolean {
    val stop = withContext(Dispatchers.Default) { stopDirectory.find(place) } ?: return false
    binding.destinationInput.setText("", false)
    hideKeyboard()
    openStop(stop)
    return true
}

/** How a stop is named where only one line fits: "Campo 47 (3204)". */
internal fun stopTitle(stop: TransitStop) = TransitIndex.cleanStopName(stop.name) +
    if (stop.code.isBlank()) "" else " (${stop.code})"

/** Plans a journey to [stop], from its bubble. */
internal fun MainActivity.goToStop(stop: TransitStop) {
    stopWindow?.close()
    val name = stopTitle(stop)
    planTo(OfflinePlace(name, name, stop.latitude, stop.longitude, "place", true))
}

/** Keeps [stop] among the saved places, to go to, or takes it out. */
internal fun MainActivity.toggleFavouriteStop(stop: TransitStop) {
    val saved = savedPlaces.byStop(stop.id)
    if (saved != null) {
        removeSavedPlace(saved)
    } else {
        val name = stopTitle(stop)
        val lines = stopDirectory.linesAt(stop.id)
        val place = SavedPlace(UUID.randomUUID().toString(), name,
            linesText(lines), stop.latitude, stop.longitude, stop.id)
        // The number makes the name unique; one the rider gave to something else is left alone.
        if (savedPlaces.save(place) == null) snackbar(getString(R.string.place_saved, name), Snackbar.LENGTH_SHORT).show()
        else snackbar(R.string.place_name_taken, Snackbar.LENGTH_LONG).show()
    }
    stopWindow?.setSaved(savedPlaces.byStop(stop.id) != null)
}

/** "Line 7", "Lines 4, 15". */
internal fun MainActivity.linesText(lines: List<String>): String =
    resources.getQuantityString(R.plurals.stop_lines, lines.size, lines.joinToString(", "))

/** The buses about to reach the rider, as a list that follows the live feed while it is open. */
internal fun MainActivity.showIncomingBuses() {
    val view = DialogIncomingBusesBinding.inflate(layoutInflater)
    val rows = object : ArrayAdapter<IncomingBus>(this, 0) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.let(ItemIncomingBusBinding::bind)
                ?: ItemIncomingBusBinding.inflate(layoutInflater, parent, false)
            val bus = getItem(position) ?: return row.root
            val headsign = TransitIndex.readableCase(bus.headsign)
            val minutes = ceilMinutes(bus.etaSeconds)
            row.incomingLine.text = bus.route
            row.incomingHeadsign.text = headsign
            row.incomingEta.text = getString(R.string.stop_arrival_eta, minutes)
            row.incomingStop.text = getString(R.string.incoming_bus_stop, TransitIndex.cleanStopName(bus.stop.name),
                ceilMinutes(DepartureTiming.walkSeconds(bus.metres)))
            row.incomingNext.text = bus.nextEtaSeconds?.let { getString(R.string.incoming_bus_next, ceilMinutes(it)) }.orEmpty()
            row.incomingNext.visibility = if (bus.nextEtaSeconds == null) View.GONE else View.VISIBLE
            row.root.contentDescription = listOf(getString(R.string.stop_arrival_row, bus.route, headsign, minutes),
                row.incomingStop.text, row.incomingNext.text).filter { it.isNotEmpty() }.joinToString(". ")
            return row.root
        }
    }
    view.incomingList.adapter = rows
    // Around the rider when their place is known, otherwise around the middle of the map, which has to be said.
    val located = originLocation != null || customStart != null
    val from = if (located) startPoint else GeoPoint(binding.map.mapCenter.latitude, binding.map.mapCenter.longitude)
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(if (located) R.string.incoming_buses else R.string.incoming_mid_map)
        .setView(view.root)
        .setNegativeButton(R.string.close, null)
        .setOnDismissListener {
            incomingJob?.cancel()
            refreshIncomingBuses = null
        }
        .show()
    view.incomingList.setOnItemClickListener { _, _, position, _ ->
        val bus = rows.getItem(position) ?: return@setOnItemClickListener
        dialog.dismiss()
        showBus(bus.vehicleId)
    }
    var reachable: List<Pair<TransitStop, Float>>? = null
    refreshIncomingBuses = {
        incomingJob?.cancel()
        incomingJob = lifecycleScope.launch {
            val hidden = BusFilter.hidden(this@showIncomingBuses)
            val vehicles = liveVehicles.filter { normalizeRoute(it.routeId) !in hidden }
            // The walks stay the same while the list is open: only the buses move.
            val stops = reachable ?: stopsInWalkingDistance(from).also { reachable = it }
            val coming = withContext(Dispatchers.Default) {
                IncomingBuses.near(transitIndex.trackVehicles(vehicles), stops,
                    AlertPreferences.spareMinutes(this@showIncomingBuses))
            }
            view.incomingProgress.visibility = View.GONE
            view.incomingEmpty.visibility = if (coming.isEmpty()) View.VISIBLE else View.GONE
            rows.setNotifyOnChange(false)
            rows.clear()
            rows.addAll(coming)
            rows.notifyDataSetChanged()
        }
    }
    refreshIncomingBuses?.invoke()
}

/** The stops close enough to walk to from [from], with the walk along the streets to each. */
private suspend fun MainActivity.stopsInWalkingDistance(from: GeoPoint): List<Pair<TransitStop, Float>> =
    withContext(Dispatchers.Default) {
        val walks = try {
            offlineCity.walkingDistancesFrom(from.latitude, from.longitude, IncomingBuses.REACH_METRES)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.w(MainActivity.TAG, "Walks to the stops could not be measured", error)
            null
        }
        // No walk is shorter than the straight line, so these are all there can be. One the streets do not
        // reach in ten minutes, across the river or the railway, is dropped.
        stopDirectory.within(from.latitude, from.longitude, IncomingBuses.REACH_METRES).mapNotNull { (stop, straight) ->
            val metres = if (walks == null) straight * STREET_FACTOR else walks.metresTo(stop.latitude, stop.longitude)
            metres?.takeIf { it <= IncomingBuses.REACH_METRES }?.let { stop to it }
        }
    }

/** Takes the map to a bus and opens it there, as a tap on it would. */
internal fun MainActivity.showBus(vehicleId: String) {
    if (binding.journeyCard.visibility == View.VISIBLE || journeyChoice != null || trainJourneyChoice != null) closeJourney()
    // With one line or one course on show, the bus may not be on the map.
    if (shownLine != null) clearShownLine() else if (highlightedVehicleId != null) clearHighlightedCourse()
    renderVehicles()
    val marker = binding.map.overlays.filterIsInstance<BusMarker>()
        .firstOrNull { (it.relatedObject as? LiveVehicle)?.id == vehicleId } ?: return
    openBus(marker, marker.relatedObject as LiveVehicle)
}

/** Shows only the buses of [line] and the road they follow, until the pill that says so is dismissed. */
internal fun MainActivity.showOnlyLine(line: String, frame: Boolean) {
    if (binding.journeyCard.visibility == View.VISIBLE || journeyChoice != null || trainJourneyChoice != null) closeJourney()
    clearAskedSpot()
    stopWindow?.close()
    highlightedVehicleId = null
    selectedRoute = line
    selectedPattern = null
    lineOverlays = emptyList()
    renderVehicles()
    lineJob?.cancel()
    lineJob = lifecycleScope.launch {
        val paths = withContext(Dispatchers.Default) {
            // The longest run each way stands for the line; its short workings lie along it.
            transitIndex.patternsForRoute(line).groupBy { it.directionId }.values
                .map { runs -> runs.maxBy { it.stops.size } }
                .map { transitIndex.pathBetween(it, 0, it.stops.lastIndex) }
                .filter { it.size >= 2 }
        }
        if (selectedRoute != line || journeyChoice != null) return@launch
        lineOverlays = paths.flatMap { path ->
            listOf(getColor(R.color.map_casing) to 6f, getColor(R.color.course_magenta) to 3.5f).map { (colour, width) ->
                mapLine().apply {
                    setPoints(path)
                    outlinePaint.color = colour
                    outlinePaint.strokeWidth = width * resources.displayMetrics.density
                }
            }
        }
        renderVehicles()
        // A line shared from another app may open the screen, which has no size to fit the line into yet.
        if (frame && paths.isNotEmpty()) binding.topControls.doOnLayout {
            if (shownLine != line) return@doOnLayout
            binding.map.controller.stopAnimation(false)
            val box = BoundingBox.fromGeoPoints(paths.flatten())
            val margin = (32 * resources.displayMetrics.density).roundToInt()
            val zoom = MapView.getTileSystem().getBoundingBoxZoom(box,
                (freeMap().first - 2 * margin).coerceAtLeast(1), (freeMap().second - 2 * margin).coerceAtLeast(1))
            binding.map.controller.setZoom(floor(zoom.coerceIn(binding.map.minZoomLevel, 17.0)))
            binding.map.controller.setCenter(box.centerWithDateLine)
        }
    }
}

internal fun MainActivity.clearShownLine() {
    lineJob?.cancel()
    lineOverlays = emptyList()
    selectedRoute = null
    markerBubble.close()
    clearHighlightedCourse()
}

/** The one line on show, when the rider asked for one rather than for a journey. */
internal val MainActivity.shownLine: String?
    get() = selectedRoute.takeIf {
        journeyChoice == null && trainJourneyChoice == null && binding.journeyCard.visibility != View.VISIBLE
    }

/** Says over the map that some buses are left out, so an emptier map is never a mystery, and undoes it. */
internal fun MainActivity.updateMapFilterPill() {
    val pill = binding.mapFilterPill
    val line = shownLine
    val hidden = if (line == null) BusFilter.hidden(this).size else 0
    if (binding.journeyCard.visibility == View.VISIBLE || (line == null && hidden == 0)) {
        pill.visibility = View.GONE
        return
    }
    pill.text = if (line != null) getString(R.string.only_line, line)
        else resources.getQuantityString(R.plurals.bus_filter_hidden, hidden, hidden)
    pill.visibility = View.VISIBLE
}

internal fun MainActivity.setupMapFilterPill() {
    binding.mapFilterPill.setOnClickListener {
        shownLine?.let { line -> showOnlyLine(line, frame = true) } ?: chooseBusLines()
    }
    binding.mapFilterPill.closeIconContentDescription = getString(R.string.show_all_lines)
    binding.mapFilterPill.setOnCloseIconClickListener {
        if (shownLine != null) {
            clearShownLine()
            return@setOnCloseIconClickListener
        }
        val hidden = BusFilter.hidden(this)
        fun apply(lines: Set<String>) {
            BusFilter.saveHidden(this, lines)
            showMenuValues()
            renderVehicles()
        }
        apply(emptySet())
        snackbar(R.string.all_lines_shown, Snackbar.LENGTH_LONG).setAction(R.string.undo) { apply(hidden) }.show()
    }
}
