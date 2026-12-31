package it.mato.livebus

import androidx.core.view.isVisible
import android.widget.CompoundButton
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** The list of trips to pick from and the radar beside it: what is in them, and the way in and out of a trip. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TripTest {
    @get:Rule val screens = Screens()

    private val board = TransitStop("s", "Campo", 45.07, 7.68)
    private val exit = TransitStop("x", "Nord", 45.09, 7.68)
    private val home = 45.09 to 7.68

    @Before fun startAfresh() {
        RuntimeEnvironment.getApplication().getSharedPreferences(MainActivity.JOURNEY_STORE, 0).edit().clear()
            .putBoolean(MainActivity.HINTS_SEEN, true).commit()
    }

    private fun pattern(line: String) = TransitPattern("p$line", "${line}U", line, "Nord", "0", emptySet(), listOf(board, exit))
    private fun bus(id: String, line: String) = LiveVehicle(id, "${line}U", null, 45.07, 7.68, null, System.currentTimeMillis() / 1000)
    private fun ride(id: String, line: String, eta: Float, total: Float, walk: Float = 120f, after: Float = 0f, leg: JourneyLeg? = null) =
        JourneyChoice(pattern(line), bus(id, line), board, 0, exit, 0f, walk, 1, after, home.first, home.second,
            boardingEtaSeconds = eta, estimatedTotalSeconds = total, secondLeg = leg)
    private fun trip(id: String, line: String, eta: Float, total: Float, walk: Float = 120f) = Trip(bus = ride(id, line, eta, total, walk))

    /** A screen with two rides listed; walking there takes about 37 minutes. */
    private fun listed(vararg rides: Trip = arrayOf(trip("a", "4", 400f, 900f), trip("b", "9", 700f, 1_300f))): MainActivity {
        val activity = screens.build().setup().get()
        activity.binding.destinationInput.setText("Casa", false)
        activity.showTrips("Casa", home, rides.toList(), SystemClock.elapsedRealtime())
        shadowOf(android.os.Looper.getMainLooper()).idle()
        return activity
    }
    private fun MainActivity.row(index: Int): View = binding.tripList.getChildAt(index)
    private fun View.text(id: Int) = findViewById<TextView>(id).text.toString()

    @Test fun theWalkStandsFirstOnlyWhenNoRideBeatsIt() {
        val quick = trip("a", "4", 100f, 900f)
        assertEquals(listOf(false, true), Trips.withWalk(listOf(quick), 1_800f, 5_400f, false).map { it.onFoot })
        assertEquals(listOf(true), Trips.withWalk(listOf(quick), 600f, 5_400f, false).map { it.onFoot })
        assertEquals("kept for someone who would rather not walk", listOf(true, false),
            Trips.withWalk(listOf(quick), 600f, 5_400f, false, keepSlower = true).map { it.onFoot })
        assertEquals(1, Trips.withWalk(listOf(quick), 9_000f, 5_400f, false).size)
        assertTrue(Trips.withWalk(emptyList(), 9_000f, 5_400f, false).single().onFoot)
        // For later, the wait for it is time of one's own.
        val later = trip("b", "4", 7_000f, 7_500f)
        assertFalse(Trips.withWalk(listOf(later), 1_800f, 5_400f, ahead = true).first().onFoot)
    }

    @Test fun aChangeForNothingIsNotListed() {
        val leg = JourneyLeg(pattern("9"), bus("b", "9"), board, exit, 1, boardingEtaSeconds = 700f)
        val changing = Trip(bus = ride("a", "67", 200f, 1_300f, walk = 60f, leg = leg))
        val direct = trip("b", "9", 700f, 1_320f)
        assertEquals(listOf(direct), Trips.withoutDetours(listOf(changing, direct)))
        // Sooner, or with far less walking, a change is worth it; so is one that leaves later.
        val slow = trip("c", "9", 700f, 1_500f)
        assertEquals(2, Trips.withoutDetours(listOf(changing, slow)).size)
        assertEquals(2, Trips.withoutDetours(listOf(changing, trip("d", "9", 700f, 1_320f, walk = 400f))).size)
        assertEquals(2, Trips.withoutDetours(listOf(Trip(bus = ride("a", "67", 900f, 1_300f, leg = leg)), direct)).size)
    }

    @Test fun aBusToTheLineAlreadyAtHandIsNotListed() {
        fun via(line: String, eta: Float, total: Float) = Trip(bus = ride("a", "67", eta, total,
            leg = JourneyLeg(pattern(line), bus("later", line), board, exit, 1, boardingEtaSeconds = eta + 300f)))
        val direct = trip("b", "4", 300f, 1_200f)
        // Sets off two minutes later to arrive eight minutes later, on the same line.
        assertEquals(listOf(direct), Trips.withoutDetours(listOf(direct, via("4", 420f, 1_680f))))
        // Another line is another way to go, and half an hour later is a choice of its own.
        assertEquals(2, Trips.withoutDetours(listOf(direct, via("9", 420f, 1_680f))).size)
        assertEquals(2, Trips.withoutDetours(listOf(direct, via("4", 2_100f, 3_400f))).size)
    }

    @Test fun aRideWithoutAChangeGoesFirstWhenItGetsThereAtTheSameTime() {
        val leg = JourneyLeg(pattern("18"), bus("b", "18"), board, exit, 1, boardingEtaSeconds = 1_800f)
        val changing = Trip(bus = ride("a", "33", 500f, 3_000f, walk = 60f, leg = leg))
        val direct = trip("b", "18", 1_800f, 3_020f, walk = 500f)
        assertEquals(listOf(direct, changing), Trips.simplerFirst(listOf(changing, direct)))
        // Not when it is later, leaves earlier, or takes a lot more walking.
        for (other in listOf(trip("c", "18", 1_800f, 3_300f, walk = 500f), trip("d", "18", 450f, 3_000f, walk = 300f),
            trip("e", "18", 1_800f, 3_000f, walk = 900f))) {
            assertEquals(listOf(changing, other), Trips.simplerFirst(listOf(changing, other)))
        }
    }

    @Test fun onlyAClearAdvantageGetsATag() {
        val fast = trip("a", "4", 100f, 900f, walk = 600f)
        val easy = trip("b", "9", 100f, 1_500f, walk = 100f)
        assertEquals(listOf(TripTag.FASTEST, TripTag.LEAST_WALKING, null), Trips.tags(listOf(fast, easy, Trip()), 2_000f))
        assertEquals(listOf(null, null), Trips.tags(listOf(fast, trip("c", "4", 100f, 920f, walk = 590f)), 2_000f))
        assertEquals("quicker on foot", null, Trips.tags(listOf(Trip(), fast, easy), 500f)[1])
    }

    @Test fun aTripIsItsWalksAndLinesInOrder() {
        val leg = JourneyLeg(pattern("15"), bus("second", "15"), board, exit, 1, boardingEtaSeconds = 900f)
        val legs = Trip(bus = ride("a", "58/", 400f, 1_500f, walk = 200f, after = 90f, leg = leg)).legs()
        assertEquals(listOf(null, "58/", "15", null), legs.map { it.line })
        assertEquals(listOf(StepKind.WALK, StepKind.BUS, StepKind.BUS, StepKind.WALK), legs.map { it.kind })
    }

    @Test fun theSameRideIsKnownInANewPlanAndALostOneToo() {
        assertTrue(trip("a", "4", 400f, 900f).sameRide(trip("a", "4", 380f, 880f)))
        assertFalse(trip("a", "4", 400f, 900f).sameRide(trip("b", "4", 400f, 900f)))
        assertTrue(Trip().sameRide(Trip()))
        assertFalse(trip("a", "4", 400f, 900f).moved(60f).lost)
        assertTrue(trip("a", "4", 400f, 900f).moved(500f).lost)
    }

    @Test fun aSearchOpensOnTheListAndBackLeadsToIt() {
        val activity = listed()
        val binding = activity.binding
        assertEquals(PanelView.TRIPS, activity.panelView)
        assertEquals("two rides and the walk", 3, binding.tripList.childCount)
        assertEquals(View.VISIBLE, binding.panelTabs.visibility)
        assertEquals(View.GONE, binding.stepsPart.visibility)
        assertTrue(activity.row(2).contentDescription.contains(activity.getString(R.string.trip_on_foot)))

        activity.row(1).performClick()
        assertEquals("b", activity.journeyChoice!!.vehicle.id)
        assertEquals(View.VISIBLE, binding.stepsPart.visibility)
        assertEquals(View.GONE, binding.tripList.visibility)
        assertEquals(View.VISIBLE, binding.tripBackButton.visibility)

        activity.onBackPressedDispatcher.onBackPressed()
        assertEquals(PanelView.TRIPS, activity.panelView)
        assertEquals("the best is on the map again", "a", activity.journeyChoice!!.vehicle.id)
        activity.row(2).performClick()
        assertTrue(activity.walkingMode)
        binding.tripBackButton.performClick()
        assertFalse(activity.walkingMode)

        activity.onBackPressedDispatcher.onBackPressed()
        assertEquals(View.GONE, binding.journeyCard.visibility)
        assertTrue(activity.trips.isEmpty())
    }

    @Test fun aRowSaysHowLongFromSettingOffAndWhen() {
        val activity = listed()
        val first = activity.trips.first()
        assertTrue(first.leaveInMinutes() > 0)
        assertEquals(activity.getString(R.string.trip_minutes, ceilMinutes(900f - first.leaveInMinutes() * 60f)),
            activity.row(0).text(R.id.tripMinutes))
        val times = activity.row(0).text(R.id.tripTimes)
        assertTrue(times, times.startsWith(activity.getString(R.string.trip_leave_in, first.leaveInMinutes())))
        assertTrue(times, times.endsWith(activity.getString(R.string.trip_live)))
        // The steps go by the same count.
        activity.row(0).performClick()
        assertEquals(activity.getString(R.string.transit_summary, ceilMinutes(activity.trips.first().travelSeconds())),
            activity.binding.journeyTitle.text.toString())
    }

    @Test fun aTripThatCanNoLongerBeMadeLeavesTheListAndAsksForANewPlan() {
        val activity = listed()
        activity.tripsAsOf = SystemClock.elapsedRealtime() - 450_000
        activity.journeyTimesAsOf = activity.tripsAsOf
        assertTrue(activity.updateJourneyTimes())
        assertEquals(listOf("b", null), activity.trips.map { it.bus?.vehicle?.id })
        assertEquals(2, activity.binding.tripList.childCount)
    }

    @Test fun anOpenTripStaysOpenThroughANewPlan() {
        val activity = listed()
        activity.row(1).performClick()
        activity.showTrips("Casa", home, listOf(trip("c", "4", 300f, 800f), trip("b", "9", 650f, 1_250f)),
            SystemClock.elapsedRealtime())
        assertEquals("b", activity.journeyChoice!!.vehicle.id)
        assertEquals(PanelView.STEPS, activity.panelView)
        activity.showTrips("Casa", home, listOf(trip("c", "4", 300f, 800f)), SystemClock.elapsedRealtime())
        assertEquals("still being read, though gone from the plan", PanelView.STEPS, activity.panelView)
        assertEquals("b", activity.journeyChoice!!.vehicle.id)
        assertEquals(activity.getString(R.string.trip_gone), activity.binding.tripNote.text.toString())
        activity.onBackPressedDispatcher.onBackPressed()
        assertEquals(PanelView.TRIPS, activity.panelView)
    }

    @Test fun withNoRideTheListIsTheWalkAndSaysWhy() {
        val activity = screens.build().setup().get()
        activity.showWalkingOnly("Casa", home, R.string.walk_feed_unavailable, MessageAction(R.string.retry) {})
        val binding = activity.binding
        assertEquals(1, binding.tripList.childCount)
        assertEquals(activity.getString(R.string.walk_feed_unavailable), binding.tripNote.text.toString())
        assertEquals(View.VISIBLE, binding.locationSettingsButton.visibility)
        activity.row(0).performClick()
        assertEquals(View.GONE, binding.locationSettingsButton.visibility)
        binding.tripBackButton.performClick()
        assertEquals("trying again is still on offer", View.VISIBLE, binding.locationSettingsButton.visibility)
    }

    private fun radar(activity: MainActivity) {
        activity.liveVehicles = listOf(bus("a", "4"), bus("z", "77"))
        activity.radarBuses = listOf(RadarBus(ride("a", "4", 400f, 900f), 1_500f, first = true))
        activity.radarAt = SystemClock.elapsedRealtime()
    }

    @Test fun theRadarShowsOnlyItsBusesAndOpensThem() {
        val activity = listed()
        activity.binding.panelTabs.getTabAt(1)!!.select()
        activity.radarJob?.cancel()
        assertEquals(PanelView.RADAR, activity.panelView)
        assertEquals(View.VISIBLE, activity.binding.radarPart.visibility)
        radar(activity)
        assertEquals(listOf("a"), activity.visibleVehicles().map { it.id })

        activity.openRadarBus("a")
        assertEquals(PanelView.STEPS, activity.panelView)
        assertEquals("a", activity.journeyChoice!!.vehicle.id)
        activity.onBackPressedDispatcher.onBackPressed()
        assertEquals("back where it was picked", PanelView.RADAR, activity.panelView)
    }

    @Test fun theTabLastUsedIsRemembered() {
        assertEquals(PanelView.TRIPS, listed().panelView)
        listed().binding.panelTabs.getTabAt(1)!!.select()
        val again = listed()
        assertEquals(PanelView.RADAR, again.panelView)
        assertEquals(1, again.binding.panelTabs.selectedTabPosition)
    }

    @Test fun theSideMenuSwitchesTheRadarOnAndOff() {
        val activity = listed()
        val item = activity.binding.sideMenu.menu.findItem(R.id.menuRadar)
        fun on() = (item.actionView as CompoundButton).isChecked
        assertFalse(on())
        activity.binding.sideMenu.menu.performIdentifierAction(R.id.menuRadar, 0)
        activity.radarJob?.cancel()
        assertEquals(PanelView.RADAR, activity.panelView)
        assertEquals(1, activity.binding.panelTabs.selectedTabPosition)
        assertTrue(on())
        activity.binding.sideMenu.menu.performIdentifierAction(R.id.menuRadar, 0)
        assertEquals(PanelView.TRIPS, activity.panelView)
        assertFalse(on())
    }

    @Test fun onBoardThePanelShowsTheRideInsteadOfOtherWays() {
        val activity = listed()
        AlertPreferences.save(activity, BusAlert("4", "4U", "p", "End", "a", "s", "Via Roma", home.first, home.second,
            destination = AlertPlace("Casa", home.first, home.second), exitStopId = "x",
            exit = AlertPlace("Lingotto", home.first, home.second)))
        AlertPreferences.saveStage(activity, AlertStage.RIDING, "a")
        activity.followRide()
        assertTrue(activity.rideShown)
        assertFalse(activity.binding.journeyChoices.isVisible)
        assertFalse(activity.binding.lessWalkingSwitch.isVisible)
        assertEquals(0, activity.binding.tripList.childCount.takeIf { activity.binding.tripList.isShown } ?: 0)
        assertTrue(activity.binding.sharedDirections.text.toString().contains("Lingotto"))
        activity.showTrips("Casa", home, listOf(trip("c", "4", 300f, 800f)), SystemClock.elapsedRealtime())
        assertTrue("a new plan does not take its place", activity.rideShown)
        assertTrue(activity.trips.isEmpty())
        AlertPreferences.clear(activity)
    }

    @Test fun aTripOpenWhenTheScreenWasRebuiltOpensAgain() {
        val activity = listed()
        activity.tripToReopen = activity.trips[1].signature()
        activity.showTrips("Casa", home, activity.trips.filter { !it.onFoot }, SystemClock.elapsedRealtime())
        assertEquals(PanelView.STEPS, activity.panelView)
        assertEquals("b", activity.journeyChoice!!.vehicle.id)
    }
}
