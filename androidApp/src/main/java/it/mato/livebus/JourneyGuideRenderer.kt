package it.mato.livebus

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.DynamicDrawableSpan
import android.text.style.ImageSpan
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.widget.ImageViewCompat
import it.mato.livebus.databinding.ItemJourneyStepBinding
import org.osmdroid.util.GeoPoint
import kotlin.math.roundToInt

/** Draws a [JourneyGuide]'s step list and icon-prefixed notes inside the journey sheet. */
internal object JourneyGuideRenderer {
    fun render(
        context: Context,
        inflater: LayoutInflater,
        stepsContainer: LinearLayout,
        notesView: TextView,
        guide: JourneyGuide,
        onDirections: (target: GeoPoint, origin: GeoPoint?) -> Unit
    ) {
        // The same steps with newer times keep their rows: a rebuilt list would lose TalkBack's place in it.
        val shape = guide.steps.map { Triple(it.kind, it.getOff, it.target != null) }
        val keep = stepsContainer.childCount == guide.steps.size && stepsContainer.getTag(R.id.journeySteps) == shape
        if (!keep) stepsContainer.removeAllViews()
        stepsContainer.setTag(R.id.journeySteps, shape)
        var railIn: Rail? = null
        guide.steps.forEachIndexed { index, step ->
            val row = if (keep) ItemJourneyStepBinding.bind(stepsContainer.getChildAt(index))
                else ItemJourneyStepBinding.inflate(inflater, stepsContainer, false)
            setText(row.stepText, step.text)
            setText(row.stepDetail, step.detail.orEmpty())
            row.stepDetail.setCompoundDrawablesRelative(
                if (step.timed) sizedIcon(context, R.drawable.ic_schedule, row.stepDetail.textSize, R.color.muted) else null,
                null, null, null)
            row.stepDetail.visibility = if (step.detail == null) View.GONE else View.VISIBLE
            row.stepIcon.setImageResource(when {
                step.getOff -> R.drawable.ic_get_off
                step.kind == StepKind.WALK -> R.drawable.ic_walk
                step.kind == StepKind.TRANSFER -> R.drawable.ic_transfer
                step.kind == StepKind.TRAIN -> R.drawable.ic_train
                step.kind == StepKind.METRO -> R.drawable.ic_metro
                else -> R.drawable.ic_bus
            })
            ImageViewCompat.setImageTintList(row.stepIcon, ColorStateList.valueOf(stepColor(context, step.kind)))
            val railOut = if (index == guide.steps.lastIndex) null else railAfter(context, step)
            paintRail(context, row.stepRailAbove, railIn)
            paintRail(context, row.stepRailBelow, railOut)
            railIn = railOut
            step.target?.let { target ->
                row.stepDirections.visibility = View.VISIBLE
                row.stepDirections.contentDescription = context.getString(R.string.step_directions_for,
                    listOfNotNull(step.text, step.detail).joinToString(", "))
                row.stepDirections.setOnClickListener { onDirections(target, step.origin) }
            }
            if (!keep) stepsContainer.addView(row.root)
        }
        // The notes are read out when they change, so not when a redraw says the same again.
        val notes = notesText(context, notesView.textSize, guide.notes)
        if (notesView.text.toString() != notes.toString()) notesView.text = notes
        notesView.visibility = if (guide.notes.isEmpty()) View.GONE else View.VISIBLE
    }

    /** Setting a text that has not changed still lays the row out again and tells TalkBack it did. */
    private fun setText(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
    }

    /** Each note on its own line, behind an icon the height of the text that says what it is about. */
    fun notesText(context: Context, size: Float, notes: List<JourneyNote>): CharSequence {
        val align = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) DynamicDrawableSpan.ALIGN_CENTER
            else DynamicDrawableSpan.ALIGN_BOTTOM
        return SpannableStringBuilder().apply {
            notes.forEachIndexed { index, note ->
                if (index > 0) append("\n")
                append(" ", ImageSpan(sizedIcon(context, note.icon, size, R.color.deep_green), align),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append("  ").append(note.text)
            }
        }
    }

    fun appendNote(notesView: TextView, note: String) {
        val current = notesView.text
        notesView.text =
            if (current.isEmpty()) note else SpannableStringBuilder(current).append("\n").append(note)
        notesView.visibility = View.VISIBLE
    }

    fun sizedIcon(context: Context, icon: Int, sizePx: Float, tint: Int): Drawable =
        requireNotNull(AppCompatResources.getDrawable(context, icon)).mutate().apply {
            setBounds(0, 0, sizePx.roundToInt(), sizePx.roundToInt())
            setTint(context.getColor(tint))
        }

    @ColorInt private fun stepColor(context: Context, kind: StepKind) = context.getColor(when (kind) {
        StepKind.TRAIN -> R.color.train_blue
        StepKind.METRO -> R.color.metro_red
        else -> R.color.deep_green
    })

    /** How the thread between two steps is drawn: a ride in its line's colour, a walk thin and grey. */
    private class Rail(@ColorInt val color: Int, val widthDp: Int)

    /** Boarding starts a ride, so the thread below it is the vehicle's; anything else leads on foot. */
    private fun railAfter(context: Context, step: JourneyStep): Rail =
        if (!step.getOff && step.kind != StepKind.WALK)
            Rail(stepColor(context, step.kind), 4)
        else Rail(context.getColor(R.color.line), 2)

    private fun paintRail(context: Context, view: View, rail: Rail?) {
        if (rail == null) {
            view.visibility = View.INVISIBLE
            return
        }
        view.visibility = View.VISIBLE
        view.setBackgroundColor(rail.color)
        val widthPx = (rail.widthDp * context.resources.displayMetrics.density).roundToInt()
        if (view.layoutParams.width != widthPx) {
            view.layoutParams = view.layoutParams.apply { width = widthPx }
        }
    }
}
