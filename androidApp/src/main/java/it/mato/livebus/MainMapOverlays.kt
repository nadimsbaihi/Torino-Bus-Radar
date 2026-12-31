package it.mato.livebus

import android.content.Context
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Point
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.doOnLayout
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.events.MapListener
import org.osmdroid.events.ScrollEvent
import org.osmdroid.events.ZoomEvent
import org.osmdroid.mapsforge.MapsForgeTileProvider
import org.osmdroid.mapsforge.MapsForgeTileSource
import org.osmdroid.tileprovider.MapTileProviderBase
import org.osmdroid.tileprovider.MapTileProviderBasic
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.Projection
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.TilesOverlay
import org.osmdroid.views.overlay.infowindow.InfoWindow
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val ZOOM_BUTTONS_HIDDEN = "zoom_buttons_hidden"
// The metro's name in GTT's timetable.
internal const val METRO_LINE = "M1"
private const val STOP_DOT_DP = 9
// Half a 48dp touch target: a tap this close to a stop dot opens that stop.
private const val STOP_TAP_REACH_DP = 24

/**
 * A bus marker. One whose place is only estimated (halfway between two stops) stays hidden
 * while it would cover a bus already drawn: two runs between the same stops, or a bus whose
 * real place is known nearby, would otherwise pile up as one blurred stack.
 */
internal class BusMarker(
    map: MapView,
    private val estimated: Boolean,
    private val drawnBuses: MutableList<Point>
) : Marker(map) {
    private var hidden = false

    override fun draw(canvas: android.graphics.Canvas, projection: Projection) {
        val point = projection.toPixels(position, null)
        val clearance = (icon?.intrinsicWidth ?: 0) * 0.7f
        hidden = estimated && drawnBuses.any { hypot((it.x - point.x).toFloat(), (it.y - point.y).toFloat()) < clearance }
        if (hidden) return
        drawnBuses.add(point)
        super.draw(canvas, projection)
    }

    override fun hitTest(event: MotionEvent, mapView: MapView) = !hidden && super.hitTest(event, mapView)
}

/** Tiles still being drawn take the map theme's background, so at night they are not a light grid. */
internal fun MainActivity.tintLoadingTiles() = binding.map.overlayManager.tilesOverlay.run {
    setLoadingBackgroundColor(getColor(R.color.map_loading))
    setLoadingLineColor(getColor(R.color.map_loading_line))
    // Zooming out, osmdroid pieces tiles together from closer ones and fills the gaps light grey.
    MapTileProviderBase.setApproximationBackgroundColor(getColor(R.color.map_loading))
}

internal fun MainActivity.setupZoomButtons() = with(binding.map) {
    // osmdroid's own buttons are plain white squares that sit over the attribution.
    zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
    binding.zoomInButton.setOnClickListener { controller.zoomIn() }
    binding.zoomOutButton.setOnClickListener { controller.zoomOut() }
    addMapListener(object : MapListener {
        override fun onScroll(event: ScrollEvent?) = false
        override fun onZoom(event: ZoomEvent?): Boolean {
            binding.zoomInButton.isEnabled = canZoomIn()
            binding.zoomOutButton.isEnabled = canZoomOut()
            return false
        }
    })
    zoomButtonsHidden = getSharedPreferences(MainActivity.JOURNEY_STORE, Context.MODE_PRIVATE)
        .getBoolean(ZOOM_BUTTONS_HIDDEN, false)
    if (zoomButtonsHidden) binding.zoomControls.visibility = View.GONE
}

/** The rider's choice, from the menu: pinching works either way, but not for every hand. */
internal fun MainActivity.showZoomButtons(show: Boolean) {
    zoomButtonsHidden = !show
    getSharedPreferences(MainActivity.JOURNEY_STORE, Context.MODE_PRIVATE)
        .edit().putBoolean(ZOOM_BUTTONS_HIDDEN, !show).apply()
    binding.zoomControls.alpha = 1f
    binding.zoomControls.visibility = if (show) View.VISIBLE else View.GONE
    showMenuValues()
}

