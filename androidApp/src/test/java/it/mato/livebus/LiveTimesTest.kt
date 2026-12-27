package it.mato.livebus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The times of a journey on screen, moved on between one plan and the next. */
class LiveTimesTest {
    private fun stop(id: String) = TransitStop(id, id, 45.07, 7.68)
    private fun pattern(id: String, route: String, vararg stops: String) =
        TransitPattern(id, route, route, "Nord", "0", emptySet(), stops.map(::stop))
    private fun vehicle(id: String, route: String) = LiveVehicle(id, route, null, 45.07, 7.68, null, 1_000)

    private val four = pattern("p4", "4", "a", "b", "c", "d")
    private val nine = pattern("p9", "9", "c", "e", "f")
    private val direct = JourneyChoice(four, vehicle("v4", "4"), stop("b"), 1, stop("d"), 100f, 120f, 2, 60f,
        45.0, 7.0, boardingEtaSeconds = 600f, estimatedTotalSeconds = 1_000f)
    // The 4 is at the change after 800 s, the 9 leaves it at 900 s and all is done at 1500 s.
    private val withChange = direct.copy(transferAt = stop("c"), estimatedTotalSeconds = 1_500f,
        secondLeg = JourneyLeg(nine, vehicle("v9", "9"), stop("c"), stop("f"), 2,
            boardingEtaSeconds = 900f, waitSeconds = 100f))

    private fun run(id: String, pattern: TransitPattern, progress: Int, vararg arrivals: Float) =
        TrackedVehicle(vehicle(id, pattern.routeId), pattern, progress, floatArrayOf(*arrivals))

    @Test fun withoutNewPositionsTheTimesCountDown() {
        val updated = LiveTimes.bus(withChange, 60f).journey
        assertEquals(540f, updated.boardingEtaSeconds, 0.1f)
        assertEquals(840f, updated.secondLeg!!.boardingEtaSeconds, 0.1f)
        assertEquals(100f, updated.secondLeg!!.waitSeconds, 0.1f)
        assertEquals(1_440f, updated.estimatedTotalSeconds, 0.1f)
    }

    @Test fun aBusFoundLaterMovesTheWholeJourney() {
        val updated = LiveTimes.bus(direct, 60f, listOf(run("v4", four, 0, 0f, 700f, 800f, 1_000f))).journey
        assertEquals(700f, updated.boardingEtaSeconds, 0.1f)
        assertEquals(1_100f, updated.estimatedTotalSeconds, 0.1f)
    }

    @Test fun aRideByTheTimetableKeepsToItWhateverTheFeedBrings() {
        val planned = direct.copy(vehicle = vehicle("timetable-3", "4"), backup = BackupBus("4", vehicle("timetable-5", "4"), 1_200f))
        assertTrue(planned.scheduled)
        // The IDs are handed out afresh by every search: another's third run is not this one.
        val updated = LiveTimes.bus(planned, 60f, listOf(run("timetable-3", four, 1, 0f, 0f, 100f, 200f),
            run("timetable-5", four, 0, 0f, 90f, 100f, 200f)))
        assertEquals(540f, updated.journey.boardingEtaSeconds, 0.1f)
        assertEquals(1_140f, updated.journey.backup!!.etaSeconds, 0.1f)
        assertEquals("timetable-3", updated.journey.vehicle.id)
        assertFalse(updated.changeLost)
        val change = withChange.copy(vehicle = vehicle("timetable-3", "4"),
            secondLeg = withChange.secondLeg!!.copy(vehicle = vehicle("timetable-4", "9")))
        assertFalse("the change is not lost to a stranger",
            LiveTimes.bus(change, 60f, listOf(run("timetable-4", nine, 1, 0f, 0f, 100f))).changeLost)
    }

    @Test fun aBusWithTheStopBehindItOnlyCountsDown() {
        val updated = LiveTimes.bus(direct, 60f, listOf(run("v4", four, 1, 0f, 0f, 100f, 200f))).journey
        assertEquals(540f, updated.boardingEtaSeconds, 0.1f)
    }

    @Test fun anotherVariantOfTheLineStillGivesTheTime() {
        val variant = pattern("p4b", "4", "x", "b", "d")
        val updated = LiveTimes.bus(direct, 60f, listOf(run("v4", variant, 0, 0f, 480f, 700f))).journey
        assertEquals(480f, updated.boardingEtaSeconds, 0.1f)
    }

    @Test fun aLateFirstBusEatsIntoTheWaitAndThenLosesTheChange() {
        val nineOnTime = run("v9", nine, -1, 840f, 1_000f, 1_440f)
        val tighter = LiveTimes.bus(withChange, 60f, listOf(run("v4", four, 0, 0f, 600f, 800f, 1_000f), nineOnTime))
        assertEquals(40f, tighter.journey.secondLeg!!.waitSeconds, 0.1f)
        assertEquals(1_440f, tighter.journey.estimatedTotalSeconds, 0.1f)
        assertFalse(tighter.changeLost)
        assertTrue(LiveTimes.bus(withChange, 60f,
            listOf(run("v4", four, 0, 0f, 800f, 1_000f, 1_200f), nineOnTime)).changeLost)
    }

