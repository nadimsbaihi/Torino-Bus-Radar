package it.mato.livebus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
class StopDirectoryTest {
    private val north = TransitStop("n", "Fermata 100 - CAMPO", 45.0700, 7.6800, "100")
    private val south = TransitStop("s", "Fermata 101 - CAMPO", 45.0702, 7.6801, "101")
    private val far = TransitStop("f", "Fermata 200 - LONTANO", 45.0900, 7.7000, "200")
    private val directory = StopDirectory(listOf(
        TransitPattern("a", "10U", "10", "Nord", "0", emptySet(), listOf(north, far)),
        TransitPattern("b", "4U", "4", "Nord", "0", emptySet(), listOf(north)),
        TransitPattern("c", "4U", "4", "Sud", "1", emptySet(), listOf(south))))

    private fun result(name: String, latitude: Double, longitude: Double, kind: String = StopDirectory.BUS_STOP) =
        OfflinePlace(name, name, latitude, longitude, kind, false)

    @Test fun aSearchResultIsFoundByTheNumberOnItsSign() {
        // The number decides, not which side of the road is nearer.
        assertEquals(south, directory.find(result("Fermata 101 - CAMPO", 45.0700, 7.6800)))
        assertEquals(north, directory.find(result("Stazione", 45.0700, 7.6800)))
        assertNull(directory.find(result("Stazione", 45.2, 7.9)))
        assertNull(directory.find(result("Fermata 101 - CAMPO", 45.0702, 7.6801, "place")))
    }

    @Test fun aStopKnowsItsLinesAndItsNeighbours() {
        assertEquals(listOf("4", "10"), directory.linesAt("n"))
        assertEquals(listOf("n", "s"), directory.nearest(45.07, 7.68, 2).map { it.first.id })
        assertEquals(listOf("n", "s"), directory.within(45.07, 7.68, 500f).map { it.first.id })
        assertEquals(listOf("n"), directory.within(45.07, 7.68, 5f).map { it.first.id })
    }

    @Test fun theMetroSaysWhenItNextLeavesEachWay() {
        val metro = TrainIndex.load(RuntimeEnvironment.getApplication()).metroOnly
        val station = metro.stations.first { it.name.contains("Porta Nuova", ignoreCase = true) }
        val next = metro.departuresFrom(station.id, LocalDateTime.of(2026, 11, 11, 10, 0), perDirection = 2)
        assertEquals(2, next.map { it.headsign }.distinct().size)
        assertTrue(next.toString(), next.size == 4 && next.all { it.inSeconds in 0..1_200 })
        assertEquals(next.sortedBy { it.inSeconds }, next)
    }

    @Test fun aNumberTheTimetableDoesNotKnowIsNotTheStopBesideIt() =
        assertNull(directory.find(result("Fermata 999 - CAMPO", 45.0700, 7.6800)))

    @Test fun aMetroStationIsNotTheBusStopAtItsDoor() {
        val station = TransitStop("m", "Fermata 8801 - SPEZIA", 45.0703, 7.6800, "8801")
        val both = StopDirectory(listOf(TransitPattern("a", "10U", "10", "Nord", "0", emptySet(), listOf(north, far)),
            TransitPattern("m", "METROU", "M1", "Fermi", "0", emptySet(), listOf(station))))
        assertEquals(station, both.find(result("METRO SPEZIA", 45.0700, 7.6800)))
    }
}
