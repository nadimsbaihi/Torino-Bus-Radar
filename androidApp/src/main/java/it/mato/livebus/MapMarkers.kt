package it.mato.livebus

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

internal class BusIconCache {
    private data class Key(
        val closest: Boolean,
        val bearingBucket: Int,
        val route: String,
        val look: BusLook,
        val tram: Boolean
    )

    private val cache = mutableMapOf<Key, BitmapDrawable>()

    fun get(
        context: Context,
        closest: Boolean,
        bearing: Float?,
        route: String,
        look: BusLook,
        tram: Boolean
    ): BitmapDrawable {
        val bearingBucket = bearing?.let {
            val normalized = ((it % 360f) + 360f) % 360f
            (((normalized + 11.25f) / 22.5f).toInt() % 16)
        } ?: -1
        return cache.getOrPut(Key(closest, bearingBucket, route, look, tram)) {
            MapMarkers.createBusDirectionMarker(
                context,
                closest,
                bearingBucket.takeIf { it >= 0 }?.times(22.5f),
                route,
                look,
                tram = tram
            )
        }
    }

    fun clear() = cache.clear()
}

internal object MapMarkers {
    // A tram marker is this many times its bus circle's radius, wide and tall.
    private const val TRAM_WIDTH = 0.8f
    private const val TRAM_HEIGHT = 1.3f
    private const val LATE_PALENESS = 0.3f

