package it.mato.livebus

import android.view.View
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.util.GeoPoint
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
class IncomingBusesTest {
    @get:Rule val screens = Screens()

    private val start = TransitStop("a", "A", 45.060, 7.66)
    private val near = TransitStop("b", "B", 45.070, 7.66)
    private val further = TransitStop("c", "C", 45.072, 7.66)
    private val end = TransitStop("d", "D", 45.090, 7.66)
    private val line = TransitPattern("p", "4U", "4", "FALCHERA", "0", emptySet(), listOf(start, near, further, end))
    private val other = TransitPattern("q", "9U", "9", "NORD", "0", emptySet(), listOf(start, further, end))
    private val now = System.currentTimeMillis() / 1000
    private val around = listOf(near to 50f, further to 250f)

    private fun tracked(id: String, pattern: TransitPattern, progress: Int, vararg etas: Float) =
        TrackedVehicle(LiveVehicle(id, pattern.routeId, null, 45.06, 7.66, null, now), pattern, progress, etas)

    @Test fun eachLineShowsItsNextTwoBusesAtItsClosestStopSoonestFirst() {
        val coming = IncomingBuses.near(listOf(
            tracked("late", line, 0, 0f, 900f, 960f, 1200f), tracked("soon", line, 0, 0f, 400f, 460f, 700f),
            tracked("nine", other, 0, 0f, 350f, 700f)), around, spareMinutes = 1)

        assertEquals(listOf("9", "4"), coming.map { it.route })
        assertEquals(listOf("c", "b"), coming.map { it.stop.id })
        assertEquals("soon", coming[1].vehicleId)
        assertEquals(400f, coming[1].etaSeconds, 0f)
        assertEquals(900f, coming[1].nextEtaSeconds!!, 0f)
        assertNull(coming[0].nextEtaSeconds)
    }

    @Test fun aBusTheRiderCannotWalkToInTimeIsLeftOut() {
        // 250 metres are some three and a half minutes.
        val coming = IncomingBuses.near(listOf(
            tracked("gone", other, 0, 0f, 120f, 500f), tracked("next", other, 0, 0f, 600f, 900f)), around, spareMinutes = 1)
        assertEquals(listOf("next"), coming.map { it.vehicleId })
    }

    @Test fun theSpareTimeTheRiderAskedForIsAddedToTheWalk() {
        val buses = listOf(tracked("tight", other, 0, 0f, 300f, 500f), tracked("easy", other, 0, 0f, 600f, 900f))
        fun next(spare: Int, metres: Float) =
            IncomingBuses.near(buses, listOf(further to metres), spare).map { it.vehicleId }
        assertEquals(listOf("tight"), next(1, 250f))
        assertEquals(listOf("easy"), next(5, 250f))
        assertEquals(emptyList<String>(), next(10, 250f))
        // At the stop already there is nothing to hurry for.
        assertEquals(listOf("tight"), next(10, 20f))
    }

    @Test fun busesThatHavePassedOrEndHereAreNotComing() {
        val passed = tracked("passed", line, 2, 0f, 0f, 0f, 60f)
        assertTrue(IncomingBuses.near(listOf(passed), around, spareMinutes = 1).isEmpty())
        assertTrue(IncomingBuses.near(listOf(tracked("ends", line, 0, 0f, 60f, 90f, 600f)), listOf(end to 0f), spareMinutes = 1).isEmpty())
    }

    @Test fun theListFollowsTheFeedAndARowOpensItsBus() {
        val activity = screens.build().setup().get()
        val index = TransitIndex::class.java.getDeclaredConstructor(List::class.java)
            .apply { isAccessible = true }.newInstance(listOf(line))
        MainActivity::class.java.getDeclaredField("transitIndex\$delegate")
            .apply { isAccessible = true }.set(activity, lazyOf(index))
        activity.customStart = CustomStart("Here", GeoPoint(45.070, 7.66))
        activity.liveVehicles = emptyList()

        activity.showIncomingBuses()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val list = dialog.findViewById<ListView>(R.id.incomingList)!!
        val empty = dialog.findViewById<TextView>(R.id.incomingEmpty)!!
        waitUntil { empty.visibility == View.VISIBLE }

        activity.liveVehicles = listOf(LiveVehicle("bus", "4U", null, 45.0601, 7.66, 0f, now))
        activity.refreshIncomingBuses!!()
        waitUntil { list.adapter.count == 1 }
        assertEquals(View.GONE, empty.visibility)
        assertEquals("4", list.adapter.getView(0, null, list).findViewById<TextView>(R.id.incomingLine).text.toString())

        list.performItemClick(list, 0, 0L)
        assertFalse(dialog.isShowing)
        assertEquals("bus", activity.highlightedVehicleId)
        waitUntil { activity.refreshIncomingBuses == null }
    }

    private fun waitUntil(done: () -> Boolean) {
        val patience = System.currentTimeMillis() + 20_000
        while (!done() && System.currentTimeMillis() < patience) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertTrue(done())
    }
}
