package it.mato.livebus

import it.mato.livebus.databinding.ItemPlaceSuggestionBinding
import androidx.core.view.doOnLayout
import androidx.core.widget.ImageViewCompat
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.content.res.ColorStateList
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
private const val NEARBY_STOPS = 12

/** Draws every stop under the buses, once the timetable that lists them has been read. */
internal fun MainActivity.addStopsToMap() {
    lifecycleScope.launch {
        val directory = try {
            withContext(Dispatchers.Default) { stopDirectory }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.w(MainActivity.TAG, "Stops could not be loaded", error)
            return@launch
        }
        val overlay = StopOverlay(directory, getColor(R.color.deep_green), getColor(R.color.card),
            resources.displayMetrics.density)
        stopOverlay?.let { binding.map.overlays.remove(it) }
        stopOverlay = overlay
        // Over the photo labels and place names, under the journey, the course and the buses.
        val above = maxOf(binding.map.overlays.indexOf(placeLabels), photoLabels.maxOfOrNull { binding.map.overlays.indexOf(it) } ?: -1)
        binding.map.overlays.add(above + 1, overlay)
        binding.map.invalidate()
    }
}

/** Takes the map to [stop] and lists its next buses there. */
internal fun MainActivity.openStop(stop: TransitStop) {
    binding.destinationInput.dismissDropDown()
    if (binding.journeyCard.visibility == View.VISIBLE) closeJourney()
    if (binding.map.zoomLevelDouble < STOP_ZOOM) binding.map.controller.setZoom(STOP_ZOOM)
    binding.map.controller.animateTo(GeoPoint(stop.latitude, stop.longitude))
    showStopArrivals(stop, 4)
}

/** Opens the stop a search result or a favourite stands for; false when it is not one, but a place to go. */
internal suspend fun MainActivity.openAsStop(place: OfflinePlace): Boolean {
    val stopId = if (place.kind == SavedPlace.KIND) savedPlaces.byName(place.name)?.stopId else null
    if (stopId == null && place.kind != StopDirectory.BUS_STOP) return false
    val stop = withContext(Dispatchers.Default) {
        if (stopId != null) stopDirectory.byId(stopId) else stopDirectory.find(place)
    } ?: return false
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

/** Keeps [stop] among the saved places, or takes it out: its buses are then two taps away. */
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

/** The stops around the rider as a list: the same as tapping them, for anyone who cannot aim at a map. */
internal fun MainActivity.showNearbyStops() {
    lifecycleScope.launch {
        // Around the rider when their place is known, otherwise around the middle of the map.
        val located = originLocation != null || customStart != null
        val from = if (located) startPoint
            else GeoPoint(binding.map.mapCenter.latitude, binding.map.mapCenter.longitude)
        val (stops, lines) = withContext(Dispatchers.Default) {
            val near = stopDirectory.nearest(from.latitude, from.longitude, NEARBY_STOPS)
            near to near.map { stopDirectory.linesAt(it.first.id) }
        }
        if (isFinishing || isDestroyed) return@launch
        val rows = object : ArrayAdapter<TransitStop>(this@showNearbyStops, 0, stops.map { it.first }) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView?.let(ItemPlaceSuggestionBinding::bind)
                    ?: ItemPlaceSuggestionBinding.inflate(layoutInflater, parent, false)
                val (stop, metres) = stops[position]
                row.suggestionIcon.setImageResource(R.drawable.ic_bus)
                ImageViewCompat.setImageTintList(row.suggestionIcon, ColorStateList.valueOf(getColor(R.color.deep_green)))
                row.suggestionName.text = getString(R.string.nearby_stop_row, stopTitle(stop), formatDistance(context, metres))
                row.suggestionDetail.text = linesText(lines[position])
                row.suggestionDetail.maxLines = 2
                return row.root
            }
        }
        MaterialAlertDialogBuilder(this@showNearbyStops)
            // Without a position the distances are from the map, which has to be said.
            .setTitle(if (located) R.string.nearby_stops else R.string.stops_mid_map)
            .setAdapter(rows) { _, position -> openStop(stops[position].first) }
            .setNegativeButton(R.string.close, null)
            .show()
    }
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
