package it.mato.livebus

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetBehavior
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.Marker
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** What the journey panel and the map keep to while the rider picks, waits, or comes in from another app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class JourneyPanelTest {
    @get:Rule val screens = Screens()

    private val app get() = RuntimeEnvironment.getApplication()
    private val board = TransitStop("s", "Campo", 45.07, 7.68)
    private val other = TransitStop("o", "Altra", 45.071, 7.68)
    private val exit = TransitStop("x", "Nord", 45.09, 7.68)
    private val home = 45.09 to 7.68

    @Before fun seenTheTips() {
        app.getSharedPreferences(MainActivity.JOURNEY_STORE, 0).edit().putBoolean(MainActivity.HINTS_SEEN, true).commit()
        AlertPreferences.clear(app)
    }

    private fun screen() = screens.build().setup().get()
    private fun pattern(line: String, from: TransitStop = board) =
        TransitPattern("p$line", "${line}U", line, "Nord", "0", emptySet(), listOf(from, exit))
    private fun bus(id: String, line: String) = LiveVehicle(id, "${line}U", null, 45.07, 7.68, null, System.currentTimeMillis() / 1000)
    private fun ride(id: String, line: String, eta: Float, total: Float, from: TransitStop = board, leg: JourneyLeg? = null) =
        JourneyChoice(pattern(line, from), bus(id, line), from, 0, exit, 0f, 60f, 1, 0f, home.first, home.second,
            boardingEtaSeconds = eta, estimatedTotalSeconds = total, secondLeg = leg)
    private fun option(ride: JourneyChoice, reason: OptionReason = OptionReason.BEST) =
        JourneyOption(reason, ride, null, ride.estimatedTotalSeconds, 60f, ride.estimatedTotalSeconds)

    @Test fun anOptionPickedByNameIsShownEvenWhenWalkingIsQuicker() {
        val activity = screen()
        // The walk takes about 37 minutes: quicker than the second option, not than the first.
        activity.travelTime = TravelTime(TrainIndex.now().plusDays(1), false)
        activity.plannedFrom = activity.travelTime!!.at
        val quick = ride("a", "4", 200f, 900f)
        val slow = ride("b", "9", 200f, 6_000f)
        activity.showLaterOptions("Casa", home, listOf(option(quick), option(slow, OptionReason.LEAST_WALKING)))
        assertFalse(activity.walkingMode)
        assertEquals(2, activity.binding.journeyOptions.childCount)

        activity.binding.journeyOptions.getChildAt(1).performClick()
        assertFalse("the ride asked for stays", activity.walkingMode)
        assertEquals("b", activity.journeyChoice!!.vehicle.id)
        assertEquals(1, activity.selectedOption)
        // On foot there is nothing to pick among.
        activity.selectWalkingMode(frame = false)
        assertEquals(View.GONE, activity.binding.journeyOptions.visibility)
    }

    @Test fun aLaterRideIsNotBeatenByTheWaitForIt() {
        val activity = screen()
        activity.travelTime = TravelTime(TrainIndex.now().plusDays(1), true)
        activity.plannedFrom = activity.travelTime!!.at.minusHours(2)
        // Counted from two hours before; the ride itself takes ten minutes.
        activity.showLaterOptions("Casa", home, listOf(option(ride("a", "4", 6_600f, 7_200f))))
        assertFalse(activity.walkingIsFaster)
        assertFalse(activity.walkingMode)
    }

    @Test fun nobodyIsSentOnAWalkOfHours() {
        val activity = screen()
        assertTrue(activity.worthTaking(8 * 3_600f, 2 * 3_600f))
        activity.currentLocation = GeoPoint(45.0, 7.5)
        activity.displayJourney("Lontano", 45.2 to 7.8, ride("a", "4", 60f, 90_000f), null, frame = false)
        assertTrue(activity.walkingIsFaster)
        assertFalse(activity.walkingMode)
    }

    @Test fun theNextBusOfTheLineIsKnownWithTheJourney() {
        val activity = screen()
        activity.trackedAt = SystemClock.elapsedRealtime()
        activity.trackedFleet = listOf(
            TrackedVehicle(bus("a", "4"), pattern("4"), -1, floatArrayOf(60f, 500f)),
            TrackedVehicle(bus("next", "4"), pattern("4"), -1, floatArrayOf(1_200f, 1_700f)),
            TrackedVehicle(bus("nine", "9"), pattern("9"), -1, floatArrayOf(700f, 1_100f)))
        activity.displayJourney("Casa", home, ride("a", "4", 60f, 500f), null, frame = false)
        assertEquals(listOf("next"), activity.laterBuses.map { it.vehicleId })
        // Another line has other buses behind it.
        activity.displayJourney("Casa", home, ride("nine", "9", 700f, 1_100f), null, frame = false)
        assertTrue(activity.laterBuses.isEmpty())
    }

    @Test fun aReminderIsForOneStopAndOnlyWhileRidingFromHere() {
        val activity = screen()
        activity.displayJourney("Casa", home, ride("a", "4", 1_200f, 1_700f), null, frame = false)
        AlertPreferences.save(app, activity.alertForJourney()!!)
        assertTrue(activity.isAlertActive())
        activity.customStart = CustomStart("Altrove", GeoPoint(45.0, 7.6))
        assertFalse(activity.isAlertActive())
        activity.customStart = null
        activity.walkingMode = true
        assertFalse(activity.isAlertActive())
        activity.updateReminderPill()
        assertEquals("the pill stands in for the row", View.VISIBLE, activity.binding.reminderPill.visibility)
        activity.displayJourney("Casa", home, ride("a", "4", 1_200f, 1_700f, from = other), null, frame = false)
        assertFalse("same line, another stop", activity.isAlertActive())
    }

    @Test fun aBusToChangeToThatVanishesIsPlannedAroundAfterAFewLooks() {
        val activity = screen()
        val leg = JourneyLeg(pattern("9"), bus("second", "9"), board, exit, 1, boardingEtaSeconds = 900f)
        activity.displayJourney("Casa", home, ride("first", "4", 1_200f, 1_700f, leg = leg), null, frame = false)
        val train = TrainStop("t", "T", 45.0, 7.0, 36_000, 36_000)
        repeat(2) { assertFalse(activity.lookFor("first")) }
        assertTrue(activity.lookFor("first"))

        // A bus after a train counts the same, though the train comes first.
        val mixed = MixedJourney(ride("only", "4", 1_200f, 1_700f), ScheduledTrainJourney("M1", TrainIndex.METRO, "B", train,
            train, listOf(train, train), 0, 1, 60f, 0f, 600f, 36_000, 36_600), false, 1_700f)
        activity.displayJourney("Casa", home, null, null, mixed, frame = false)
        assertFalse(activity.lookFor("only"))
        repeat(2) { assertFalse(activity.lookFor("someone")) }
        assertTrue(activity.lookFor("someone"))
    }

    /** Whether the bus changed to has been missing long enough for a new plan when only [id] is on the road. */
    private fun MainActivity.lookFor(id: String): Boolean = activeBusNeedsReplan(listOf(bus(id, "4"))) && missingConnectionRefreshes >= 3

    @Test fun anAutomaticPlanDoesNotTouchWhatIsBeingTyped() {
        val activity = screen()
        activity.plannedDestination = "Casa" to home
        activity.binding.destinationInput.setText("Porta N", false)
        assertFalse(activity.requestAutomaticReplan())
        activity.binding.destinationInput.setText("", false)
        assertFalse(activity.requestAutomaticReplan())
        assertFalse(activity.automaticReplanPending)
        assertNull(activity.planningJob)
        activity.binding.destinationInput.setText("Casa", false)
        assertTrue(activity.requestAutomaticReplan())
        assertEquals(activity.getString(R.string.bus_passed_replanning), activity.binding.sharedDirections.text.toString())
    }

    @Test fun aRequestFromAnotherAppIsForNowAndFromHere() {
        val controller = screens.build().setup()
        val activity = controller.get()
        activity.travelTime = TravelTime(TrainIndex.now().plusDays(1), true)
        activity.customStart = CustomStart("Altrove", GeoPoint(45.0, 7.6))
        controller.newIntent(Intent(Intent.ACTION_VIEW, Uri.parse("geo:45.07031,7.6869")))
        assertEquals(45.07031, activity.directDestination!!.latitude, 1e-9)
        assertNull(activity.travelTime)
        assertNull(activity.customStart)
        assertEquals(activity.getString(R.string.when_now), activity.binding.whenChip.text.toString())
    }

    @Test fun theDestinationIsRememberedAndNotTheNextSearch() {
        val controller = screens.build().setup()
        val activity = controller.get()
        activity.displayJourney("Casa", home, ride("a", "4", 200f, 900f), null, frame = false)
        activity.plannedDestination = "Casa" to home
        activity.rideAnywayTo = GeoPoint(home.first, home.second)
        activity.binding.destinationInput.setText("Por", false)
        val state = Bundle()
        controller.saveInstanceState(state)
        assertEquals("Casa", state.getString(MainActivity.GOING_TO))
        assertTrue(state.getBoolean(MainActivity.RIDE_ANYWAY))
    }

    @Test fun theNextPanelDoesNotOpenAsIfPulledUp() {
        val activity = screen()
        activity.displayJourney("Casa", home, ride("a", "4", 200f, 900f), null, frame = false)
        activity.sheetPulled = true
        activity.closeJourney()
        assertFalse(activity.sheetPulled)
    }

    @Test fun aStopTappedAgainPutsItsBubbleAway() {
        val activity = screen()
        activity.toggleStopArrivals(board, 4)
        assertEquals(board, activity.openStop)
        activity.toggleStopArrivals(board, 4)
        assertNull(activity.openStop)
        // A question about a spot takes the place of a bubble, rather than standing on it.
        activity.toggleStopArrivals(board, 4)
        activity.askAboutMapPoint(GeoPoint(45.08, 7.69), "Bar dell'Angolo")
        assertNull(activity.openStop)
        assertEquals("Bar dell'Angolo", activity.askedSpot!!.title)
    }

    @Test fun aBubbleFollowsItsMarkerThroughARedraw() {
        val activity = screen()
        activity.customStart = CustomStart("Altrove", GeoPoint(45.0, 7.6))
        activity.renderVehicles()
        fun start() = activity.binding.map.overlays.filterIsInstance<Marker>().single { it.title == "Altrove" }
        start().showInfoWindow()
        activity.renderVehicles()
        assertTrue(activity.markerBubble.isOpen)
        assertTrue(activity.markerBubble.marker === start())
        activity.customStart = null
        activity.renderVehicles()
        assertFalse("its marker is gone", activity.markerBubble.isOpen)
    }

    @Test fun aMessagePushedAsideComesBack() {
        val activity = screen()
        val done = activity.showLingering { activity.snackbar("Update", com.google.android.material.snackbar.Snackbar.LENGTH_INDEFINITE) }
        shadowOf(Looper.getMainLooper()).idle()
        val passing = activity.snackbar("Saved", com.google.android.material.snackbar.Snackbar.LENGTH_SHORT)
        passing.show()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        passing.dismiss()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertTrue(activity.lingeringShown)
        done()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertFalse(activity.lingeringShown)
    }

    @Test @Config(qualifiers = "w800dp-h400dp") fun besideTheMapThePanelLeavesTheControlsAlone() {
        val activity = screen()
        assertTrue(activity.panelsBesideMap())
        activity.displayJourney("Casa", home, ride("a", "4", 200f, 900f), null, frame = false)
        activity.journeySheet.state = BottomSheetBehavior.STATE_EXPANDED
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertEquals(View.VISIBLE, activity.binding.locationButton.visibility)
        assertNull(activity.snackbar("Saved", 0).anchorView)
    }
}
