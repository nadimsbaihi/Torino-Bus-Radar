package it.mato.livebus

import java.time.LocalDateTime
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Point
import android.location.Location
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationServices
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.snackbar.Snackbar
import it.mato.livebus.databinding.ActivityMainBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.osmdroid.mapsforge.MapsForgeTileSource
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.Projection
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.TilesOverlay

internal data class CustomStart(val name: String, val point: GeoPoint)

/** The button under a journey message, and what it does. */
internal class MessageAction(@StringRes val label: Int, val run: () -> Unit) {
    operator fun invoke() = run()
}

class MainActivity : AppCompatActivity() {
    internal lateinit var binding: ActivityMainBinding
    internal val repository = GttRepository.shared
    internal val transitIndex by lazy { (application as MatoApplication).transitIndex }
    internal val trainIndex by lazy { (application as MatoApplication).trainIndex }
    internal val journeyPlanner by lazy { JourneyPlanner(transitIndex, trainIndex) }
    internal val offlineCity get() = (application as MatoApplication).offlineCity
    internal val locationClient by lazy { LocationServices.getFusedLocationProviderClient(this) }
    internal var offlineMapSource: MapsForgeTileSource? = null
    internal var mapLayerJob: Job? = null
    internal var photoLabels: List<TilesOverlay> = emptyList()
    internal var placeLabels: OfflinePlaceOverlay? = null
    @Volatile internal var currentLocation = GeoPoint(45.0703, 7.6869)
    internal var sheetPulled = false
    internal var originLocation: Location? = null
    internal var locationRequest: Deferred<Location?>? = null
    internal var permissionRequest: CompletableDeferred<Boolean>? = null
    internal var planningJob: Job? = null
    internal var lastGeocodedAddress: Pair<String, Pair<Double, Double>>? = null
    internal var lastResolvedPlace: OfflinePlace? = null
    internal val savedPlaces by lazy { SavedPlaces(this) }
    internal val recentDestinations by lazy { RecentDestinations(this) }
    internal lateinit var destinationAdapter: ArrayAdapter<OfflinePlace>
    internal var liveVehicles: List<LiveVehicle> = emptyList()
    internal var refreshJob: Job? = null
    /** Elapsed-realtime of the last successful fetch while the chip shows live data, else null. */
    internal var liveStatusFetchedAt: Long? = null
    internal var selectedRoute: String? = null
    internal var selectedPattern: TransitPattern? = null
    internal var highlightedVehicleId: String? = null
    internal var courseOverlays: List<Overlay> = emptyList()
    internal var journeyChoice: JourneyChoice? = null
    internal var trainJourneyChoice: ScheduledTrainJourney? = null
    internal var mixedJourneyChoice: MixedJourney? = null
    // The trips to pick from, the elapsed-realtime their times count from (null: not to be kept current),
    // and what is said under them. The first is on the map until the rider opens one: [openRide].
    internal var trips: List<Trip> = emptyList()
    internal var tripsAsOf: Long? = null
    @StringRes internal var tripNote: Int? = null
    internal var openRide: Trip? = null
    // The panel's other tab: the live buses that bring the rider closer, with times from [radarAt].
    internal var radarTab = false
    // The panel is showing the ride the rider is on.
    internal var rideShown = false
    // The trip that was open when the screen was rebuilt, to be opened again once there is a plan.
    internal var tripToReopen: String? = null
    internal var radarBuses: List<RadarBus> = emptyList()
    internal var radarAt = 0L
    internal var radarJob: Job? = null
    // Elapsed-realtime the trips were planned at, and the shown journey's times count from.
    internal var optionsPlannedAt: Long? = null
    internal var journeyTimesAsOf: Long? = null
    // Buses of the line behind the one planned, for a reminder when that one is too soon.
    internal var laterBuses: List<DepartureTiming.Arrival> = emptyList()
    // Every bus followed as of the last positions, and the elapsed-realtime its times count from.
    @Volatile internal var trackedFleet: List<TrackedVehicle> = emptyList()
    @Volatile internal var trackedAt = 0L
    internal var trackingJob: Job? = null
    internal var plannedDestination: Pair<String, Pair<Double, Double>>? = null
    internal var walkingMode = false
    internal var zoomButtonsHidden = false
    internal var directWalkingMetres = 0f
    internal var directWalkingSeconds = 0f
    internal var walkingFromOrigin: WalkGraph.Distances? = null
    internal var walkingFromDestination: WalkGraph.Distances? = null
    internal var directDestination: GeoPoint? = null
    internal var transitGuide: JourneyGuide? = null
    internal var automaticReplanPending = false
    internal var missingBusRefreshes = 0
    internal var missingConnectionRefreshes = 0
    internal var staleDataChecked = false
    // The last look for buses failed: the times on screen only count down.
    internal var feedDown = false
    // Why the walk stands alone, when it does.
    @StringRes internal var walkingOnlyReason = R.string.no_ride_beats_walking
    internal var walkMeasureJob: Job? = null
    internal var followJob: Job? = null
    internal var swapJob: Job? = null
    internal var askLocationAfterHints = false
    internal var lastChangeReplanAt = -60_000L
    internal var includeTrains = true
    // GTT's notices by route (a closure, a detour), as of the last search.
    internal var lineAlerts: Map<String, List<String>> = emptyMap()
    // The journey options offer the least walking and the fastest trip; the first pick weighs both,
    // walking the heavier for a rider who asked for less of it.
    internal var walkingPreference = WalkingPreference.BALANCED
    internal val busIcons = BusIconCache()
    /** Where walking is measured from and the journey is drawn from. */
    internal val startPoint get() = customStart?.point ?: currentLocation
    internal val myLocationLabel get() = getString(R.string.start_my_location)
    internal val journeySheet get() = BottomSheetBehavior.from(binding.journeyCard)
    internal var mapInsets = Triple(0, 0, 0)
    // A start other than the rider's own position, set from the journey panel and gone with the journey.
    internal var customStart: CustomStart? = null
    // When to travel, when that is not now, the moment the times of the ride found for it count
    // from, and whether the bus timetable reaches that day.
    internal var travelTime: TravelTime? = null
    internal var plannedFrom: LocalDateTime? = null
    internal var laterBusesKnown = true
    // Why a ride for now goes by the timetable, when it does: no live positions, or none of use.
    @StringRes internal var timetableReason = R.string.timetable_no_match
    internal val updates by lazy {
        AppUpdateController(this, { text, duration -> snackbar(text, duration) }, ::showLingering, ::isAtRest)
    }
    // One bubble serves every marker, as osmdroid's own does; only one is open at a time.
    internal val markerBubble by lazy {
        BusBubble(binding.map) { vehicle ->
            val line = normalizeRoute(vehicle.routeId)
            when {
                // A journey shows only its own buses; there is no line to pick among them.
                binding.journeyCard.visibility == View.VISIBLE -> null
                shownLine == line -> getString(R.string.show_all_lines) to ::clearShownLine
                else -> getString(R.string.only_line, line) to { showOnlyLine(line, frame = false) }
            }
        }
    }
    internal var stopWindow: StopArrivalsWindow? = null
    /** Reads the whole timetable the first time: ask for it off the main thread. */
    internal val stopDirectory by lazy { StopDirectory(transitIndex.patterns) }
    /** Set while the list of incoming buses is open: each feed brings it up to date. */
    internal var refreshIncomingBuses: (() -> Unit)? = null
    internal var incomingJob: Job? = null
    internal var lineOverlays: List<Overlay> = emptyList()
    internal var lineJob: Job? = null
    internal var openStop: TransitStop? = null
    internal var stopJob: Job? = null
    // The pin on a spot the rider pressed and held, while its bubble asks whether to go there.
    internal var askedSpot: Marker? = null
    internal var askedName: String? = null
    /** The rider's own dot, moved between redraws as they move. */
    internal var youMarker: Marker? = null
    internal var savedButtonFilled: Boolean? = null
    // What the button under a journey message does, while one shows.
    internal var messageAction: MessageAction? = null
    /** Where the buses drawn so far in this frame sit on screen, for faded ones to keep clear of. */
    internal val drawnBuses = mutableListOf<Point>()
    /** Drawn just before the buses, so each frame starts with no bus drawn. */
    internal val busFrameStart = object : Overlay() {
        override fun draw(canvas: Canvas, projection: Projection) = drawnBuses.clear()
    }

