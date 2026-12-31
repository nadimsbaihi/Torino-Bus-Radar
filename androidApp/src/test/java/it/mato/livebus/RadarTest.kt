package it.mato.livebus

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/** Which buses the radar picks, on a line that runs straight north: walks are the distance along it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RadarTest {
    private fun metres(from: Double, to: Double) = (abs(from - to) * 111_000).toFloat()
    private val here = 45.060
    private val goal = 45.090
    private val depot = TransitStop("a", "A", 45.055, 7.66)
    private val near = TransitStop("b", "B", 45.061, 7.66)
    private val half = TransitStop("c", "C", 45.075, 7.66)
    private val end = TransitStop("d", "D", 45.090, 7.66)
    private val way = Radar.Way(here to 7.66, goal to 7.66, { lat, _ -> metres(here, lat) }, { lat, _ -> metres(goal, lat) },
        metres(here, goal))

    private fun line(route: String, vararg stops: TransitStop, headsign: String = "NORD") =
        TransitPattern("p$route$headsign", "${route}U", route, headsign, "0", emptySet(), stops.toList())
    private fun run(id: String, pattern: TransitPattern, vararg etas: Float) = TrackedVehicle(
        LiveVehicle(id, pattern.routeId, null, 45.055, 7.66, null, 0), pattern, 0, etas)
    private fun closing(vararg runs: TrackedVehicle, age: Float = 0f, spare: Int = 1) =
        Radar.closing(runs.toList(), age, way, spare)

    private val whole = line("4", depot, near, half, end)
    private val short = line("9", depot, near, half)

    @Test fun theSoonestComesFirstAndTheEarliestThereIsMarked() {
        val buses = closing(run("slow", whole, 0f, 700f, 900f, 1_100f), run("part", short, 0f, 500f, 800f))
        assertEquals(listOf("part", "slow"), buses.map { it.ride.vehicle.id })
        // The 9 comes first, and leaves a walk of 23 minutes; the 4 goes all the way.
        assertEquals(listOf(false, true), buses.map { it.first })
        assertEquals("D", buses[1].ride.destination.name)
        assertEquals(1_100f, buses[1].ride.estimatedTotalSeconds, 1f)
        assertEquals(way.wholeWalkMetres / DepartureTiming.WALK_METRES_PER_SECOND - 1_100f, buses[1].savedSeconds, 1f)
        assertTrue(buses[0].savedSeconds < buses[1].savedSeconds)
    }

    @Test fun onlyTheNextBusOfALineAndDirection() {
        assertEquals(listOf("one"), closing(run("two", whole, 0f, 900f, 1_100f, 1_300f), run("one", whole, 0f, 500f, 700f, 900f))
            .map { it.ride.vehicle.id })
    }

    @Test fun aBusTheRiderMissesOrThatGoesAwayIsNotShown() {
        // The stop is a minute and a half away.
        assertTrue(closing(run("gone", whole, 0f, 40f, 300f, 500f)).isEmpty())
        assertTrue(closing(run("back", line("4", end, half, near, depot), 0f, 200f, 500f, 700f)).none { it.ride.boardAt == near })
        // Positions a while old bring it nearer than they say.
        assertEquals(1, closing(run("ok", whole, 0f, 300f, 500f, 700f)).size)
        assertTrue(closing(run("ok", whole, 0f, 300f, 500f, 700f), age = 250f).isEmpty())
    }

    @Test fun aFewStepsSavedAreNotWorthABus() {
        val next = TransitStop("n", "N", 45.0625, 7.66)
        assertTrue(closing(run("hop", line("4", depot, near, next), 0f, 400f, 450f)).isEmpty())
    }

    @Test fun aBusNoQuickerThanWalkingIsNotShown() {
        // It saves half the walk, but walking all the way takes 46 minutes.
        assertEquals(1, closing(run("quick", short, 0f, 500f, 1_300f)).size)
        assertTrue(closing(run("slow", short, 0f, 500f, 1_500f)).isEmpty())
    }
}
