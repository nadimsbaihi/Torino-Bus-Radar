package it.mato.livebus

import android.os.Looper
import android.os.SystemClock
import android.view.View
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.util.GeoPoint
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.time.format.DateTimeFormatter

/** "Leave now" when no live bus will do: the timetable stands in, says why, and gives way again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TimetableFallbackTest {
    @get:Rule val screens = Screens()

    private val app get() = RuntimeEnvironment.getApplication() as MatoApplication
    private val depot = TransitStop("z", "Lingotto", 45.0500, 7.6700)
    private val board = TransitStop("a", "Porta Nuova", 45.0632, 7.6785)
    private val middle = TransitStop("m", "Statuto", 45.0770, 7.6690)
    private val exit = TransitStop("b", "Svizzera", 45.0900, 7.6600)
    private val nine = TransitPattern("9:0", "9U", "9", "Stampalia", "0", setOf("t9"), listOf(depot, board, middle, exit))
    private val far = TransitPattern("5:0", "5U", "5", "Orbassano", "0", setOf("t5"),
        listOf(TransitStop("f", "F", 45.0100, 7.5500), TransitStop("g", "G", 45.0050, 7.5400)))

    /** A 9 every ten minutes, day and night, whatever day this runs. */
    private fun everyTenMinutes(): BusTimetable {
        val today = TrainIndex.now().toLocalDate()
        val days = (-1L..1L).joinToString(",") { "\"${today.plusDays(it).format(DateTimeFormatter.BASIC_ISO_DATE)}\"" }
        return BusTimetable.parse("""{"version":1,"services":[[$days]],
            "patterns":{"9:0":[[[300,600,600],{"0":[${(0 until 86_400 step 600).joinToString(",")}]}]]}}""")
    }

    private fun <T> index(type: Class<T>, content: List<Any>): T = type.getDeclaredConstructor(List::class.java)
        .apply { isAccessible = true }.newInstance(content)

    private fun field(name: String) = MatoApplication::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Before fun ownTimetables() {
        app.getSharedPreferences(MainActivity.JOURNEY_STORE, 0).edit().putBoolean(MainActivity.HINTS_SEEN, true).commit()
        AlertPreferences.clear(app)
        GttRepository.shared.reset()
        // An earlier test's screen, closed in the middle of a fetch, never lets go of these: its looper is gone.
        for (lock in listOf("refreshLock", "alertsLock")) GttRepository::class.java.getDeclaredField(lock)
            .apply { isAccessible = true }.set(GttRepository.shared, Mutex())
        field("transit").set(app, index(TransitIndex::class.java, listOf(nine, far)))
        field("trains").set(app, index(TrainIndex::class.java, emptyList()))
    }

    @After fun forgetTheBuses() = GttRepository.shared.reset()

    private fun live(id: String, pattern: TransitPattern, at: TransitStop) = LiveVehicle(id, pattern.routeId,
        pattern.tripIds.first(), at.latitude, at.longitude, null, System.currentTimeMillis() / 1000)

    /** Has the repository answer with [vehicles] instead of failing, as it does without a network. */
    private fun feed(vehicles: List<LiveVehicle>) {
        val fetched = Class.forName("it.mato.livebus.GttRepository\$Fetched").declaredConstructors.first()
            .apply { isAccessible = true }.newInstance(vehicles, SystemClock.elapsedRealtime())
        GttRepository::class.java.getDeclaredField("cachedVehicles").apply { isAccessible = true }
            .set(GttRepository.shared, fetched)
    }

    private fun plan(): MainActivity {
        val activity = screens.build().setup().get()
        activity.customStart = CustomStart("Porta Nuova", GeoPoint(45.0625, 7.6780))
        activity.binding.destinationInput.setText("45.09030, 7.65920", false)
        activity.findDestinationRoute()
        val job = MainActivity::class.java.getDeclaredField("planningJob").apply { isAccessible = true }.get(activity) as Job
        val end = System.nanoTime() + 60_000_000_000L
        while (job.isActive && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertFalse("still planning", job.isActive)
        return activity
    }

    private fun rideStep(activity: MainActivity) = activity.transitGuide!!.steps.first { it.kind == StepKind.BUS }.detail

    @Test fun withTheFeedDownTheTimetableStandsInAndSaysSo() {
        field("busTimes").set(app, everyTenMinutes())
        val activity = plan()

        assertTrue(activity.journeyChoice!!.scheduled)
        assertFalse(activity.walkingMode)
        assertEquals(View.VISIBLE, activity.binding.journeyNotice.visibility)
        assertEquals(activity.getString(R.string.timetable_feed_down), activity.binding.journeyNotice.text.toString())
        assertTrue(activity.binding.sharedDirections.text.contains("From the timetable"))
        // Due five past every ten minutes, and it stays that while the clock runs.
        val due = rideStep(activity)!!
        assertTrue(due, Regex("~\\d\\d:\\d5$").containsMatchIn(due))
        repeat(5) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(7_300))
            activity.updateJourneyTimes(emptyList())
            assertEquals(due, rideStep(activity))
        }
        // No feed will ever list its bus, and that is no reason to plan again; positions coming back is.
        repeat(5) { assertFalse(activity.activeBusNeedsReplan(emptyList())) }
        assertTrue(activity.liveBusTakesOver(emptyList()))
        // On foot the notice is not about anything on screen.
        activity.showWalk(activity.plannedDestination!!.second, frame = false)
        assertEquals(View.GONE, activity.binding.journeyNotice.visibility)
    }

    @Test fun withoutALiveBusThatFitsItSaysThatInstead() {
        field("busTimes").set(app, everyTenMinutes())
        feed(listOf(live("1200U", far, far.stops.first())))
        val activity = plan()

        assertTrue(activity.journeyChoice!!.scheduled)
        assertEquals(activity.getString(R.string.timetable_no_match), activity.binding.journeyNotice.text.toString())
        fun run(boardingEta: Float) = TrackedVehicle(live("3379U", nine, depot), nine, 0,
            floatArrayOf(0f, boardingEta, boardingEta + 600, boardingEta + 1_200))
        assertFalse(activity.liveBusTakesOver(emptyList()))
        assertFalse("gone before the rider is at the stop", activity.liveBusTakesOver(listOf(run(5f))))
        assertFalse("the walk is quicker by far", activity.liveBusTakesOver(listOf(run(9_000f))))
        assertTrue(activity.liveBusTakesOver(listOf(run(400f))))
    }

    @Test fun aLiveBusThatFitsLeavesTheTimetableUnread() {
        feed(listOf(live("3379U", nine, depot)))
        val activity = plan()

        assertEquals("3379U", activity.journeyChoice!!.vehicle.id)
        assertFalse(activity.ridesByTimetable)
        assertFalse(activity.liveBusTakesOver(emptyList()))
        assertEquals(View.GONE, activity.binding.journeyNotice.visibility)
        assertNull("bus_times.json was read for nothing", field("busTimes").get(app))
    }

    @Test fun whenTheTimetableHasNothingEitherTheWalkSaysWhy() {
        field("busTimes").set(app, BusTimetable.parse(
            """{"version":1,"services":[["20200101"]],"patterns":{"9:0":[[[300,600,600],{"0":[28800]}]]}}"""))
        val activity = plan()

        assertNull(activity.journeyChoice)
        assertTrue(activity.walkingMode)
        assertEquals(R.string.walk_feed_unavailable, activity.walkingOnlyReason)
        assertEquals(View.GONE, activity.binding.journeyNotice.visibility)
    }

    @Test fun aReminderForSuchARideGoesByTheClockAndNotAfterABus() {
        field("busTimes").set(app, everyTenMinutes())
        val activity = plan()
        activity.customStart = null
        val ride = activity.journeyChoice!!.copy(boardingEtaSeconds = 1_500f, estimatedTotalSeconds = 2_800f,
            walkingMetres = 120f, destinationWalkMetres = 120f)
        activity.displayJourney("Casa", 45.0903 to 7.6592, ride, null, frame = false)
        activity.journeyTimesAsOf = SystemClock.elapsedRealtime()

        val alert = activity.alertForJourney()!!
        assertNull(alert.vehicleId)
        assertTrue(alert.isScheduled)
        assertFalse(alert.isRail)
        assertEquals(1_500f, (alert.departsAt - System.currentTimeMillis()) / 1000f, 5f)
        assertEquals(1_200_000f, (alert.arrivesAt - alert.departsAt).toFloat(), 1_000f)
        AlertPreferences.save(app, alert)
        assertTrue(activity.isAlertActive())

        // The live bus that takes its place is not what that reminder watches, and can have its own.
        val bus = ride.copy(vehicle = live("3379U", nine, depot))
        activity.displayJourney("Casa", 45.0903 to 7.6592, bus, null, frame = false)
        assertFalse(activity.isAlertActive())
        assertNotNull(activity.alertForJourney()!!.vehicleId)
        assertFalse(activity.alertForJourney()!!.isScheduled)
    }

    @Test fun aRunThatIsTooSoonIsRemindedOfByTheLiveBusBehindIt() {
        val activity = screens.build().setup().get()
        val ride = JourneyChoice(nine, live("timetable-7", nine, depot), board, 1, exit, 0f, 120f, 2, 120f,
            45.0903, 7.6592, boardingEtaSeconds = 100f, estimatedTotalSeconds = 1_400f)
        activity.trackedAt = SystemClock.elapsedRealtime()
        activity.trackedFleet = listOf(TrackedVehicle(live("3379U", nine, depot), nine, 0, floatArrayOf(0f, 1_500f, 2_100f, 2_700f)))
        activity.displayJourney("Casa", 45.0903 to 7.6592, ride, null, frame = false)

        val alert = activity.alertForJourney()!!
        assertEquals("3379U", alert.vehicleId)
        assertFalse(alert.isScheduled)
        AlertPreferences.save(app, alert)
        assertTrue(activity.isAlertActive())
    }
}
