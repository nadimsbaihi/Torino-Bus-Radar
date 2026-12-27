package it.mato.livebus

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import androidx.annotation.ColorInt
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.Projection
import org.osmdroid.views.overlay.Overlay
import kotlin.math.hypot

/** Every stop as a small ring once the map is close enough to tell them apart; a tap on one lists its buses. */
internal class StopOverlay(
    private val directory: StopDirectory, @ColorInt ring: Int, @ColorInt fill: Int, private val density: Float
) : Overlay() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ring
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val pixel = Point()
    private val spot = GeoPoint(0.0, 0.0)

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow || mapView.zoomLevelDouble < MIN_ZOOM) return
        val projection = mapView.projection
        val view = mapView.boundingBox
        directory.forEachIn(view.latSouth, view.lonWest, view.latNorth, view.lonEast) { stop ->
            spot.setCoords(stop.latitude, stop.longitude)
            projection.toPixels(spot, pixel)
            canvas.drawCircle(pixel.x.toFloat(), pixel.y.toFloat(), RADIUS_DP * density, fillPaint)
            canvas.drawCircle(pixel.x.toFloat(), pixel.y.toFloat(), RADIUS_DP * density, ringPaint)
        }
    }

    /** The stop closest to [point] on screen, if it is within a fingertip's reach and drawn at this zoom. */
    fun stopNear(point: GeoPoint, projection: Projection, zoom: Double): TransitStop? {
        if (zoom < MIN_ZOOM) return null
        val tap = projection.toPixels(point, null)
        val reach = TAP_REACH_DP * density
        var best: TransitStop? = null
        var bestDistance = reach
        directory.forEachIn(point.latitude - TAP_BOX_DEGREES, point.longitude - TAP_BOX_DEGREES,
            point.latitude + TAP_BOX_DEGREES, point.longitude + TAP_BOX_DEGREES) { stop ->
            spot.setCoords(stop.latitude, stop.longitude)
            projection.toPixels(spot, pixel)
            val distance = hypot((pixel.x - tap.x).toFloat(), (pixel.y - tap.y).toFloat())
            if (distance <= bestDistance) {
                best = stop
                bestDistance = distance
            }
        }
        return best
    }

    companion object {
        const val MIN_ZOOM = 16.5
        private const val RADIUS_DP = 4f
        private const val TAP_REACH_DP = 24f
        // Wider than a fingertip at any zoom that shows the stops.
        private const val TAP_BOX_DEGREES = 0.003
    }
}