    @Test fun aBackupThatIsNoLongerLaterIsNoBackup() {
        val choice = direct.copy(backup = BackupBus("4", vehicle("v5", "4"), 900f))
        assertEquals(840f, LiveTimes.bus(choice, 60f).journey.backup!!.etaSeconds, 0.1f)
        assertNull(LiveTimes.bus(choice, 60f, listOf(run("v5", four, 0, 0f, 500f, 600f, 700f))).journey.backup)
    }

    private fun train(total: Float, walk: Float) = TrainStop("s", "S", 45.0, 7.0, 0, 36_000).let { board ->
        val exit = board.copy(id = "t", arrivalSeconds = 36_600)
        ScheduledTrainJourney("1", "SFM", "X", board, exit, listOf(board, exit), 0, 1, walk, 120f, total, 36_000, 36_600)
    }

    @Test fun aTrainWaitsForNoBus() {
        // The bus is at the station after 1000 s; the train leaves at 1300 s, arrives at 1900 s, then a 100 s walk.
        val mixed = MixedJourney(direct, train(1_000f, 0f), true, 2_000f)
        val onTime = LiveTimes.mixed(mixed, 60f, listOf(run("v4", four, 0, 0f, 600f, 700f, 900f)))
        // The bus is late, but the train makes the end of the journey what it was.
        assertEquals(1_940f, onTime.journey.estimatedTotalSeconds, 0.1f)
        assertFalse(onTime.changeLost)
        assertTrue(LiveTimes.mixed(mixed, 60f, listOf(run("v4", four, 0, 0f, 900f, 1_000f, 1_200f))).changeLost)
    }

    @Test fun aBusAfterATrainIsLostWhenItComesFirst() {
        // The train arrives after 400 s and the stop is 100 s further; the bus comes at 600 s.
        val mixed = MixedJourney(direct, train(400f, 0f), false, 1_000f)
        assertFalse(LiveTimes.mixed(mixed, 60f).changeLost)
        val early = LiveTimes.mixed(mixed, 60f, listOf(run("v4", four, 0, 0f, 350f, 500f, 700f)))
        assertTrue(early.changeLost)
        assertEquals(750f, early.journey.estimatedTotalSeconds, 0.1f)
    }

    @Test fun aBusToChangeToThatHasGoneIsNotWaitedFor() {
        val first = run("v4", four, 0, 0f, 540f, 740f, 940f)
        // The 9 left the change early: its own times say nothing about that stop any more.
        val gone = LiveTimes.bus(withChange, 60f, listOf(first, run("v9", nine, 0, 0f, 200f, 400f)))
        assertTrue(gone.changeLost)
        // Missing from one look is no sign that it left.
        assertFalse(LiveTimes.bus(withChange, 60f, listOf(first)).changeLost)
        val afterTrain = MixedJourney(direct, train(400f, 0f), false, 1_000f)
        assertTrue(LiveTimes.mixed(afterTrain, 60f, listOf(run("v4", four, 1, 0f, 0f, 100f, 200f))).changeLost)
        // Of the first bus of all it is not for here to say: the rider may be on it.
        assertFalse(LiveTimes.bus(withChange, 60f, listOf(run("v4", four, 1, 0f, 0f, 100f, 200f))).changeLost)
    }

    @Test fun aBusThatHasTurnedAroundNoLongerHasTo() {
        val turning = direct.copy(turnaround = Turnaround("p4x", 200f))
        val waiting = TrackedVehicle(vehicle("v4", "4"), four, -1, floatArrayOf(200f, 600f, 700f, 900f),
            turnaround = Turnaround("p4x", 200f))
        assertEquals(turning.turnaround, LiveTimes.bus(turning, 60f, listOf(waiting)).journey.turnaround)
        assertEquals(turning.turnaround, LiveTimes.bus(turning, 60f).journey.turnaround)
        assertNull(LiveTimes.bus(turning, 60f, listOf(run("v4", four, 0, 0f, 600f, 700f, 900f))).journey.turnaround)
    }

    @Test fun aBackupIsTimedOnTheRunTheRidersWay() {
        val choice = direct.copy(backup = BackupBus("4", vehicle("v5", "4"), 900f))
        val inbound = pattern("p4back", "4", "d", "c", "b", "a")
        val updated = LiveTimes.bus(choice, 60f,
            listOf(run("v5", inbound, 0, 0f, 100f, 650f, 700f), run("v5", four, -1, 900f, 1_300f, 1_400f, 1_500f)))
        assertEquals(1_300f, updated.journey.backup!!.etaSeconds, 0.1f)
    }
}
