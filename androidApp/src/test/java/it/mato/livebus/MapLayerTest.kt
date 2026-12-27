package it.mato.livebus

import android.os.Looper
import android.view.View
import it.mato.livebus.databinding.ActivityMainBinding
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.overlay.simplefastpoint.LabelledGeoPoint
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MapLayerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var controller: ActivityController<MainActivity>? = null
    private var openedBinding: ActivityMainBinding? = null

    @Before fun clean() {
        context.getSharedPreferences("map_layer", 0).edit().clear().commit()
    }

    @After fun tearDown() {
        openedBinding?.map?.onDetach()
        openedBinding = null
        controller?.pause()?.stop()?.destroy()
        controller = null
    }

    @Test fun theOfflineStreetMapUntilTheRiderChooses() {
        assertEquals(MapLayer.STREETS, MapLayer.load(context))
    }

    @Test fun chosenLayerIsRemembered() {
        MapLayer.save(context, MapLayer.HYBRID)
        assertEquals(MapLayer.HYBRID, MapLayer.load(context))
    }

    /** Opens the screen with [labels] as the place names, and waits for the map and then for [until]. */
    private fun openMap(
        labels: Lazy<List<LabelledGeoPoint>>,
        until: (MainActivity, ActivityMainBinding) -> Boolean
    ): ActivityMainBinding {
        OfflineCity::class.java.getDeclaredField("mapPlaces\$delegate").apply { isAccessible = true }
            .set((context as MatoApplication).offlineCity, labels)
        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller = activityController
        val activity = activityController.get()
        val binding = activity.binding
        openedBinding = binding
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!until(activity, binding) && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        return binding
    }

    private fun labels(binding: ActivityMainBinding) = binding.map.overlays.filterIsInstance<OfflinePlaceOverlay>()

    @Test fun theMapIsShownBeforeItsPlaceNamesAreLoaded() {
        val release = CountDownLatch(1)
        val places = lazy { release.await(20, TimeUnit.SECONDS); listOf(LabelledGeoPoint(45.07, 7.68, "Museo")) }
        val binding = openMap(places) { _, it -> it.mapStatus.visibility == View.GONE }
        assertEquals(View.GONE, binding.mapStatus.visibility)
        assertEquals(0, labels(binding).size)

        release.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (labels(binding).isEmpty() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals(1, labels(binding).size)
    }

    @Test fun placeNamesThatCannotBeReadLeaveTheMapWorking() {
        val asked = CountDownLatch(1)
        val binding = openMap(lazy { asked.countDown(); throw IllegalStateException("no places") }) { activity, _ ->
            asked.count == 0L && activity.mapLayerJob?.isCompleted == true
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, binding.mapStatus.visibility)
        assertEquals(0, labels(binding).size)
    }

    @Test fun photoAddressesPutTheRowBeforeTheColumn() {
        assertEquals(
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/16/23517/34167",
            MapLayer.PHOTOS.getTileURLString(MapTileIndex.getTileIndex(16, 34167, 23517)))
    }
}
