package it.mato.livebus

import android.os.Bundle
import android.view.View
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.util.GeoPoint
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.LocalDateTime

/** Journeys for another time: set off at one, or be there by one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PlanLaterTest {
    @get:Rule val screens = Screens()

    private val now = LocalDateTime.of(2026, 9, 24, 7, 0)

    private fun clock(hour: Int, minute: Int) = hour * 3600 + minute * 60

    /** A metro from a to b in 20 minutes at each of [departures], on [date]. */
    private fun metro(vararg departures: Int, date: String = "20260924"): TrainIndex {
        val trips = departures.map { at ->
            TrainIndex.TrainTrip("M1", TrainIndex.METRO, "B", setOf(date), listOf(
                TrainStop("a", "A", 45.0, 7.0, at, at), TrainStop("b", "B", 45.1, 7.0, at + 1200, at + 1200)))
        }
        return TrainIndex::class.java.getDeclaredConstructor(List::class.java)
            .apply { isAccessible = true }.newInstance(trips) as TrainIndex
    }

    /** A line 7 from a to b in 20 minutes, over a stop half way, at each of [departures] on [date]. */
    private fun buses(vararg departures: Int, date: String = "20260924"): Pair<TransitIndex, BusTimetable> {
        val stops = listOf(TransitStop("a", "A", 45.0, 7.0), TransitStop("m", "M", 45.05, 7.0), TransitStop("b", "B", 45.1, 7.0))
        val index = TransitIndex::class.java.getDeclaredConstructor(List::class.java).apply { isAccessible = true }
            .newInstance(listOf(TransitPattern("7:0", "7U", "7", "B", "0", setOf("t"), stops))) as TransitIndex
        return index to BusTimetable.parse("""{"version":1,"services":[["$date"]],
            "patterns":{"7:0":[[[600,600],{"0":[${departures.joinToString(",")}]}]]}}""")
    }

    private class Ride(val plan: LaterPlan) {
        private val train = plan.train.takeIf { plan.trainFirst }
        private val from = if (train != null) plan.trainFrom else plan.from
        val option get() = plan.options.firstOrNull().takeIf { train == null }
        val leave: LocalDateTime get() = from.plusSeconds(leaveOffset(option?.bus, option?.mixed, train).toLong())
        val arrive: LocalDateTime get() = from.plusSeconds((option?.totalSeconds ?: train!!.estimatedTotalSeconds).toLong())
    }

    /** Five minutes on foot at either end; null when nothing fits. */
    private fun plan(index: TrainIndex, time: TravelTime, buses: Pair<TransitIndex, BusTimetable> = buses(0, date = "20200101")) = runBlocking {
        LaterPlanner(buses.first, buses.second, index).plan(time, LaterQuery(45.0 to 7.0, 45.1 to 7.0,
            { latitude, _ -> if (latitude == 45.0) 360f else 20_000f },
            { latitude, _ -> if (latitude == 45.1) 360f else 20_000f }, null, WalkingPreference.MORE, false), now)
    }.takeIf { it.train != null || it.options.isNotEmpty() }?.let(::Ride)

    @Test fun aBusByTheTimetableLeavesInTimeForItsRun() {
        val ride = plan(metro(clock(12, 0)), TravelTime(now.withHour(8).withMinute(5), false),
            buses(clock(8, 0), clock(8, 30), clock(9, 0)))!!

        assertEquals("7", ride.option!!.bus!!.pattern.route)
        assertFalse(ride.plan.trainFirst)
        assertEquals(LocalDateTime.of(2026, 9, 24, 8, 23), ride.leave)
        assertEquals(LocalDateTime.of(2026, 9, 24, 8, 55), ride.arrive)
    }

    @Test fun arrivingByATimeTakesTheLastBusThatMakesIt() {
        val ride = plan(metro(clock(12, 0)), TravelTime(now.withHour(9), true),
            buses(clock(8, 0), clock(8, 30), clock(8, 36), clock(9, 0)))!!

        assertEquals("7", ride.option!!.bus!!.pattern.route)
        assertEquals(LocalDateTime.of(2026, 9, 24, 8, 23), ride.leave)
        assertEquals(LocalDateTime.of(2026, 9, 24, 8, 55), ride.arrive)
    }

    @Test fun theMetroWinsWhenItLetsTheRiderLeaveLater() {
        val ride = plan(metro(clock(8, 34)), TravelTime(now.withHour(9), true), buses(clock(8, 0)))!!

        assertEquals(clock(8, 34), ride.plan.train!!.departureSeconds)
        assertTrue(ride.plan.trainFirst)
        // The bus stays in hand, for when the metro turns out not to be worth taking.
        assertEquals("7", ride.plan.options.single().bus!!.pattern.route)
    }

    /** A slow bus past the door and a quick one a walk away, as [LaterPlanner] sees them. */
    @Test fun aTimeToArriveByIsKeptWhateverTheRiderPrefers() {
        // The direct 7 is always worth more than the walk to it for a rider who minds walking, but only one is in time.
        val near = listOf(TransitStop("a", "A", 45.0, 7.0), TransitStop("m", "M", 45.05, 7.0), TransitStop("b", "B", 45.1, 7.0))
        val far = listOf(TransitStop("c", "C", 45.003, 7.0), TransitStop("d", "D", 45.05, 7.01), TransitStop("e", "E", 45.0997, 7.0))
        val index = TransitIndex::class.java.getDeclaredConstructor(List::class.java).apply { isAccessible = true }
            .newInstance(listOf(TransitPattern("7:0", "7U", "7", "B", "0", setOf("t"), near),
                TransitPattern("8:0", "8U", "8", "E", "0", setOf("u"), far))) as TransitIndex
        // The 7 arrives at 9:05, the 8 at 8:50.
        val times = BusTimetable.parse("""{"version":1,"services":[["20260924"]],"patterns":{
            "7:0":[[[600,600],{"0":[${clock(8, 45)}]}]],"8:0":[[[600,600],{"0":[${clock(8, 30)}]}]]}}""")
        for (preference in WalkingPreference.entries) {
            val plan = runBlocking {
                LaterPlanner(index, times, metro(clock(23, 0))).plan(TravelTime(now.withHour(9), true), LaterQuery(
                    45.0 to 7.0, 45.1 to 7.0,
                    { latitude, _ -> when (latitude) { 45.0 -> 10f; 45.003 -> 400f; else -> 20_000f } },
                    { latitude, _ -> when (latitude) { 45.1 -> 10f; 45.0997 -> 40f; else -> 20_000f } },
                    null, preference, false), now)
            }
            assertEquals(preference.name, listOf("8"), plan.options.map { it.bus!!.pattern.route })
            assertTrue(plan.from.plusSeconds(plan.options.first().totalSeconds.toLong()) <= now.withHour(9))
        }
    }

    @Test fun theBusesOfTheSmallHoursBelongToTheDayBefore() {
        val times = buses(clock(24, 30)).second
        assertTrue(times.covers(LocalDateTime.of(2026, 9, 25, 0, 20)))
        assertFalse(times.covers(LocalDateTime.of(2026, 9, 25, 8, 0)))
        assertEquals(now.toLocalDate(), times.lastDate)
    }

    @Test fun busesOfAnotherDayAreNoAnswer() {
        val later = buses(clock(8, 30), date = "20260925")
        assertNull(plan(metro(clock(7, 5)), TravelTime(now.withHour(9), true), later))
        assertFalse(later.second.covers(now.toLocalDate()))
        assertTrue(later.second.covers(now.toLocalDate().plusDays(1)))
    }

    @Test fun aBusUnderWayIsKnownByTheStopsItHasLeft() {
        val (index, times) = buses(clock(8, 0), clock(23, 55))
        val run = times.runs(index.patterns, now.withHour(8).withMinute(12), 3600).single()
        assertEquals(1, run.progress)
        assertEquals(8 * 60f, run.arrivalSeconds!![2], 0.1f)
        // The last one of the evening is still out after midnight, on a day with no buses of its own.
        val night = times.runs(index.patterns, LocalDateTime.of(2026, 9, 25, 0, 1), 3600).single()
        assertEquals(0, night.progress)
        assertEquals(4 * 60f, night.arrivalSeconds!![1], 0.1f)
    }

    @Test fun aPatternWithOtherStopsHasNoTimes() {
        val (index, _) = buses(clock(8, 0))
        val times = BusTimetable.parse("""{"version":1,"services":[["20260924"]],"patterns":{"7:0":[[[600],{"0":[28800]}]]}}""")
        assertTrue(times.runs(index.patterns, now, 7200).isEmpty())
    }

    @Test fun theBundledBusTimesFitTheBundledLines() {
        val index = TransitIndex.load(RuntimeEnvironment.getApplication())
        val times = BusTimetable.load(RuntimeEnvironment.getApplication())
        val runs = times.runs(index.patterns, LocalDateTime.of(2026, 12, 28, 8, 0), 3600)
        assertTrue("${runs.size} runs", runs.size > 1000)
    }

    @Test fun settingOffAtATimeTakesTheNextRunAndLeavesInTimeForIt() {
        val ride = plan(metro(clock(8, 0), clock(8, 30), clock(9, 0)), TravelTime(now.withHour(8).withMinute(5), false))!!

        assertEquals(clock(8, 30), ride.plan.train!!.departureSeconds)
        // Five minutes to walk and two on the platform; no waiting at home counted in.
        assertEquals(LocalDateTime.of(2026, 9, 24, 8, 23), ride.leave)
        assertEquals(LocalDateTime.of(2026, 9, 24, 8, 55), ride.arrive)
        assertEquals(32L, java.time.Duration.between(ride.leave, ride.arrive).toMinutes())
    }

    @Test fun arrivingByATimeTakesTheLastRunThatMakesIt() {
        val index = metro(clock(8, 0), clock(8, 30), clock(8, 36), clock(9, 0))
        val ride = plan(index, TravelTime(now.withHour(9), true))!!

        // The 8:36 gets there at 9:01.
        assertEquals(clock(8, 30), ride.plan.train!!.departureSeconds)
        assertEquals(LocalDateTime.of(2026, 9, 24, 8, 23), ride.leave)
        assertEquals(LocalDateTime.of(2026, 9, 24, 8, 55), ride.arrive)
    }

    @Test fun aRunThatIsAlreadyOutOfReachIsNoAnswer() {
        // At 7:00 the 7:05 cannot be caught any more, with five minutes to walk and two to spare.
        assertNull(plan(metro(clock(7, 5)), TravelTime(now.withHour(8), true)))
        // Nor is the morning's last one an answer to "by eight tonight".
        assertNull(plan(metro(clock(8, 0)), TravelTime(now.withHour(20), true)))
        assertNull(plan(metro(clock(8, 0), date = "20260925"), TravelTime(now.withHour(9), true)))
    }

    @Test fun theTimetableKnowsWhereItEnds() =
        assertEquals(java.time.LocalDate.of(2026, 9, 25), metro(clock(8, 0), date = "20260925").lastDate)

    @Test fun aRunAfterMidnightBelongsToTheDayBefore() {
        val ride = plan(metro(clock(24, 10)), TravelTime(LocalDateTime.of(2026, 9, 25, 1, 0), true))!!

        assertEquals(LocalDateTime.of(2026, 9, 25, 0, 3), ride.leave)
        assertEquals(LocalDateTime.of(2026, 9, 25, 0, 35), ride.arrive)
    }

    @Test fun aTrainTheNextMorningIsNotCalledPlusOne() {
        val ride = plan(metro(clock(5, 30), date = "20260925"), TravelTime(now.withHour(23), false))!!

        assertEquals(LocalDateTime.of(2026, 9, 25, 5, 23), ride.leave)
        assertEquals(0, ride.plan.train!!.dayOffset)
    }

    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun seenTheTips() {
        app.getSharedPreferences(MainActivity.JOURNEY_STORE, 0).edit().putBoolean(MainActivity.HINTS_SEEN, true).commit()
        AlertPreferences.clear(app)
    }

    @Test fun aLaterRideSaysWhenToLeaveAndOffersNoReminder() {
        val activity = screens.build().setup().get()
        val tomorrow = TrainIndex.now().toLocalDate().plusDays(1)
        activity.travelTime = TravelTime(tomorrow.atTime(9, 0), true)
        activity.updateWhenChip()
        assertEquals("Arrive by 09:00 · Tomorrow", activity.binding.whenChip.text.toString())

        val from = TrainStop("a", "A", 45.0, 7.0, clock(8, 30), clock(8, 30))
        val to = TrainStop("b", "B", 45.1, 7.0, clock(8, 50), clock(8, 50))
        val ride = ScheduledTrainJourney("M1", TrainIndex.METRO, "B", from, to, listOf(from, to), 0, 1,
            360f, 360f, 1920f, clock(8, 30), clock(8, 50))
        activity.plannedFrom = tomorrow.atTime(8, 23)
        activity.displayJourney("Casa", 45.1 to 7.0, null, ride, frame = false)

        assertEquals("Tomorrow · Leave 08:23 · arrive 08:55", activity.binding.journeySummary.text.toString())
        assertEquals(View.GONE, activity.binding.alertRow.visibility)
        assertTrue(activity.binding.sharedDirections.text.toString().contains("From the timetable"))
        // Nothing about it runs with the clock, nor about a walk for then.
        assertNull(activity.journeyTimesAsOf)
        activity.showWalkingOnly("Casa", 45.08 to 7.68)
        assertNull(activity.journeyTimesAsOf)
        assertFalse(activity.updateJourneyTimes())

        activity.closeJourney()
        assertNull(activity.travelTime)
        assertEquals("Leave now", activity.binding.whenChip.text.toString())
    }

    @Test fun aLaterBusIsToldByTheClockAndNotByWhereItIs() {
        val activity = screens.build().setup().get()
        val tomorrow = TrainIndex.now().toLocalDate().plusDays(1)
        val day = tomorrow.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
        val (index, times) = buses(clock(8, 0), clock(8, 30), date = day)
        val plan = runBlocking {
            LaterPlanner(index, times, metro(clock(12, 0))).plan(TravelTime(tomorrow.atTime(7, 50), false),
                LaterQuery(45.0 to 7.0, 45.1 to 7.0, { latitude, _ -> if (latitude == 45.0) 360f else 20_000f },
                    { latitude, _ -> if (latitude == 45.1) 360f else 20_000f }, null, WalkingPreference.MORE, false))
        }
        activity.travelTime = TravelTime(tomorrow.atTime(7, 50), false)
        activity.plannedFrom = plan.from
        activity.showLaterOptions("Casa", 45.1 to 7.0, plan.options)

        assertEquals("Tomorrow · Leave 07:53 · arrive 08:25", activity.binding.journeySummary.text.toString())
        val steps = activity.transitGuide!!.steps.joinToString { "${it.text} ${it.detail}" }
        assertTrue(steps, steps.contains("leave at 07:53") && steps.contains("08:00"))
        assertEquals(View.GONE, activity.binding.alertRow.visibility)
        // The bus is not among those on the road, and that is no reason to plan again.
        assertFalse(activity.activeBusNeedsReplan(emptyList()))
    }

    @Test fun theTimeChosenOutlivesTheScreen() {
        val time = TravelTime(TrainIndex.now().toLocalDate().plusDays(1).atTime(9, 0), true)
        val first = screens.build().setup()
        first.get().directDestination = GeoPoint(45.07, 7.68)
        first.get().binding.destinationInput.setText("Casa", false)
        first.get().binding.journeyCard.visibility = View.VISIBLE
        first.get().travelTime = time
        val state = Bundle()
        first.saveInstanceState(state).pause().stop().destroy()

        val again = screens.build()
            .create(state).start().restoreInstanceState(state).get()
        assertEquals(time, again.travelTime)
        assertEquals("Arrive by 09:00 · Tomorrow", again.binding.whenChip.text.toString())
    }

    @Test fun aTimeGoneByFallsBackToNow() {
        val activity = screens.build().setup().get()
        activity.travelTime = TravelTime(TrainIndex.now().minusHours(1), false)
        activity.binding.destinationInput.setText("Casa", false)
        activity.findDestinationRoute()
        assertNull(activity.travelTime)
    }

    @Test fun dstTransitionsKeepRealElapsedSeconds() {
        // Europe/Rome spring-forward: 2026-03-29 02:00 CET -> 03:00 CEST (01:30 CET to 03:15 CEST is 45 min).
        val springFrom = LocalDateTime.of(2026, 3, 29, 1, 30)
        val (springIndex, springTimes) = buses(clock(3, 15), date = "20260329")
        val springRun = springTimes.runs(springIndex.patterns, springFrom, 3600).single()
        assertEquals(2700f, springRun.arrivalSeconds[0], 1f)

        val springMetro = metro(clock(3, 15), date = "20260329")
        val springRide = runBlocking {
            springMetro.planScheduledJourney(45.0, 7.0, 45.1, 7.0, now = springFrom,
                walkFromOrigin = { lat, _ -> if (lat == 45.0) 0f else 20_000f },
                walkFromDestination = { lat, _ -> if (lat == 45.1) 0f else 20_000f })!!
        }
        assertEquals(2700f + 1200f, springRide.estimatedTotalSeconds, 1f)

        // Europe/Rome fall-back: 2026-10-25 03:00 CEST -> 02:00 CET (01:30 CEST to 03:15 CET is 165 min).
        val fallFrom = LocalDateTime.of(2026, 10, 25, 1, 30)
        val (fallIndex, fallTimes) = buses(clock(3, 15), date = "20261025")
        val fallRun = fallTimes.runs(fallIndex.patterns, fallFrom, 4 * 3600).single()
        assertEquals(9900f, fallRun.arrivalSeconds[0], 1f)

        val fallMetro = metro(clock(3, 15), date = "20261025")
        val fallArrive = runBlocking {
            LaterPlanner(fallIndex, fallTimes, fallMetro).plan(
                TravelTime(LocalDateTime.of(2026, 10, 25, 3, 40), true),
                LaterQuery(45.0 to 7.0, 45.1 to 7.0,
                    { lat, _ -> if (lat == 45.0) 0f else 20_000f },
                    { lat, _ -> if (lat == 45.1) 0f else 20_000f }, null, WalkingPreference.MORE, false),
                now = LocalDateTime.of(2026, 10, 25, 1, 0))
        }
        assertTrue(fallArrive.options.isNotEmpty() || fallArrive.train != null)
    }
}
