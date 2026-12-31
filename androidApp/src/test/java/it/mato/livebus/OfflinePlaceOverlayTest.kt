package it.mato.livebus

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.simplefastpoint.LabelledGeoPoint
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The place labels drawn over the offline map. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MatoApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflinePlaceOverlayTest {
    private val centre = GeoPoint(45.07, 7.68)

    private class Drawing(val bitmap: Bitmap) : Canvas(bitmap) {
        val texts = mutableListOf<String>()
        var circles = 0
        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            texts += text
            super.drawText(text, x, y, paint)
        }
        override fun drawCircle(x: Float, y: Float, radius: Float, paint: Paint) {
            circles++
            super.drawCircle(x, y, radius, paint)
        }
    }

    private fun draw(points: List<LabelledGeoPoint>, zoom: Double = 19.0, density: Float = 1f, night: Boolean = false): Drawing {
        val size = (512 * density).toInt()
        val map = MapView(RuntimeEnvironment.getApplication())
        try {
            map.layout(0, 0, size, size)
            map.controller.setZoom(zoom)
            map.controller.setCenter(centre)
            val drawing = Drawing(Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888))
            OfflinePlaceOverlay(points, night, density).draw(drawing, map, false)
            return drawing
        } finally {
            map.onDetach()
        }
    }

    private fun at(name: String, east: Double = 0.0) = LabelledGeoPoint(centre.latitude, centre.longitude + east, name)

    @Test fun nothingIsDrawnUntilTheMapIsClose() {
        val far = draw(listOf(at("Museo")), zoom = 18.9)
        assertEquals(0, far.circles)
        assertEquals(emptyList<String>(), far.texts)
        assertEquals(listOf("Museo"), draw(listOf(at("Museo")), zoom = 19.0).texts)
    }

    @Test fun whereLabelsOverlapThePlaceBeatsTheAmenity() {
        // About 37 pixels apart: there is room for one name, and a dot without one would say nothing.
        val drawing = draw(listOf(at("Museo Egizio"), at("Parcheggio biciclette", 0.0001)))
        assertEquals(1, drawing.circles)
        assertEquals(listOf("Museo Egizio"), drawing.texts)
        // Also when the amenity is in a cell of the grid that is looked at first.
        assertEquals(listOf("Museo Egizio"),
            draw(listOf(at("Museo Egizio"), at("Parcheggio biciclette", -0.0001))).texts)
    }

    @Test fun everyPointInViewIsDrawnWhateverItsCell() {
        // A cross of dots over the whole screen, over many cells of the grid, and one just outside.
        val inside = (-6..6).flatMap { listOf(at("a", it * 0.0001), LabelledGeoPoint(centre.latitude + it * 0.00007, centre.longitude, "a")) }
        val outside = at("a", 0.01)
        assertEquals(inside.distinctBy { it.latitude to it.longitude }.size, draw(inside + outside).circles)
    }

    @Test fun placesAreLoadedAheadOfFeaturesAndAmenities() {
        val city = (RuntimeEnvironment.getApplication() as MatoApplication).offlineCity
        val names = city.mapPlaces.map { it.label }
        val lastPlace = names.indexOf("Museo del carcere Le Nuove")
        val feature = names.indexOf("Dipartimento di informatica")
        val amenity = names.indexOf("Fontanella")
        assertTrue("$lastPlace, $feature, $amenity", lastPlace in 0 until feature && feature < amenity)
    }

    @Test fun stopNamesAreNotPlaces() {
        val city = (RuntimeEnvironment.getApplication() as MatoApplication).offlineCity
        val names = city.mapPlaces.map { it.label }
        assertFalse("Bertola" in names)
        assertTrue("Museo Egizio" in names)
        // They are still found by searching.
        assertTrue(city.search("Fermata Bertola").any { it.kind == StopDirectory.BUS_STOP })
    }

    @Test fun aLongNameIsCutShort() {
        val name = "Istituto Comprensivo Statale Leonardo da Vinci"
        val drawn = draw(listOf(at(name))).texts.single()
        assertTrue(drawn, drawn.length <= 30 && drawn.endsWith("…") && name.startsWith(drawn.dropLast(1)))
        assertEquals("Museo", OfflinePlaceOverlay.shortLabel("Museo"))
    }

    @Test fun aDenseScreenAtNightIsDrawnTheSameWay() {
        // Three times the density spreads the same points over the same share of the screen.
        val points = listOf(at("Museo Egizio"), at("Parcheggio biciclette", 0.0003))
        val drawing = draw(points, density = 3f, night = true)
        assertEquals(listOf("Museo Egizio"), drawing.texts)
        val middle = drawing.bitmap.width / 2
        val dot = drawing.bitmap.getPixel(middle, middle)
        assertEquals(Color.parseColor("#B5CCD7"), dot)
        // The dot is round: its corners are left out.
        assertEquals(0, Color.alpha(drawing.bitmap.getPixel(middle + 5, middle + 5)))
        assertTrue(Color.alpha(drawing.bitmap.getPixel(middle + 5, middle)) > 0)
    }

    @Test fun repeatedDrawsStayConsistentAndAccentedCapitalsKeepVerticalClearance() {
        val size = 512
        val map = MapView(RuntimeEnvironment.getApplication())
        try {
            map.layout(0, 0, size, size)
            map.controller.setZoom(19.0)
            map.controller.setCenter(centre)
            // Stacked just far enough apart horizontally that they share x-range; vertical clearance decides.
            val overlay = OfflinePlaceOverlay(
                listOf(
                    LabelledGeoPoint(centre.latitude, centre.longitude, "È Università"),
                    // Different 22dp dot cells (east offset ~26px), but only ~16px apart vertically so labels collide.
                    LabelledGeoPoint(centre.latitude - 0.00003, centre.longitude + 0.00007, "À Ospedalè")
                ),
                night = false,
                density = 1f
            )
            val first = Drawing(Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888))
            val second = Drawing(Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888))
            overlay.draw(first, map, false)
            overlay.draw(second, map, false)
            assertEquals(first.texts, second.texts)
            assertEquals(first.circles, second.circles)
            assertEquals(1, first.circles)
            assertEquals(listOf("È Università"), first.texts)
        } finally {
            map.onDetach()
        }
    }
}