    internal val locationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions.values.any { it }
        permissionRequest?.complete(granted)
        permissionRequest = null
        if (granted) followLocation() else showLocationHint()
    }
    internal val locationSettings = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (deviceLocationEnabled()) {
            if (binding.destinationInput.text.isNullOrBlank()) requestLocation()
            else findDestinationRoute()
        } else {
            showLocationHint()
        }
    }
    internal val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) enableAlert() else showNotificationsBlocked() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.requestFocus()
        applySystemBarInsets()
        ViewCompat.setAccessibilityHeading(binding.journeyTitle, true)

        setupMap(savedInstanceState)
        setupJourneySheet()
        setupTrips()
        setupBackNavigation()
        setupDestinationPicker()
        setupSearchPresets()
        setupRouteCard()
        setupAppMenu()
        setupMapFilterPill()
        setupHints()
        updateWhenChip()
        binding.mapAttribution.setOnClickListener { Credits.show(this) }
        binding.locationButton.setOnClickListener {
            if (deviceLocationEnabled()) requestLocation() else openLocationSettings()
        }
        binding.locationSettingsButton.setOnClickListener { messageAction?.invoke() }
        binding.chooseStartButton.setOnClickListener(::showStartMenu)
        binding.startChip.setOnClickListener(::showStartMenu)
        binding.swapChip.setOnClickListener { swapStartAndDestination() }
        binding.whenChip.setOnClickListener(::showWhenMenu)
        binding.journeyNotice.setOnClickListener { refreshJourney() }
        binding.liveStatus.setOnClickListener { startRefreshing(forceRefresh = true) }
        binding.alertButton.setOnClickListener { if (isAlertActive()) stopAlert() else requestAlert() }
        binding.spareButton.setOnClickListener { chooseSpareTime() }
        binding.closeJourneyButton.setOnClickListener { closeJourney() }
        binding.refreshJourneyButton.setOnClickListener { refreshJourney() }
        // What a screen being rebuilt was opened for has been dealt with; its journey comes back below.
        val opened = intent.takeIf { savedInstanceState == null }
        // Opened on a line, a stop or a place, the map shows that and not where the rider is.
        val sent = opened?.action in setOf(Intent.ACTION_SEND, Intent.ACTION_VIEW,
            PlaceShortcuts.ACTION_GO_TO_PLACE, PlaceShortcuts.ACTION_OPEN_REMINDER)
        consumeSharedDirections(opened)
        // A screen rebuilt by a theme change stays where the rider was looking.
        // On the first visit the tips come first: a permission dialog on top of them would ask before saying why.
        askLocationAfterHints = binding.hintsCard.visibility == View.VISIBLE && !hasLocationPermission()
        if (!askLocationAfterHints) requestLocation(moveMap = savedInstanceState == null && !sent)
        followLocation()
        startRefreshing()
        consumeGoToPlace(opened)
        consumeGeoLink(opened)
        consumeReminder(opened)
        savedPlaces.publishShortcuts()
        updates.checkForUpdate()
        updates.checkForData()
        lifecycleScope.launch { TerminusWaitStore.refresh(applicationContext) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeSharedDirections(intent)
        consumeGoToPlace(intent)
        consumeGeoLink(intent)
        consumeReminder(intent)
    }

    /** Plans the journey that was on screen again, after a theme change or Android closing the app meanwhile. */
    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        binding.destinationInput.dismissDropDown()
        val name = savedInstanceState.getString(GOING_TO) ?: return
        tripToReopen = savedInstanceState.getString(OPEN_TRIP)
        savedInstanceState.getString(STARTING_FROM)?.let { start ->
            customStart = CustomStart(start, GeoPoint(savedInstanceState.getDouble(START_LATITUDE),
                savedInstanceState.getDouble(START_LONGITUDE)))
        }
        savedInstanceState.getString(TRAVEL_TIME)?.let {
            travelTime = TravelTime(LocalDateTime.parse(it), savedInstanceState.getBoolean(TRAVEL_ARRIVE_BY))
            updateWhenChip()
        }
        goToMapPoint(GeoPoint(savedInstanceState.getDouble(GOING_LATITUDE), savedInstanceState.getDouble(GOING_LONGITUDE)),
            name.takeIf { MapPin.parse(it) == null })
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (stepBack()) return
                // Nothing is left to undo, so let the system leave the app; the next visit steps back again.
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
    }

    /** Whether the map is all there is on screen, with nothing typed, opened or picked. */
    private fun isAtRest() = hasWindowFocus() && binding.journeyCard.visibility != View.VISIBLE &&
        binding.hintsCard.visibility != View.VISIBLE && binding.destinationInput.text.isNullOrBlank() &&
        !binding.destinationInput.hasFocus() && !binding.drawer.isDrawerOpen(GravityCompat.START) &&
        binding.searchProgress.visibility != View.VISIBLE && !markerBubble.isOpen && shownLine == null &&
        openStop == null && askedSpot == null && highlightedVehicleId == null && selectedRoute == null

    /** Undoes the innermost thing the rider opened. False once the map is back at rest. */
    private fun stepBack(): Boolean {
        val journeyOpen = binding.journeyCard.visibility == View.VISIBLE
        val peek = journeyPeek()
        return when {
            binding.drawer.isDrawerOpen(GravityCompat.START) -> {
                binding.drawer.closeDrawer(GravityCompat.START)
                true
            }
            binding.destinationInput.isPopupShowing -> {
                binding.destinationInput.dismissDropDown()
                true
            }
            // A bubble over the map is the last thing opened, whatever is under it.
            askedSpot != null -> {
                clearAskedSpot()
                true
            }
            openStop != null -> {
                stopWindow?.close()
                true
            }
            binding.hintsCard.visibility == View.VISIBLE -> {
                hideHints()
                true
            }
            // A message opens the panel by itself, so there is no smaller one to go back to.
            journeyOpen && journeySheet.state == BottomSheetBehavior.STATE_EXPANDED &&
                binding.journeySteps.childCount > 0 && (binding.journeyCard.height > peek || sheetPulled) -> {
                journeySheet.state = BottomSheetBehavior.STATE_COLLAPSED
                true
            }
            highlightedVehicleId != null -> {
                clearHighlightedCourse()
                true
            }
            markerBubble.isOpen -> {
                markerBubble.close()
                true
            }
            shownLine != null -> {
                clearShownLine()
                true
            }
            // One trip was opened from a list, or the radar, which is still there behind it.
            journeyOpen && openRide != null && trips.isNotEmpty() -> {
                backToTrips()
                true
            }
            journeyOpen -> {
                closeJourney()
                true
            }
            else -> false
        }
    }

    /** The first visit opens on tips for what the map answers to, until the rider says they have them. */
    private fun setupHints() {
        binding.hintsDoneButton.setOnClickListener {
            getSharedPreferences(JOURNEY_STORE, MODE_PRIVATE).edit().putBoolean(HINTS_SEEN, true).apply()
            hideHints()
        }
        val seen = getSharedPreferences(JOURNEY_STORE, MODE_PRIVATE).getBoolean(HINTS_SEEN, false)
        if (!seen) showHints()
    }

    private fun showHints() {
        if (binding.journeyCard.visibility == View.VISIBLE) closeJourney()
        binding.hintsCard.visibility = View.VISIBLE
        reanchorLingering()
    }

    private fun hideHints() {
        binding.hintsCard.visibility = View.GONE
        reanchorLingering()
        if (askLocationAfterHints) {
            askLocationAfterHints = false
            requestLocation(moveMap = shownLine == null && openStop == null && binding.journeyCard.visibility != View.VISIBLE)
        }
    }

    /** The card open at the bottom of the screen, which a message must sit above to be seen. */
    private fun bottomCard(): View? =
        listOf(binding.journeyCard, binding.hintsCard).firstOrNull { it.visibility == View.VISIBLE }

    /** A message just above whatever card is open at the bottom, so the card does not hide it. */
    internal fun snackbar(text: CharSequence, duration: Int): Snackbar =
        Snackbar.make(binding.coordinator, text, duration).apply {
            val card = bottomCard()
            // Pulled up, or beside the map, there is no room above the card: the message goes over it.
            val fits = card != null && !panelsBesideMap() && (card !== binding.journeyCard ||
                journeySheet.state != BottomSheetBehavior.STATE_EXPANDED ||
                binding.coordinator.height - binding.topControls.height - card.height >
                    resources.getDimensionPixelSize(R.dimen.snackbar_room))
            if (fits) anchorView = card
            else if (card != null) view.elevation = resources.getDimension(R.dimen.snackbar_over_card)
            addCallback(object : Snackbar.Callback() {
                override fun onDismissed(bar: Snackbar, event: Int) {
                    if (bar !== lingering && event != DISMISS_EVENT_CONSECUTIVE) restoreLingering()
                }
            })
        }

    internal fun snackbar(@StringRes text: Int, duration: Int): Snackbar = snackbar(getText(text), duration)

    // A message that waits for the rider (an update to install), how to make it again, and the card
    // it sits above: when a card opens or closes beneath it later, it is shown again in the right place.
    private var lingering: Snackbar? = null
    private var lingeringFactory: (() -> Snackbar)? = null
    private var lingeringAbove: View? = null
    internal val lingeringShown get() = lingering?.isShownOrQueued == true

    /** Shows a message until the rider deals with it, coming back after any other; the result takes it away. */
    internal fun showLingering(make: () -> Snackbar): () -> Unit {
        lingeringFactory = make
        lingeringAbove = bottomCard()
        lingering = make().addCallback(object : Snackbar.Callback() {
            override fun onDismissed(bar: Snackbar, event: Int) {
                // Moved by reanchorLingering, or pushed aside by another message, is not done with; answered or swiped is.
                if (event != DISMISS_EVENT_MANUAL && event != DISMISS_EVENT_CONSECUTIVE && lingering === bar) {
                    lingering = null
                    lingeringFactory = null
                }
            }
        }).also { it.show() }
        return {
            if (lingeringFactory === make) {
                lingeringFactory = null
                lingering?.dismiss()
                lingering = null
            }
        }
    }

    /** Back once the message that pushed it aside has gone. */
    private fun restoreLingering() {
        val make = lingeringFactory ?: return
        if (lingering?.isShownOrQueued == true || isFinishing || isDestroyed) return
        showLingering(make)
    }

    internal fun reanchorLingering() {
        val make = lingeringFactory ?: return
        val bar = lingering ?: return
        if (!bar.isShownOrQueued || bottomCard() === lingeringAbove) return
        bar.dismiss()
        showLingering(make)
    }

    /** Tells the rider once, as the first course appears, that its stops answer to a tap too. */
    internal fun hintAtStopsOnce() {
        val preferences = getSharedPreferences(JOURNEY_STORE, MODE_PRIVATE)
        if (preferences.getBoolean(COURSE_HINT_SEEN, false)) return
        preferences.edit().putBoolean(COURSE_HINT_SEEN, true).apply()
        snackbar(R.string.course_hint, Snackbar.LENGTH_LONG).show()
    }

    /** The few things that are not about one journey, in a side menu rather than hidden behind gestures. */
    private fun setupAppMenu() {
        binding.menuButton.setOnClickListener { binding.drawer.openDrawer(GravityCompat.START) }
        binding.sideMenu.setNavigationItemSelectedListener { item ->
            binding.drawer.closeDrawer(GravityCompat.START)
            when (item.itemId) {
                R.id.menuSavedPlaces -> showAllSavedPlaces()
                R.id.menuClearRecents -> clearRecentDestinations()
                R.id.menuIncomingBuses -> showIncomingBuses()
                R.id.menuRadar -> toggleRadar()
                R.id.menuHowTo -> showHints()
                R.id.menuMapLayer -> chooseMapLayer()
                R.id.menuAppearance -> chooseAppearance()
                R.id.menuMapColors -> chooseMapColors()
                R.id.menuBusFilter -> chooseBusLines()
                R.id.menuZoomButtons -> showZoomButtons(zoomButtonsHidden)
                R.id.menuDataSource -> chooseDataSource()
                R.id.menuUpdates -> updates.checkForUpdate(asked = true)
                R.id.menuTimetables -> updates.checkForData(asked = true)
                R.id.menuCredits -> Credits.show(this)
            }
            // Each item opens something; none stays selected in the menu.
            false
        }
        showMenuValues()
    }

    /** Each map setting shows what it is set to, so the menu answers "how is it now?" before a tap. */
    internal fun showMenuValues() {
        val menu = binding.sideMenu.menu
        menu.findItem(R.id.menuRadar).run {
            (actionView as? CompoundButton)?.isChecked = radarTab
            contentDescription = "$title, ${getString(if (radarTab) R.string.switch_on else R.string.switch_off)}"
        }
        fun value(id: Int, text: CharSequence, spoken: CharSequence = text) {
            val item = menu.findItem(id)
            (item.actionView as? TextView)?.text = text
            // Read out with the item, since the value itself is hidden from TalkBack.
            item.contentDescription = "${item.title}, $spoken"
        }
        value(R.id.menuMapLayer, getString(when (MapLayer.load(this)) {
            MapLayer.STREETS -> R.string.map_layer_streets_short
            MapLayer.SATELLITE -> R.string.map_layer_satellite
            MapLayer.HYBRID -> R.string.map_layer_hybrid_short
        }))
        value(R.id.menuAppearance, getString(when (Appearance.load(this)) {
            Appearance.SYSTEM -> R.string.appearance_system_short
            Appearance.LIGHT -> R.string.appearance_light
            Appearance.DARK -> R.string.appearance_dark
        }))
        val colors = MapColors.load(this)
        val night = MapTheme.isNight(this)
        value(R.id.menuMapColors, SpannableStringBuilder("● ◉").apply {
            setSpan(ForegroundColorSpan(colors.buses.color(night)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(colors.position.color(night)), 2, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(1.5f), 0, 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }, getString(colors.buses.label) + ", " + getString(colors.position.label))
        // Counted from what is hidden: the timetable of lines is several megabytes, not read on the main thread.
        val hidden = BusFilter.hidden(this).size
        value(R.id.menuBusFilter, if (hidden == 0) getString(R.string.bus_filter_all)
            else resources.getQuantityString(R.plurals.bus_filter_hidden, hidden, hidden))
        value(R.id.menuZoomButtons, getString(if (zoomButtonsHidden) R.string.setting_off else R.string.setting_on))
        value(R.id.menuDataSource, getString(
            when {
                DataSource.hasCustomUrls() -> R.string.data_source_custom
                DataSource.matoLive() -> R.string.data_source_mato_gtt
                else -> R.string.data_source_default
            }))
        value(R.id.menuUpdates, getString(R.string.menu_version, BuildConfig.VERSION_NAME))
        value(R.id.menuTimetables, updates.timetablesSummary())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // The point setCenter puts there: the middle of the map moved by the offset for the panels.
        val center = binding.map.run {
            projection.fromPixels(width / 2 + mapCenterOffsetX, height / 2 + mapCenterOffsetY)
        }
        outState.putDouble(MAP_LATITUDE, center.latitude)
        outState.putDouble(MAP_LONGITUDE, center.longitude)
        outState.putDouble(MAP_ZOOM, binding.map.zoomLevelDouble)
        outState.putDouble(YOU_LATITUDE, currentLocation.latitude)
        outState.putDouble(YOU_LONGITUDE, currentLocation.longitude)
        val going = directDestination?.takeIf { binding.journeyCard.visibility == View.VISIBLE } ?: return
        // The box may hold the start of another search by now.
        val name = plannedDestination?.takeIf { (_, at) -> at.first == going.latitude && at.second == going.longitude }?.first
            ?: binding.destinationInput.text.toString()
        openRide?.let { outState.putString(OPEN_TRIP, it.signature()) }
        outState.putString(GOING_TO, name.substringBefore(" · ").trim())
        outState.putDouble(GOING_LATITUDE, going.latitude)
        outState.putDouble(GOING_LONGITUDE, going.longitude)
        travelTime?.let {
            outState.putString(TRAVEL_TIME, it.at.toString())
            outState.putBoolean(TRAVEL_ARRIVE_BY, it.arriveBy)
        }
        customStart?.let {
            outState.putString(STARTING_FROM, it.name)
            outState.putDouble(START_LATITUDE, it.point.latitude)
            outState.putDouble(START_LONGITUDE, it.point.longitude)
        }
    }

    private fun applySystemBarInsets() {
        // The content keeps clear of the system bars; the side menu takes them on its own.
        ViewCompat.setOnApplyWindowInsetsListener(binding.appContent) { view, windowInsets ->
            val bars: Insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val keyboard = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            windowInsets
        }
    }

    override fun onResume() {
        super.onResume()
        binding.map.onResume()
        updateAlertButton()
        updates.resumePendingInstall()
    }

    override fun onPause() {
        BusSpeedStore.save(applicationContext, force = true)
        TerminusWaitStore.save(applicationContext)
        binding.map.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        binding.map.onDetach()
        offlineMapSource?.dispose()
        offlineMapSource = null
        super.onDestroy()
    }

    internal companion object {
        const val TAG = "MatoLiveBus"
        const val JOURNEY_STORE = "active_journey"
        const val MAP_LATITUDE = "map_latitude"
        const val MAP_LONGITUDE = "map_longitude"
        const val MAP_ZOOM = "map_zoom"
        const val YOU_LATITUDE = "you_latitude"
        const val YOU_LONGITUDE = "you_longitude"
        const val OPEN_TRIP = "open_trip"
        const val GOING_TO = "going_to"
        const val GOING_LATITUDE = "going_latitude"
        const val GOING_LONGITUDE = "going_longitude"
        const val STARTING_FROM = "starting_from"
        const val START_LATITUDE = "start_latitude"
        const val START_LONGITUDE = "start_longitude"
        const val TRAVEL_TIME = "travel_time"
        const val TRAVEL_ARRIVE_BY = "travel_arrive_by"
        const val HINTS_SEEN = "hints_seen"
        const val COURSE_HINT_SEEN = "course_hint_seen"
    }
}
