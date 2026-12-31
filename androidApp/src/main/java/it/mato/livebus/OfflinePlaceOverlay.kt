package it.mato.livebus

import org.osmdroid.views.Projection
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.simplefastpoint.LabelledGeoPoint
import kotlin.math.floor

/**
 * Place markers from the search database, drawn over offline street tiles. Where two would overlap,
 * the one earlier in [points] is drawn. Build it off the main thread: it goes through every point.
 *
 * It is drawn again on every frame of a pan, so the points are kept in a grid of latitude and longitude,
 * of which a frame looks only at the cells in view, and a name is measured once, not every time.
 */
internal class OfflinePlaceOverlay(
    private val points: List<LabelledGeoPoint>, night: Boolean, private val density: Float
) : Overlay() {
    private val radius = 2f * density
    private val ink = Color.parseColor(if (night) "#B5CCD7" else "#405A65")
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink
        textAlign = Paint.Align.CENTER
        textSize = 12f * density
        setShadowLayer(2f * density, 0f, 0f, if (night) Color.BLACK else Color.WHITE)
    }
    private val metrics = textPaint.fontMetrics

    // Positions in [points], by the cell they lie in.
    private val cells: Map<Long, IntArray> = points.indices.groupBy { index ->
        cell(row(points[index].latitude), column(points[index].longitude))
    }.mapValues { it.value.toIntArray() }

    // Names as drawn, and half their width in pixels: NaN until first drawn.
    private val names = Array(points.size) { shortLabel(points[it].label.orEmpty()) }
    private val halfWidths = FloatArray(points.size) { Float.NaN }

    private val pixel = Point()
    private var inView = IntArray(256)
    private val taken = HashSet<Long>()
    // Flat [left, top, right, bottom] bounds for labels drawn in the current frame, avoiding per-label RectF allocations.
    private var labelBounds = FloatArray(256)
    private var labelCount = 0
    // The place each of those labels names.
    private var labelled = IntArray(64)

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow || mapView.zoomLevelDouble < MIN_ZOOM) return
        taken.clear()
        labelCount = 0
        val projection = mapView.projection
        val view = mapView.boundingBox
        // Back in the order of the list, which is that of importance, whatever cell each comes from.
        var count = 0
        for (row in row(view.latSouth)..row(view.latNorth)) {
            for (column in column(view.lonWest)..column(view.lonEast)) {
                val cell = cells[cell(row, column)] ?: continue
                if (count + cell.size > inView.size) inView = inView.copyOf((count + cell.size) * 2)
                cell.copyInto(inView, count)
                count += cell.size
            }
        }
        inView.sort(0, count)
        val square = SQUARE_DP * density
        for (position in 0 until count) {
            val index = inView[position]
            val point: GeoPoint = points[index]
            if (point.latitude !in view.latSouth..view.latNorth || point.longitude !in view.lonWest..view.lonEast) continue
            projection.toPixels(point, pixel)
            // One dot to a small square of the screen; the rest would only smear into it.
            if (!taken.add(cell(floor(pixel.y / square).toInt(), floor(pixel.x / square).toInt()))) continue
            // A dot without its name says nothing, so a place is drawn whole or not at all.
            if (names[index].isNotEmpty() && drawLabel(canvas, index)) {
                canvas.drawCircle(pixel.x.toFloat(), pixel.y.toFloat(), radius, pointPaint)
            }
        }
    }

    /** Writes a point's name over [pixel]; false when a label already there would touch it. */
    private fun drawLabel(canvas: Canvas, index: Int): Boolean {
        if (halfWidths[index].isNaN()) halfWidths[index] = textPaint.measureText(names[index]) / 2f
        val padding = LABEL_PADDING_DP * density
        val halfWidth = halfWidths[index] + padding
        val baseline = pixel.y - radius - padding - metrics.descent
        val left = pixel.x - halfWidth
        val right = pixel.x + halfWidth
        val top = baseline + metrics.top - padding
        val bottom = baseline + metrics.descent + padding
        var i = 0
        while (i < labelCount) {
            if (left < labelBounds[i + 2] && labelBounds[i] < right &&
                top < labelBounds[i + 3] && labelBounds[i + 1] < bottom) return false
            i += 4
        }
        if (labelCount + 4 > labelBounds.size) labelBounds = labelBounds.copyOf(labelBounds.size * 2)
        labelBounds[labelCount] = left
        labelBounds[labelCount + 1] = top
        labelBounds[labelCount + 2] = right
        labelBounds[labelCount + 3] = bottom
        if (labelCount / 4 >= labelled.size) labelled = labelled.copyOf(labelled.size * 2)
        labelled[labelCount / 4] = index
        labelCount += 4
        canvas.drawText(names[index], pixel.x.toFloat(), baseline, textPaint)
        return true
    }

    /** The place whose name, as last drawn, is under a tap at [point]. */
    fun placeNear(point: GeoPoint, projection: Projection, zoom: Double): LabelledGeoPoint? {
        if (zoom < MIN_ZOOM) return null
        projection.toPixels(point, pixel)
        // Down to the dot under the name, and a little round it: the text alone is thin to aim at.
        val reach = TAP_MARGIN_DP * density
        for (label in 0 until labelCount / 4) {
            val at = label * 4
            if (pixel.x >= labelBounds[at] - reach && pixel.x <= labelBounds[at + 2] + reach &&
                pixel.y >= labelBounds[at + 1] - reach && pixel.y <= labelBounds[at + 3] + reach) return points[labelled[label]]
        }
        return null
    }

    companion object {
        private const val TAP_MARGIN_DP = 6f
        // From here a street or two fills the screen; any further out the names would bury the buses.
        const val MIN_ZOOM = 19.0
        private const val SQUARE_DP = 22f
        private const val LABEL_PADDING_DP = 2f
        private const val MAX_LABEL_LENGTH = 30
        // About 220 by 160 metres in Turin: a phone's screen covers some dozens of cells at the most.
        private const val CELL_DEGREES = 0.002

        private fun row(latitude: Double) = floor(latitude / CELL_DEGREES).toInt()
        private fun column(longitude: Double) = floor(longitude / CELL_DEGREES).toInt()
        private fun cell(row: Int, column: Int) = (row.toLong() shl 32) or (column.toLong() and 0xffffffffL)

        /** A long name would shut out every label around it, so only its start is shown. */
        internal fun shortLabel(label: String): String =
            if (label.length <= MAX_LABEL_LENGTH) label else label.take(MAX_LABEL_LENGTH - 1).trimEnd() + "…"
    }
}