    fun createBusDirectionMarker(
        context: Context,
        closest: Boolean,
        bearing: Float?,
        route: String,
        look: BusLook,
        @ColorInt busColour: Int = MapColors.load(context).buses.color(MapTheme.isNight(context)),
        tram: Boolean = false
    ): BitmapDrawable {
        val density = context.resources.displayMetrics.density
        val lines = busLabelLines(route)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
        paint.textSize = busLabelTextDp(closest, lines) * density
        paint.textAlign = Paint.Align.CENTER
        // A long name makes the marker bigger, not the writing smaller.
        val ring = 2f * density
        val labelDiameter = 2f * (busLabelRadius(lines.map(paint::measureText), paint.textSize) +
            ring + 0.5f * density)
        val busDiameter = max((if (closest) 30f else 21f) * density, labelDiameter)
        val busRadius = busDiameter / 2f
        // The bus drawn as a teardrop: its circle runs out to a point the way it is going, like a
        // compass needle, and stays a plain circle when the way is unknown.
        val nose = max(busRadius * 0.55f, 6f * density)
        // A tram is a rounded rectangle, so it cannot be taken for a round bus. It lies along the
        // road the way it is going, and stands upright when the way is unknown. The name stays
        // upright whichever way the body lies, so the body is made wide enough for it at any turn,
        // and then stretched to stay longer than it is wide.
        val halfWidth = if (tram) max(busRadius * TRAM_WIDTH, labelDiameter / 2f) else busRadius
        val halfHeight = if (tram) max(busRadius * TRAM_HEIGHT, halfWidth * 1.4f) else busRadius
        val corner = busRadius * 0.3f
        // Turned, a tram reaches as far as its diagonal, or as far as its nose ahead of it.
        val extent = (if (tram) max(hypot(halfWidth, halfHeight), halfHeight + nose)
            else busRadius + nose) + ring
        val bitmapSize = (extent * 2f).roundToInt()
        val bitmap = Bitmap.createBitmap(bitmapSize, bitmapSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val center = bitmapSize / 2f
        // A late fix is paled towards the map's own colour, but stays solid.
        val color = ColorUtils.blendARGB(busColour,
            context.getColor(R.color.map_loading), if (look == BusLook.LATE) LATE_PALENESS else 0f)
        val outlined = look == BusLook.ESTIMATED

        val outline = Path().apply {
            if (tram) {
                addRoundRect(center - halfWidth + ring / 2f, center - halfHeight + ring / 2f,
                    center + halfWidth - ring / 2f, center + halfHeight - ring / 2f,
                    corner, corner, Path.Direction.CW)
            } else addCircle(center, center, busRadius - ring / 2f, Path.Direction.CW)
        }
        bearing?.let {
            val angle = Math.toRadians(it.toDouble() - 90.0)
            fun at(radians: Double, distance: Float) = Pair(
                center + cos(radians).toFloat() * distance,
                center + sin(radians).toFloat() * distance)
            if (tram) {
                // Drawn heading north, then turned: the nose runs out from the middle of the front.
                val boxY = halfHeight - ring / 2f
                val shoulder = halfWidth * 0.55f
                val front = center - boxY + corner * 0.5f
                outline.op(Path().apply {
                    moveTo(center, center - boxY - nose)
                    lineTo(center - shoulder, front)
                    lineTo(center + shoulder, front)
                    close()
                }, Path.Op.UNION)
                outline.transform(Matrix().apply { setRotate(it, center, center) })
                return@let
            }
            // A bus's sides leave its circle where they meet it smoothly (tangents from the tip).
            val bodyEdge = busRadius - ring / 2f
            val baseRadius = busRadius - ring / 2f
            val tipDistance = bodyEdge + nose
            val spread = acos((baseRadius / tipDistance).toDouble())
            val (tipX, tipY) = at(angle, tipDistance)
            val (leftX, leftY) = at(angle - spread, baseRadius)
            val (rightX, rightY) = at(angle + spread, baseRadius)
            outline.op(Path().apply {
                moveTo(tipX, tipY)
                lineTo(leftX, leftY)
                lineTo(center, center)
                lineTo(rightX, rightY)
                close()
            }, Path.Op.UNION)
        }

        // Filled, not outlined: a white face with a thin ring was lost among the streets and parks.
        paint.style = Paint.Style.FILL
        paint.color = if (outlined) context.getColor(R.color.map_face) else color
        canvas.drawPath(outline, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = ring
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = if (outlined) color else context.getColor(R.color.bus_ring)
        canvas.drawPath(outline, paint)

        paint.style = Paint.Style.FILL
        paint.color = if (outlined) color else context.getColor(R.color.bus_text)
        lines.forEachIndexed { index, line ->
            val offset = (index - (lines.size - 1) / 2f) * paint.textSize
            canvas.drawText(line, center, center + offset - (paint.ascent() + paint.descent()) / 2, paint)
        }
        return BitmapDrawable(context.resources, bitmap)
    }

    /** The rider's dot, in the colour they chose: a white ring and a soft halo of the same colour. */
    fun youMarkerIcon(
        context: Context,
        @ColorInt colour: Int = MapColors.load(context).position.color(MapTheme.isNight(context))
    ): Drawable {
        val density = context.resources.displayMetrics.density
        fun dot(@ColorInt fill: Int, sizeDp: Int) = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            val size = (sizeDp * density).roundToInt()
            setSize(size, size)
        }
        return LayerDrawable(arrayOf(
            dot(ColorUtils.setAlphaComponent(colour, 0x40), 40),
            dot(Color.WHITE, 22),
            dot(colour, 16))).apply {
            for (layer in 1..2) setLayerGravity(layer, Gravity.CENTER)
        }
    }

    /** A colour the other row already wears is shown faded and struck through, like a sold-out size. */
    fun takenSwatch(context: Context, @ColorInt colour: Int): BitmapDrawable {
        val density = context.resources.displayMetrics.density
        val side = (32 * density).roundToInt()
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val ring = 2 * density
        paint.style = Paint.Style.FILL
        paint.color = ColorUtils.setAlphaComponent(colour, 0x40)
        canvas.drawCircle(side / 2f, side / 2f, side / 2f - ring / 2, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = ring
        paint.color = colour
        canvas.drawCircle(side / 2f, side / 2f, side / 2f - ring / 2, paint)
        val inset = side * 0.15f
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 2.5f * density
        paint.color = context.getColor(R.color.ink)
        canvas.drawLine(side - inset, inset, inset, side - inset, paint)
        return BitmapDrawable(context.resources, bitmap)
    }

    fun stopDotIcon(context: Context, @ColorInt ring: Int, sizeDp: Int): Drawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(context.getColor(R.color.map_face))
            setStroke((1.5f * density).roundToInt(), ring)
            val size = (sizeDp * density).roundToInt()
            setSize(size, size)
        }
    }

    fun journeyStopIcon(context: Context, @ColorInt color: Int, sizeDp: Int): Drawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke((2 * density).roundToInt(), context.getColor(R.color.map_casing))
            val size = (sizeDp * density).roundToInt()
            setSize(size, size)
        }
    }

    fun customStartIcon(context: Context): Drawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(context.getColor(R.color.deep_green))
            setStroke((3 * density).roundToInt(), context.getColor(R.color.map_casing))
            val size = (20 * density).roundToInt()
            setSize(size, size)
        }
    }
}
