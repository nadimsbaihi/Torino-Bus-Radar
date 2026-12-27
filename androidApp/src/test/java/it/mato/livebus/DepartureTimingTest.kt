package it.mato.livebus

import it.mato.livebus.DepartureTiming.Arrival
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DepartureTimingTest {
    // 360 m at 1.2 m/s: a five-minute walk.
    private val fiveMinuteWalk = 360f

    @Test fun leavingTimeIsTheBusLessTheWalkAndTheSpareTime() {
        // Bus in 20 min, 5 min walk, 10 min spare: leave in 5 min.
        assertEquals(300f, DepartureTiming.leaveInSeconds(1200f, fiveMinuteWalk, 10), 0.5f)
    }

    @Test fun aRiderAtTheStopHasNoWalk() =
        assertEquals(0f, DepartureTiming.walkSeconds(DepartureTiming.AT_STOP_METRES - 1f))

    @Test fun aBusTheFeedLostIsFollowedAgainOnceItIsBack() {
        val next = Arrival("next", 800f)
        // Lost: the next one stands in for it.
        assertEquals("next", DepartureTiming.follow(listOf(next), "planned", "next"))
        // Back, and still the first to come.
        assertEquals("planned", DepartureTiming.follow(listOf(next, Arrival("planned", 60f)), "planned", "next"))
        // Back, but behind the other by now.
        assertEquals("next", DepartureTiming.follow(listOf(next, Arrival("planned", 900f)), "planned", "next"))
        // The one followed just went past the stop: that has to be noticed, not covered up.
        assertEquals("next", DepartureTiming.follow(listOf(Arrival("planned", 60f)), "planned", "next"))
    }

    @Test fun aReminderIsOfferedOnlyWithTimeToWait() {
        assertTrue(DepartureTiming.worthReminding(900f, fiveMinuteWalk, 1))
        // Bus in 7 min, 5 min walk, 1 min spare: one minute to wait is no reminder.
        assertFalse(DepartureTiming.worthReminding(420f, fiveMinuteWalk, 1))
        // Ten minutes early does not fit a bus that is 12 minutes away.
        assertFalse(DepartureTiming.worthReminding(720f, fiveMinuteWalk, 10))
    }

    @Test fun thePlannedBusIsKeptWhileItLeavesTheSpareTime() {
        val arrivals = listOf(Arrival("soon", 600f), Arrival("planned", 900f))
        assertEquals("planned", DepartureTiming.chooseBus(arrivals, "planned", fiveMinuteWalk, 1)?.vehicleId)
    }

    @Test fun aBusThatNoLongerLeavesTheSpareTimeGivesWayToTheNext() {
        val arrivals = listOf(Arrival("planned", 500f), Arrival("next", 1300f), Arrival("later", 2000f))
        assertEquals("next", DepartureTiming.chooseBus(arrivals, "planned", fiveMinuteWalk, 10)?.vehicleId)
    }

    @Test fun withNoBusLeavingTheSpareTimeTheSoonestReachableOneIsChosen() {
        val arrivals = listOf(Arrival("gone", 120f), Arrival("reachable", 400f))
        assertEquals("reachable", DepartureTiming.chooseBus(arrivals, null, fiveMinuteWalk, 10)?.vehicleId)
    }

    @Test fun noBusIsChosenWhenNoneCanBeReached() =
        assertNull(DepartureTiming.chooseBus(listOf(Arrival("gone", 100f)), null, fiveMinuteWalk, 1))

    @Test fun aRiderNowhereNearAsTheTrainLeavesMissedIt() {
        assertTrue(DepartureTiming.leftWithout(900f, seenAtStation = false, sinceDepartureSeconds = 10f))
        assertFalse("near enough to be on it", DepartureTiming.leftWithout(400f, false, 10f))
        assertFalse("was there a moment ago", DepartureTiming.leftWithout(900f, true, 10f))
        assertFalse("the train has got far itself", DepartureTiming.leftWithout(900f, false, 120f))
        assertFalse("no fix underground", DepartureTiming.leftWithout(null, false, 10f))
    }

    private fun run(progress: Int, vararg stops: String) = TrackedVehicle(
        LiveVehicle("v", "4", null, 45.07, 7.68, null, 1_000),
        TransitPattern("p", "4", "4", "Nord", "0", emptySet(), stops.map { TransitStop(it, it, 45.07, 7.68) }),
        progress, FloatArray(stops.size) { it * 100f })

    @Test fun aBusIsOnlyOfUseIfItGoesAllTheWay() {
        assertEquals(100f, BusAlertService.etaAt(run(0, "a", "b", "c"), "b", "c")!!, 0f)
        assertNull("turns back before the rider's stop", BusAlertService.etaAt(run(0, "a", "b"), "b", "c"))
        assertNull("runs the other way", BusAlertService.etaAt(run(0, "x", "c", "b"), "b", "c"))
        assertNull("has gone", BusAlertService.etaAt(run(1, "a", "b", "c"), "b", "c"))
        assertEquals(200f, BusAlertService.etaAt(run(0, "a", "b", "c"), "c")!!, 0f)
    }
}

class BoardingCheckTest {
    @Test fun twoFixesOnTheBusMeanOnBoard() {
        val check = BoardingCheck()
        assertEquals(BoardingCheck.Verdict.UNSURE, check.record(150f, 20f))
        assertEquals(BoardingCheck.Verdict.ON_BOARD, check.record(300f, 25f))
    }

    @Test fun oneStrayFixDoesNotDecide() {
        val check = BoardingCheck()
        assertEquals(BoardingCheck.Verdict.UNSURE, check.record(150f, 20f))
        assertEquals(BoardingCheck.Verdict.UNSURE, check.record(10f, 400f))
        assertEquals(BoardingCheck.Verdict.MISSED, check.record(12f, 600f))
    }

    @Test fun aRiderStillAtTheStopMissedIt() {
        val check = BoardingCheck()
        check.record(15f, 200f)
        assertEquals(BoardingCheck.Verdict.MISSED, check.record(15f, 350f))
    }

    @Test fun aBusHeldUpJustPastTheStopIsNotMissedYet() {
        val check = BoardingCheck()
        repeat(BoardingCheck.MAX_CHECKS * 2) {
            assertEquals(BoardingCheck.Verdict.UNSURE, check.record(10f, 19f))
        }
        check.record(161f, 15f)
        assertEquals(BoardingCheck.Verdict.ON_BOARD, check.record(319f, 15f))
    }

    @Test fun withoutAnyFixTheBusCountsAsMissedInTheEnd() {
        val check = BoardingCheck()
        repeat(BoardingCheck.MAX_CHECKS - 1) {
            assertEquals(BoardingCheck.Verdict.UNSURE, check.record(null, null))
        }
        assertEquals(BoardingCheck.Verdict.MISSED, check.record(null, null))
    }

    @Test fun aBusBesideTheRiderForTenMinutesHasThemInIt() {
        val check = BoardingCheck()
        repeat(BoardingCheck.MAX_TOGETHER - 1) { assertEquals(BoardingCheck.Verdict.UNSURE, check.record(10f, 19f)) }
        assertEquals(BoardingCheck.Verdict.ON_BOARD, check.record(10f, 19f))
    }
}