internal fun MainActivity.setupMap(saved: Bundle?) {
    val activity = this
    with(binding.map) {
        setMultiTouchControls(true)
        setupZoomButtons()
        setUseDataConnection(false)
        setTilesScaledToDpi(false)
        tintLoadingTiles()
        if (saved != null && saved.containsKey(MainActivity.MAP_ZOOM)) {
            currentLocation = GeoPoint(saved.getDouble(MainActivity.YOU_LATITUDE),
                saved.getDouble(MainActivity.YOU_LONGITUDE))
            controller.setZoom(saved.getDouble(MainActivity.MAP_ZOOM))
            controller.setCenter(GeoPoint(saved.getDouble(MainActivity.MAP_LATITUDE),
                saved.getDouble(MainActivity.MAP_LONGITUDE)))
        } else {
            controller.setZoom(16.0)
            controller.setCenter(currentLocation)
        }
        overlays.add(0, MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(point: GeoPoint?): Boolean {
                if (askedSpot != null) {
                    clearAskedSpot()
                    return true
                }
                // A stop dot is small; a tap that nearly hits one is meant for it, not for clearing the course.
                courseStopNear(point)?.let { stop ->
                    toggleStopArrivals(stop, STOP_DOT_DP / 2)
                    return true
                }
                if (openStop != null) {
                    stopWindow?.close()
                    return true
                }
                if (highlightedVehicleId != null) {
                    clearHighlightedCourse()
                    return true
                }
                if (markerBubble.isOpen) {
                    markerBubble.close()
                    return true
                }
                val name = point?.let { placeLabels?.placeNear(it, projection, zoomLevelDouble) } ?: return false
                askAboutMapPoint(name, name.label)
                return true
            }

            override fun longPressHelper(point: GeoPoint?): Boolean {
                if (point == null) return false
                binding.map.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                askAboutMapPoint(point)
                return true
            }
        }))
        showMapLayer(MapLayer.load(activity))
    }
}

/** Draws the map from [layer]: the bundled street map, or Esri's photos with or without names on top. */
internal fun MainActivity.showMapLayer(layer: MapLayer) {
    val activity = this
    with(binding.map) {
        mapLayerJob?.cancel()
        photoLabels.forEach { overlays.remove(it); it.onDetach(this) }
        photoLabels = emptyList()
        placeLabels?.let { overlays.remove(it); it.onDetach(this) }
        placeLabels = null
        binding.mapAttribution.setText(if (layer.online) R.string.photo_attribution else R.string.map_attribution)
        mapLayerJob = lifecycleScope.launch {
            try {
                val city = withContext(Dispatchers.IO) { offlineCity }
                val night = MapTheme.isNight(activity)
                // The street map's file also gives the city's edges, which hold the photos too.
                val source = offlineMapSource ?: MapsForgeTileSource.createFromFiles(arrayOf(city.mapFile),
                    MapTheme.renderTheme(activity, night),
                    MapTheme.cacheKey(city, night), "it")
                offlineMapSource = source
                if (layer.online) {
                    setTileProvider(MapTileProviderBasic(applicationContext, MapLayer.PHOTOS))
                    if (layer.labels) {
                        photoLabels = MapLayer.PHOTO_LABELS.map { labels ->
                            TilesOverlay(MapTileProviderBasic(applicationContext, labels), activity).apply {
                                setLoadingBackgroundColor(Color.TRANSPARENT)
                                setLoadingLineColor(Color.TRANSPARENT)
                            }
                        }
                        // Under the buses and routes, over the photos.
                        overlays.addAll(0, photoLabels)
                    }
                } else {
                    setTileProvider(MapsForgeTileProvider(SimpleRegisterReceiver(activity), source, null))
                }
                // A new provider brings a new tiles overlay with osmdroid's light grid again.
                tintLoadingTiles()
                setUseDataConnection(layer.online)
                // Photos come as 256-pixel tiles; unscaled, their street names are too small to read on a phone.
                isTilesScaledToDpi = layer.online
                minZoomLevel = 11.0
                maxZoomLevel = if (layer.online) MapLayer.PHOTO_MAX_ZOOM.toDouble() else 20.0
                setScrollableAreaLimitDouble(source.boundsOsmdroid)
                binding.mapStatus.visibility = View.GONE
                invalidate()
                if (!layer.online) addPlaceLabels(city, night)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(MainActivity.TAG, "Offline map could not be opened", error)
                binding.mapStatus.setText(R.string.offline_map_failed)
            }
        }
    }
}

/** Names the places on a street map already on show; without them it is still a map. */
private suspend fun MainActivity.addPlaceLabels(city: OfflineCity, night: Boolean) {
    val density = resources.displayMetrics.density
    val labels = try {
        withContext(Dispatchers.IO) { OfflinePlaceOverlay(city.mapPlaces, night, density) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(MainActivity.TAG, "Place labels could not be loaded", error)
        return
    }
    // Another layer chosen meanwhile has cancelled this one: its labels are not wanted any more.
    currentCoroutineContext().ensureActive()
    placeLabels = labels
    binding.map.overlays.add(0, labels)
    binding.map.invalidate()
}

internal fun MainActivity.renderVehicles() {
    binding.map.overlays.removeAll { it is Marker || it is Polyline || it === busFrameStart }
    updateMapFilterPill()
    // The bubble open over a bus stays with it: every marker below is a new one.
    val describedId = markerBubble.vehicleId
    val about = markerBubble.marker
    var described: Marker? = null
    if (shownLine != null && highlightedVehicleId == null) binding.map.overlays.addAll(lineOverlays)
    val visible = visibleVehicles()
    // Underneath the journey line and every marker.
    drawHighlightedCourse(visible)
    // A highlighted course has the map to itself but for the line's other buses: the next one may do better.
    val highlighted = highlightedVehicleId?.let { id -> visible.firstOrNull { it.id == id } }
    val markers = if (highlighted == null) visible else visible.filter { sameLine(it, highlighted) }
    drawJourneyLine()
    if (panelView == PanelView.RADAR || journeyChoice == null && trainJourneyChoice == null) {
        directDestination?.let { addExactDestinationMarker(it.latitude, it.longitude) }
    }
    addYouMarker()
    // The same pin, so its bubble stays open through the redraw.
    askedSpot?.let { binding.map.overlays.add(it) }

    // The course's stop dots stay under the buses; only journey markers rise above them.
    val journeyMarkers = binding.map.overlays.filterIsInstance<Marker>().filter { it !in courseOverlays }
    val selectedIds = pickedBuses()

    // Buses whose place is only estimated are drawn last, and only where they cover no other bus.
    binding.map.overlays.add(busFrameStart)
    markers.sortedBy { it.estimated && it.id !in selectedIds }.forEach { vehicle ->
        val vehicleRoute = normalizeRoute(vehicle.routeId)
        // The bus to catch is always shown, estimated or not.
        val marker = BusMarker(binding.map, vehicle.estimated && vehicle.id !in selectedIds, drawnBuses).apply {
            position = GeoPoint(vehicle.latitude, vehicle.longitude)
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            title = getString(R.string.vehicle_title, vehicleRoute)
            snippet = busDetails(vehicle)
            // Solid, never see-through: translucent buses that overlapped showed each other's
            // numbers through them. A place only estimated is drawn as an outline instead.
            val look = when {
                vehicle.estimated && vehicle.id !in selectedIds -> BusLook.ESTIMATED
                vehicle.ageSeconds > 120 -> BusLook.LATE
                else -> BusLook.LIVE
            }
            relatedObject = vehicle
            setInfoWindow(markerBubble)
            icon = busIcons.get(this@renderVehicles, vehicle.id in selectedIds,
                transitIndex.displayHeading(vehicle), vehicleRoute, look, transitIndex.isTram(vehicle))
            setOnMarkerClickListener { clickedMarker, _ ->
                clearAskedSpot()
                if (panelView == PanelView.RADAR) {
                    openRadarBus(vehicle.id)
                    return@setOnMarkerClickListener true
                }
                // Tapping the bus whose course is showing leaves the course again.
                if (highlightedVehicleId == vehicle.id) {
                    clearHighlightedCourse()
                    return@setOnMarkerClickListener true
                }
                openBus(clickedMarker, vehicle)
                true
            }
        }
        if (vehicle.id == describedId) described = marker
        binding.map.overlays.add(marker)
    }
    binding.map.overlays.removeAll(journeyMarkers.toSet())
    binding.map.overlays.addAll(journeyMarkers)
    if (describedId != null) {
        val marker = described
        if (marker == null) markerBubble.close() else {
            describeBus(marker, marker.relatedObject as LiveVehicle)
            marker.showInfoWindow()
        }
    } else if (about != null) {
        // So does one over a stop or the rider; when that is gone from the map, the bubble goes too.
        binding.map.overlays.filterIsInstance<Marker>().filter { it.title == about.title && it.infoWindow === markerBubble }
            .minByOrNull { it.position.distanceToAsDouble(about.position) }?.showInfoWindow() ?: markerBubble.close()
    }
    binding.map.invalidate()
}

private fun MainActivity.sameLine(a: LiveVehicle, b: LiveVehicle) = normalizeRoute(a.routeId) == normalizeRoute(b.routeId)

/** Opens the bubble of a bus over the course it follows. */
internal fun MainActivity.openBus(marker: Marker, vehicle: LiveVehicle) {
    describeBus(marker, vehicle)
    highlightCourse(vehicle, transitIndex.matchDirection(vehicle))
    marker.showInfoWindow()
    glideTo(marker.position)
}

/** Fills the bubble of a bus: where it is going reads first, then how far and how fresh. */
private fun MainActivity.describeBus(marker: Marker, vehicle: LiveVehicle) {
    val pattern = transitIndex.matchDirection(vehicle)
    val layover = transitIndex.layoverOf(vehicle)
    val direction = when {
        layover != null -> null
        pattern == null -> getString(R.string.bus_direction_unavailable)
        else -> getString(R.string.bus_destination, TransitIndex.readableCase(pattern.headsign))
    }
    // Waiting at the terminus, where it will go next and when is all there is to say.
    val details = layover?.let {
        val minutes = (it.departsInSeconds / 60f).roundToInt()
        if (minutes < 1) getString(R.string.at_terminus_leaving)
            else getString(R.string.at_terminus_leaves_in, minutes)
    } ?: busDetails(vehicle)
    marker.subDescription = direction?.let(TextUtils::htmlEncode).orEmpty()
    marker.snippet = TextUtils.htmlEncode(details)
}

/** The buses drawn as the ones to catch: the journey's, or the one of the radar that gets there first. */
private fun MainActivity.pickedBuses(): Set<String> =
    if (panelView == PanelView.RADAR) setOfNotNull(radarBuses.firstOrNull { it.first }?.ride?.vehicle?.id)
    else setOfNotNull(journeyChoice?.vehicle?.id, journeyChoice?.secondLeg?.vehicle?.id)

internal fun MainActivity.visibleVehicles(): List<LiveVehicle> {
    val selectedIds = pickedBuses()
    return when {
        panelView == PanelView.RADAR -> radarBuses.mapTo(HashSet()) { it.ride.vehicle.id }
            .let { closing -> liveVehicles.filter { it.id in closing } }
        walkingMode || (trainJourneyChoice != null && mixedJourneyChoice == null) -> emptyList()
        journeyChoice != null -> liveVehicles.filter { it.id in selectedIds }
        selectedRoute != null -> liveVehicles.filter { normalizeRoute(it.routeId) == selectedRoute }
        else -> BusFilter.hidden(this).let { hidden ->
            if (hidden.isEmpty()) liveVehicles else liveVehicles.filter { normalizeRoute(it.routeId) !in hidden }
        }
    }
}

/** A second tap on the stop whose bubble is open puts it away, as on a bus. */
internal fun MainActivity.toggleStopArrivals(stop: TransitStop, offsetDp: Int) {
    if (openStop?.id == stop.id) stopWindow?.close() else showStopArrivals(stop, offsetDp)
}

/** Opens the bubble of buses heading to [stop], over the point [offsetDp] above where it sits. */
internal fun MainActivity.showStopArrivals(stop: TransitStop, offsetDp: Int) {
    // One question or answer over the map at a time.
    clearAskedSpot()
    InfoWindow.closeAllInfoWindowsOn(binding.map)
    val window = stopWindow ?: StopArrivalsWindow(binding.map,
        onGo = { openStop?.let(::goToStop) },
        onSave = { openStop?.let(::toggleFavouriteStop) }) {
        openStop = null
        stopJob?.cancel()
    }.also { stopWindow = it }
    openStop = stop
    window.render(TransitIndex.cleanStopName(stop.name), null, saved = savedPlaces.byStop(stop.id) != null)
    window.open(stop, GeoPoint(stop.latitude, stop.longitude), 0,
        -(offsetDp * resources.displayMetrics.density).roundToInt())
    refreshStopArrivals()
}

/** Redraws the open stop bubble from the latest buses; a no-op when none is open. */
internal fun MainActivity.refreshStopArrivals() {
    val stop = openStop ?: return
    val window = stopWindow ?: return
    stopJob?.cancel()
    stopJob = lifecycleScope.launch {
        val vehicles = liveVehicles
        val (arrivals, about) = withContext(Dispatchers.Default) {
            val lines = stopDirectory.linesAt(stop.id)
            // Following every bus in town says nothing about a station no bus calls at.
            val live = if (lines.all { it == METRO_LINE }) emptyList()
                else StopArrivals.upcoming(transitIndex.trackVehicles(vehicles), stop.id)
            // The metro sends no positions: its timetable is the next best thing.
            val scheduled = if (METRO_LINE !in lines) emptyList() else trainIndex.metroOnly.departuresFrom(stop.id).map {
                StopArrival("", it.line, it.headsign, it.inSeconds.toFloat(), formatClock(it.seconds))
            }
            (live + scheduled).sortedBy { it.etaSeconds }.take(StopArrivals.MAX_SHOWN) to listOfNotNull(
                stop.code.takeIf { it.isNotBlank() }?.let { getString(R.string.stop_number, it) },
                lines.takeIf { it.isNotEmpty() }?.let { linesText(it) },
                if (scheduled.isEmpty()) null else getString(R.string.stop_arrivals_scheduled)
            ).joinToString(" · ")
        }
        if (openStop == stop) {
            window.render(TransitIndex.cleanStopName(stop.name), arrivals, about, savedPlaces.byStop(stop.id) != null)
        }
    }
}

internal fun MainActivity.highlightCourse(vehicle: LiveVehicle, pattern: TransitPattern?) {
    removeCourseOverlays()
    highlightedVehicleId = vehicle.id.takeIf { pattern != null }
    if (pattern == null) return
    binding.map.overlays.removeAll { overlay ->
        val other = (overlay as? Marker)?.relatedObject as? LiveVehicle
        other != null && !sameLine(other, vehicle)
    }
    // The course says more than the line it is part of, which would be drawn over it.
    binding.map.overlays.removeAll(lineOverlays.toSet())
    // Slot the course under every journey line and marker already on the map.
    val at = binding.map.overlays.indexOfFirst { it is Marker || it is Polyline }
        .let { if (it < 0) binding.map.overlays.size else it }
    courseOverlays = buildCourse(vehicle, pattern)
    binding.map.overlays.addAll(at, courseOverlays)
    binding.map.invalidate()
    hintAtStopsOnce()
}

internal fun MainActivity.clearHighlightedCourse() {
    highlightedVehicleId = null
    removeCourseOverlays()
    InfoWindow.closeAllInfoWindowsOn(binding.map)
    // Bring back the buses hidden while the course was highlighted.
    renderVehicles()
}

internal fun MainActivity.removeCourseOverlays() {
    binding.map.overlays.removeAll(courseOverlays.toSet())
    courseOverlays = emptyList()
}

private fun MainActivity.drawHighlightedCourse(visible: List<LiveVehicle>) {
    val vehicle = visible.firstOrNull { it.id == highlightedVehicleId }
    val pattern = vehicle?.let(transitIndex::matchDirection)
    if (vehicle == null || pattern == null) {
        highlightedVehicleId = null
        courseOverlays = emptyList()
        return
    }
    courseOverlays = buildCourse(vehicle, pattern)
    binding.map.overlays.addAll(courseOverlays)
}

/**
 * The bus's whole course along its roads: the part still ahead solid, the part already driven
 * faded, and a small dot at every stop.
 */
private fun MainActivity.buildCourse(vehicle: LiveVehicle, pattern: TransitPattern): List<Overlay> {
    val density = resources.displayMetrics.density
    val course = transitIndex.courseOf(vehicle, pattern) ?: return emptyList()
    val colour = getColor(R.color.course_magenta)
    val faded = ColorUtils.setAlphaComponent(colour, 110)

    fun line(points: List<GeoPoint>, color: Int, widthDp: Float) = mapLine().apply {
        setPoints(points)
        outlinePaint.color = color
        outlinePaint.strokeWidth = widthDp * density
        outlinePaint.strokeCap = Paint.Cap.ROUND
        outlinePaint.strokeJoin = Paint.Join.ROUND
    }

    fun stopDot(stop: TransitStop, ring: Int) = Marker(binding.map).apply {
        position = GeoPoint(stop.latitude, stop.longitude)
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        title = TransitIndex.cleanStopName(stop.name)
        relatedObject = stop
        setOnMarkerClickListener { _, _ ->
            toggleStopArrivals(stop, STOP_DOT_DP / 2)
            true
        }
        icon = MapMarkers.stopDotIcon(this@buildCourse, ring, STOP_DOT_DP)
    }
    return buildList {
        if (course.passed.size >= 2) add(line(course.passed, faded, 3.5f))
        add(line(course.ahead, getColor(R.color.map_casing), 8f))
        add(line(course.ahead, colour, 5f))
        // Dots sit above the line but, like it, below every bus and journey marker.
        course.passedStops.forEach { add(stopDot(it, faded)) }
        course.aheadStops.forEach { add(stopDot(it, colour)) }
    }
}

/** The highlighted course's stop closest to [point] on screen, if it is within a fingertip's reach. */
internal fun MainActivity.courseStopNear(point: GeoPoint?): TransitStop? {
    if (point == null) return null
    val projection = binding.map.projection
    val tap = projection.toPixels(point, null)
    val reach = STOP_TAP_REACH_DP * resources.displayMetrics.density
    return courseOverlays.filterIsInstance<Marker>()
        .mapNotNull { dot ->
            val stop = dot.relatedObject as? TransitStop ?: return@mapNotNull null
            val at = projection.toPixels(dot.position, null)
            stop to hypot((at.x - tap.x).toFloat(), (at.y - tap.y).toFloat())
        }
        .filter { it.second <= reach }
        .minByOrNull { it.second }?.first
}

private fun MainActivity.drawJourneyLine() {
    // The trip the list puts first is no business of the radar's.
    if (panelView == PanelView.RADAR) return
    if (walkingMode) {
        val destination = directDestination ?: return
        addWalkingConnector(startPoint, destination)
        addExactDestinationMarker(destination.latitude, destination.longitude)
        return
    }
    mixedJourneyChoice?.let { mixed ->
        val station = if (mixed.busFirst) mixed.train.boardAt else mixed.train.destination
        val stationPoint = GeoPoint(station.latitude, station.longitude)
        val destination = directDestination ?: stationPoint
        if (mixed.busFirst) {
            drawBusJourneyLine(mixed.bus, startPoint, stationPoint, false)
            drawTrainJourneyLine(mixed.train, stationPoint, destination, true)
        } else {
            drawTrainJourneyLine(mixed.train, startPoint, stationPoint, false)
            drawBusJourneyLine(mixed.bus, stationPoint, destination, true)
        }
        return
    }
    trainJourneyChoice?.let { train ->
        drawTrainJourneyLine(train, startPoint,
            directDestination ?: GeoPoint(train.destination.latitude, train.destination.longitude), true)
        return
    }
    val choice = journeyChoice ?: return
    drawBusJourneyLine(choice, startPoint,
        GeoPoint(choice.finalLatitude, choice.finalLongitude), true)
}

private fun MainActivity.drawBusJourneyLine(
    choice: JourneyChoice,
    origin: GeoPoint,
    destination: GeoPoint,
    showFinalDestination: Boolean
) {
    val points = journeyPoints(choice)
    // The journey keeps the app's own colour, apart from the buses the rider gave a colour to.
    val journeyColour = getColor(R.color.deep_green)
    addWalkingConnector(origin, GeoPoint(choice.boardAt.latitude, choice.boardAt.longitude))
    addWalkingConnector(GeoPoint(choice.destination.latitude, choice.destination.longitude), destination)
    if (points.size >= 2) {
        // A white casing keeps the route leg readable over streets and labels.
        binding.map.overlays.add(mapLine().apply {
            setPoints(points)
            outlinePaint.color = getColor(R.color.map_casing)
            outlinePaint.strokeWidth = 6f * resources.displayMetrics.density
            outlinePaint.strokeCap = Paint.Cap.ROUND
            outlinePaint.strokeJoin = Paint.Join.ROUND
        })
        binding.map.overlays.add(mapLine().apply {
            setPoints(points)
            outlinePaint.color = journeyColour
            outlinePaint.strokeWidth = 3.5f * resources.displayMetrics.density
            outlinePaint.strokeCap = Paint.Cap.ROUND
            outlinePaint.strokeJoin = Paint.Join.ROUND
        })

        addJourneyStopMarker(choice.boardAt, getString(R.string.board_here), journeyColour)
        val transferAt = choice.transferAt
        transferAt?.let {
            addJourneyStopMarker(it, getString(R.string.intermediate_destination), journeyColour)
        }
    } else {
        addJourneyStopMarker(choice.boardAt, getString(R.string.board_here), journeyColour)
        choice.transferAt?.let {
            addJourneyStopMarker(it, getString(R.string.intermediate_destination), journeyColour)
        }
    }

    val secondLeg = choice.secondLeg
    if (secondLeg != null) {
        choice.transferAt?.let { transfer ->
            addWalkingConnector(GeoPoint(transfer.latitude, transfer.longitude),
                GeoPoint(secondLeg.boardAt.latitude, secondLeg.boardAt.longitude))
            if (transfer.id != secondLeg.boardAt.id) {
                addJourneyStopMarker(secondLeg.boardAt, getString(R.string.board_here), journeyColour)
            }
        }
    }
    val secondPoints = secondLegPoints(choice)
    if (secondPoints.size >= 2) {
        for ((colour, width) in listOf(getColor(R.color.map_casing) to 6f, journeyColour to 3.5f)) {
            binding.map.overlays.add(mapLine().apply {
                setPoints(secondPoints)
                outlinePaint.color = colour
                outlinePaint.strokeWidth = width * resources.displayMetrics.density
                outlinePaint.strokeCap = Paint.Cap.ROUND
                outlinePaint.strokeJoin = Paint.Join.ROUND
            })
        }
    }

    addJourneyStopMarker(choice.destination, getString(R.string.destination_stop), journeyColour, sizeDp = 18)
    if (showFinalDestination) addExactDestinationMarker(destination.latitude, destination.longitude)
}

private fun MainActivity.drawTrainJourneyLine(
    train: ScheduledTrainJourney,
    origin: GeoPoint,
    destination: GeoPoint,
    showFinalDestination: Boolean
) {
    val points = trainPoints(train)
    addWalkingConnector(origin, GeoPoint(train.boardAt.latitude, train.boardAt.longitude))
    addWalkingConnector(GeoPoint(train.destination.latitude, train.destination.longitude), destination)
    val colour = getColor(if (train.isMetro) R.color.metro_red else R.color.train_blue)
    if (points.size >= 2) {
        binding.map.overlays.add(mapLine().apply {
            setPoints(points)
            outlinePaint.color = getColor(R.color.map_casing)
            outlinePaint.strokeWidth = 6f * resources.displayMetrics.density
            outlinePaint.strokeCap = Paint.Cap.ROUND
        })
        binding.map.overlays.add(mapLine().apply {
            setPoints(points)
            outlinePaint.color = colour
            outlinePaint.strokeWidth = 3.5f * resources.displayMetrics.density
            outlinePaint.strokeCap = Paint.Cap.ROUND
        })
    }
    addJourneyStopMarker(train.boardAt.asTransitStop(),
        getString(if (train.isMetro) R.string.board_metro_here else R.string.board_train_here), colour, busStop = false)
    addJourneyStopMarker(train.destination.asTransitStop(),
        getString(if (train.isMetro) R.string.exit_metro_here else R.string.exit_train_here), colour, 18, busStop = false)
    if (showFinalDestination) addExactDestinationMarker(destination.latitude, destination.longitude)
}

private fun MainActivity.addWalkingConnector(from: GeoPoint, to: GeoPoint) {
    walkingPath(from, to)?.takeIf { it.size >= 2 }?.let(::addWalkingPath)
}

private fun MainActivity.walkingPath(from: GeoPoint, to: GeoPoint): List<GeoPoint>? {
    val route = when {
        from.latitude == startPoint.latitude &&
            from.longitude == startPoint.longitude ->
            walkingFromOrigin?.routeTo(to.latitude, to.longitude)
        to.latitude == directDestination?.latitude &&
            to.longitude == directDestination?.longitude ->
            walkingFromDestination?.routeTo(from.latitude, from.longitude)
                ?.let { it.copy(points = it.points.asReversed()) }
        else -> offlineCity.shortWalkRoute(from.latitude, from.longitude,
            to.latitude, to.longitude, maxMetres = JourneyPlanner.STATION_WALK_METRES)
    } ?: return null
    return route.points.map { GeoPoint(it.latitude, it.longitude) }
}

private fun MainActivity.addWalkingPath(points: List<GeoPoint>) {
    val density = resources.displayMetrics.density
    val dash = DashPathEffect(floatArrayOf(9f * density, 7f * density), 0f)
    binding.map.overlays.add(mapLine().apply {
        setPoints(points)
        outlinePaint.color = getColor(R.color.map_casing)
        outlinePaint.strokeWidth = 5f * density
        outlinePaint.strokeCap = Paint.Cap.ROUND
        outlinePaint.pathEffect = dash
    })
    binding.map.overlays.add(mapLine().apply {
        setPoints(points)
        outlinePaint.color = getColor(R.color.deep_green)
        outlinePaint.strokeWidth = 2.5f * density
        outlinePaint.strokeCap = Paint.Cap.ROUND
        outlinePaint.pathEffect = dash
    })
}

/** The first bus's ride, along its roads like a highlighted course. */
private fun MainActivity.journeyPoints(choice: JourneyChoice): List<GeoPoint> =
    transitIndex.pathBetween(choice.pattern, choice.boardStopIndex, choice.boardStopIndex + choice.stopCount)

private fun MainActivity.secondLegPoints(choice: JourneyChoice): List<GeoPoint> {
    val leg = choice.secondLeg ?: return emptyList()
    val stops = leg.pattern.stops
    // A line that loops calls at a stop twice: board where the ride ends at the right stop.
    val start = stops.indices.firstOrNull {
        stops[it].id == leg.boardAt.id && stops.getOrNull(it + leg.stopCount)?.id == leg.exitAt.id
    } ?: return emptyList()
    return transitIndex.pathBetween(leg.pattern, start, start + leg.stopCount)
}

/** A ride on rails: the metro follows its tunnel; trains, whose tracks the app lacks, go station to station. */
private fun MainActivity.trainPoints(train: ScheduledTrainJourney): List<GeoPoint> =
    train.takeIf { it.isMetro }?.let {
        transitIndex.pathAlongRoute(it.number, it.boardAt.id, it.destination.id)
    } ?: train.stops.subList(train.boardIndex, train.destinationIndex + 1)
        .map { GeoPoint(it.latitude, it.longitude) }

private fun MainActivity.addJourneyStopMarker(
    stop: TransitStop,
    label: String,
    color: Int,
    sizeDp: Int = 14,
    busStop: Boolean = true
) {
    binding.map.overlays.add(Marker(binding.map).apply {
        position = GeoPoint(stop.latitude, stop.longitude)
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
        title = label
        snippet = TransitIndex.cleanStopName(stop.name)
        setInfoWindow(markerBubble)
        // Buses can be listed only for a bus stop; a station keeps its plain label.
        if (busStop) setOnMarkerClickListener { _, _ ->
            toggleStopArrivals(stop, sizeDp)
            true
        }
        icon = MapMarkers.journeyStopIcon(this@addJourneyStopMarker, color, sizeDp)
    })
}

/**
 * A line drawn on the map. Left alone, osmdroid opens a bubble with no words in it where a
 * line is tapped; here the tap passes through to whatever lies under it, or the map.
 */
internal fun MainActivity.mapLine() = Polyline(binding.map).apply {
    setOnClickListener { _, _, _ -> false }
}

internal fun MainActivity.destinationPinIcon() = ContextCompat.getDrawable(this, R.drawable.ic_destination_pin)

internal fun MainActivity.addExactDestinationMarker(latitude: Double, longitude: Double) {
    binding.map.overlays.add(Marker(binding.map).apply {
        position = GeoPoint(latitude, longitude)
        // The pin's tip, not its middle, marks the spot.
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
        title = getString(R.string.final_destination)
        setInfoWindow(markerBubble)
        snippet = TextUtils.htmlEncode(binding.destinationInput.text.toString())
        icon = destinationPinIcon()
    })
}

internal fun MainActivity.addYouMarker() {
    youMarker = null
    customStart?.let { start ->
        binding.map.overlays.add(Marker(binding.map).apply {
            position = start.point
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            title = start.name
            setInfoWindow(markerBubble)
            icon = MapMarkers.customStartIcon(this@addYouMarker)
        })
        return
    }
    val location = originLocation ?: return
    binding.map.overlays.add(Marker(binding.map).apply {
        position = GeoPoint(location.latitude, location.longitude)
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        title = getString(R.string.you_are_here)
        setInfoWindow(markerBubble)
        icon = MapMarkers.youMarkerIcon(this@addYouMarker)
    }.also { youMarker = it })
}

/** Moves the map to [point]. Two moves at once would both run on, and only the later one could be stopped. */
internal fun MainActivity.glideTo(point: GeoPoint) {
    binding.map.controller.stopAnimation(false)
    binding.map.controller.animateTo(point)
}

internal fun MainActivity.frameCurrentJourney() {
    val destination = directDestination ?: return
    val radar = panelView == PanelView.RADAR
    val walkingPoints = if (radar) {
        radarPoints()
    } else if (walkingMode) {
        walkingPath(startPoint, destination).orEmpty()
    } else if (mixedJourneyChoice != null) {
        val mixed = mixedJourneyChoice!!
        if (mixed.busFirst) {
            walkingPath(startPoint, GeoPoint(mixed.bus.boardAt.latitude, mixed.bus.boardAt.longitude)).orEmpty() +
                walkingPath(GeoPoint(mixed.bus.destination.latitude, mixed.bus.destination.longitude),
                    GeoPoint(mixed.train.boardAt.latitude, mixed.train.boardAt.longitude)).orEmpty() +
                walkingPath(GeoPoint(mixed.train.destination.latitude, mixed.train.destination.longitude), destination).orEmpty()
        } else {
            walkingPath(startPoint, GeoPoint(mixed.train.boardAt.latitude, mixed.train.boardAt.longitude)).orEmpty() +
                walkingPath(GeoPoint(mixed.train.destination.latitude, mixed.train.destination.longitude),
                    GeoPoint(mixed.bus.boardAt.latitude, mixed.bus.boardAt.longitude)).orEmpty() +
                walkingPath(GeoPoint(mixed.bus.destination.latitude, mixed.bus.destination.longitude), destination).orEmpty()
        }
    } else {
        trainJourneyChoice?.let { train ->
            walkingPath(startPoint, GeoPoint(train.boardAt.latitude, train.boardAt.longitude)).orEmpty() +
                walkingPath(GeoPoint(train.destination.latitude, train.destination.longitude), destination).orEmpty()
        } ?: journeyChoice?.let { choice ->
            walkingPath(startPoint, GeoPoint(choice.boardAt.latitude, choice.boardAt.longitude)).orEmpty() +
                walkingPath(GeoPoint(choice.destination.latitude, choice.destination.longitude), destination).orEmpty() +
                (choice.secondLeg?.let { leg ->
                    choice.transferAt?.let { transfer ->
                        walkingPath(GeoPoint(transfer.latitude, transfer.longitude),
                            GeoPoint(leg.boardAt.latitude, leg.boardAt.longitude))
                    }
                }.orEmpty())
        }.orEmpty()
    }
    val transitPoints = if (radar || walkingMode) emptyList() else {
        mixedJourneyChoice?.let { mixed ->
            journeyPoints(mixed.bus) + trainPoints(mixed.train)
        } ?: trainJourneyChoice?.let(::trainPoints) ?: journeyChoice?.let { choice ->
            journeyPoints(choice) + secondLegPoints(choice)
        }.orEmpty()
    }
    val points = transitPoints + walkingPoints + listOf(startPoint, destination)
    // The panel first: what was just put in it decides how much of the map it leaves.
    binding.journeyCard.doOnLayout {
        binding.topControls.doOnLayout {
            binding.map.doOnLayout {
                if (directDestination != destination) return@doOnLayout
                binding.map.controller.stopAnimation(false)
                val padding = (32 * resources.displayMetrics.density).roundToInt()
                val box = BoundingBox.fromGeoPoints(points)
                val (freeWidth, freeHeight) = freeMap()
                val width = (freeWidth - 2 * padding).coerceAtLeast(1)
                val height = (freeHeight - 2 * padding).coerceAtLeast(1)
                val zoom = MapView.getTileSystem().getBoundingBoxZoom(box, width, height)
                    .coerceIn(binding.map.minZoomLevel, 18.0)
                updateMapInsets()
                binding.map.controller.setZoom(floor(zoom))
                binding.map.controller.setCenter(box.centerWithDateLine)
            }
        }
    }
}

private fun TrainStop.asTransitStop() = TransitStop(id, name, latitude, longitude)
