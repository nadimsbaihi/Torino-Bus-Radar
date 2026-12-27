package it.mato.livebus

import android.app.AlertDialog
import android.content.DialogInterface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.CheckedTextView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import it.mato.livebus.databinding.DialogBusFilterBinding
import it.mato.livebus.databinding.DialogMapColorsBinding
import it.mato.livebus.databinding.DialogPickStartBinding
import it.mato.livebus.databinding.DialogSavePlaceBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.util.GeoPoint
import kotlin.math.roundToInt

internal fun MainActivity.chooseMapLayer() {
    val current = MapLayer.load(this)
    val names = MapLayer.entries.map { getString(when (it) {
        MapLayer.STREETS -> R.string.map_layer_streets
        MapLayer.SATELLITE -> R.string.map_layer_satellite
        MapLayer.HYBRID -> R.string.map_layer_hybrid
    }) }
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.map_layer)
        .setSingleChoiceItems(names.toTypedArray(), current.ordinal) { dialog, which ->
            val chosen = MapLayer.entries[which]
            if (chosen != current) {
                MapLayer.save(this, chosen)
                showMapLayer(chosen)
                showMenuValues()
            }
            dialog.dismiss()
        }
        .setNegativeButton(R.string.close, null)
        .show()
}

/** Lets the rider point the three live feeds at their own GTFS-realtime URLs; blank means GTT's. */
internal fun MainActivity.chooseDataSource() {
    val labels = mapOf(
        DataSource.Feed.POSITIONS to R.string.data_source_positions,
        DataSource.Feed.TRIP_UPDATES to R.string.data_source_trip_updates,
        DataSource.Feed.ALERTS to R.string.data_source_alerts)
    val pad = (20 * resources.displayMetrics.density).toInt()
    val column = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, 0)
    }
    val live = MaterialCheckBox(this).apply {
        setText(R.string.data_source_mato_live)
        isChecked = DataSource.matoLive()
    }
    column.addView(live)
    // Three addresses few riders have any use for: out of the way unless they are in use.
    val advanced = MaterialCheckBox(this).apply {
        setText(R.string.data_source_advanced)
        isChecked = DataSource.hasCustomUrls()
    }
    column.addView(advanced)
    val feeds = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = if (advanced.isChecked) View.VISIBLE else View.GONE
    }
    advanced.setOnCheckedChangeListener { _, checked -> feeds.visibility = if (checked) View.VISIBLE else View.GONE }
    feeds.addView(TextView(this).apply { setText(R.string.data_source_hint) })
    column.addView(feeds)
    val fields = labels.mapValues { (feed, label) ->
        val layout = TextInputLayout(this).apply {
            hint = getString(label)
            placeholderText = feed.default
        }
        val edit = TextInputEditText(layout.context).apply {
            setText(DataSource.customUrl(feed))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        layout.addView(edit)
        feeds.addView(layout)
        edit
    }
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.data_source)
        .setView(ScrollView(this).apply { addView(column) })
        .setPositiveButton(R.string.save, null)
        .setNeutralButton(R.string.data_source_reset) { _, _ -> applyDataSource(emptyMap(), BuildConfig.MATO_LIVE_DEFAULT) }
        .setNegativeButton(R.string.close, null)
        .create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            // Unticked, the addresses are no longer wanted, whatever is still written in them.
            val urls = fields.mapValues { if (advanced.isChecked) it.value.text.toString().trim() else "" }
            val bad = fields.entries.firstOrNull { (feed, edit) ->
                urls.getValue(feed).isNotEmpty() && !DataSource.isValid(urls.getValue(feed)).also { ok ->
                    if (!ok) edit.error = getString(R.string.data_source_invalid)
                }
            }
            if (bad == null) { applyDataSource(urls, live.isChecked); dialog.dismiss() }
        }
    }
    dialog.show()
}

internal fun MainActivity.applyDataSource(urls: Map<DataSource.Feed, String>, matoLive: Boolean) {
    DataSource.save(this, urls, matoLive)
    repository.reset()
    showMenuValues()
    startRefreshing(forceRefresh = true)
}

internal fun MainActivity.chooseAppearance() {
    val current = Appearance.load(this)
    val names = Appearance.entries.map { getString(when (it) {
        Appearance.SYSTEM -> R.string.appearance_system
        Appearance.LIGHT -> R.string.appearance_light
        Appearance.DARK -> R.string.appearance_dark
    }) }
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.appearance)
        .setSingleChoiceItems(names.toTypedArray(), current.ordinal) { dialog, which ->
            dialog.dismiss()
            val chosen = Appearance.entries[which]
            if (chosen != current) {
                Appearance.save(this, chosen)
                // Switching recreates this activity, which rebuilds the map in the new theme.
                Appearance.apply(this)
            }
        }
        .setNegativeButton(R.string.close, null)
        .show()
}

/**
 * The buses' colour and the rider's, picked from a row each under a preview of how they look on
 * the map. A colour too like the other row's choice is greyed out, so the two always differ.
 */
internal fun MainActivity.chooseMapColors() {
    val night = MapTheme.isNight(this)
    val density = resources.displayMetrics.density
    var chosen = MapColors.load(this)
    val view = DialogMapColorsBinding.inflate(layoutInflater)
    lateinit var refresh: () -> Unit

    fun swatches(row: LinearLayout, options: List<MarkerColor>, takenBy: Int, pick: (MarkerColor) -> MapColors?) {
        row.removeAllViews()
        options.forEach { option ->
            val next = pick(option)
            val selected = next == chosen
            row.addView(ImageView(this).apply {
                val size = (44 * density).roundToInt()
                layoutParams = LinearLayout.LayoutParams(0, size, 1f)
                setImageDrawable(if (next == null) MapMarkers.takenSwatch(this@chooseMapColors, option.color(night))
                    else GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(option.color(night))
                        // The chosen colour wears a ring, like a selected chip.
                        if (selected) setStroke((3 * density).roundToInt(), getColor(R.color.ink))
                        val dot = ((if (selected) 40 else 32) * density).roundToInt()
                        setSize(dot, dot)
                    })
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = if (next == null) "${getString(option.label)}, ${getString(takenBy)}"
                    else getString(option.label)
                isSelected = selected
                isEnabled = next != null
                setOnClickListener {
                    chosen = next ?: return@setOnClickListener
                    refresh()
                }
            })
        }
    }

    refresh = {
        view.busPreview.setImageDrawable(MapMarkers.createBusDirectionMarker(this, false, 45f, "4", BusLook.LIVE,
            chosen.buses.color(night)))
        view.youPreview.setImageDrawable(MapMarkers.youMarkerIcon(this, chosen.position.color(night)))
        swatches(view.busSwatches, MapColors.BUS_OPTIONS, R.string.map_colors_taken_by_you) { colour ->
            chosen.copy(buses = colour).takeUnless { MapColors.clash(colour, chosen.position) }
        }
        swatches(view.youSwatches, MapColors.POSITION_OPTIONS, R.string.map_colors_taken_by_buses) { colour ->
            chosen.copy(position = colour).takeUnless { MapColors.clash(chosen.buses, colour) }
        }
    }
    refresh()

    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.map_colors)
        .setView(view.root)
        .setPositiveButton(R.string.map_colors_apply) { _, _ ->
            MapColors.save(this, chosen)
            busIcons.clear()
            renderVehicles()
            showMenuValues()
        }
        .setNegativeButton(R.string.cancel_choice, null)
        .show()
}

/** Every line in the timetable, in reading order. */
internal fun MainActivity.allBusLines() = BusFilter.sorted(transitIndex.patterns.map { it.route })

/**
 * The lines to show on the map, ticked in a list; the ones left unticked are hidden. The search box
 * narrows the list, and Select all / Deselect all then act on the lines left in it.
 */
internal fun MainActivity.chooseBusLines() {
    // The timetable of lines is several megabytes: read off the main thread if not yet read.
    lifecycleScope.launch {
        val lines = withContext(Dispatchers.Default) { allBusLines() }
        if (!isFinishing && !isDestroyed) showBusLinesDialog(lines)
    }
}

internal fun MainActivity.showBusLinesDialog(lines: List<String>) {
    val ticked = lines.filterTo(HashSet()) { it !in BusFilter.hidden(this) }
    val view = DialogBusFilterBinding.inflate(layoutInflater)
    var listed = lines
    val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_multiple_choice, mutableListOf<String>()) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            (super.getView(position, convertView, parent) as CheckedTextView).also {
                it.isChecked = getItem(position) in ticked
            }
    }
    fun show(query: String) {
        listed = BusFilter.matching(lines, query)
        adapter.clear()
        adapter.addAll(listed)
        view.noLines.visibility = if (listed.isEmpty()) View.VISIBLE else View.GONE
    }
    view.lineList.adapter = adapter
    view.lineList.setOnItemClickListener { _, _, position, _ ->
        val line = adapter.getItem(position) ?: return@setOnItemClickListener
        if (!ticked.remove(line)) ticked.add(line)
        adapter.notifyDataSetChanged()
    }
    view.selectAllLines.setOnClickListener { ticked.addAll(listed); adapter.notifyDataSetChanged() }
    view.deselectAllLines.setOnClickListener { ticked.removeAll(listed.toSet()); adapter.notifyDataSetChanged() }
    view.lineSearch.doAfterTextChanged { show(it?.toString().orEmpty()) }
    show("")

    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.bus_filter)
        .setView(view.root)
        .setPositiveButton(R.string.map_colors_apply) { _, _ ->
            val hidden = lines.filterNot { it in ticked }.toSet()
            val changed = hidden != BusFilter.hidden(this)
            BusFilter.saveHidden(this, hidden)
            // Also redraws the map, without a bus that was just hidden and its course. With one line
            // alone on show the choice would change nothing to be seen, so that ends.
            if (changed && shownLine != null) clearShownLine() else clearHighlightedCourse()
            showMenuValues()
        }
        .setNegativeButton(R.string.cancel_choice, null)
        .show()
}

/** How early to be at the stop; the choice is kept for next time. */
internal fun MainActivity.chooseSpareTime() {
    val options = AlertPreferences.SPARE_MINUTES
    val selected = options.indexOf(AlertPreferences.spareMinutes(this))
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.spare_title)
        .setSingleChoiceItems(
            options.map { getString(R.string.spare_option, it) }.toTypedArray(), selected
        ) { dialog, which ->
            AlertPreferences.setSpareMinutes(this, options[which])
            updateAlertButton()
            dialog.dismiss()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

/** Names a place, or renames or removes one already named. */
internal fun MainActivity.showSavedPlaceDialog(place: SavedPlace, isNew: Boolean) {
    val form = DialogSavePlaceBinding.inflate(layoutInflater)
    val wasShowing = isNew || currentSavedPlace()?.id == place.id
    form.savePlaceAddress.text = place.address.ifBlank {
        getString(R.string.map_pin_location, MapPin.format(place.latitude, place.longitude))
    }
    // A pin is only known by its coordinates, which make a poor name.
    form.savePlaceName.setText(if (MapPin.parse(place.name) != null) "" else place.name)
    form.savePlaceName.selectAll()
    val builder = MaterialAlertDialogBuilder(this)
        .setTitle(if (isNew) R.string.save_place_title else R.string.edit_saved_place)
        .setView(form.root)
        .setPositiveButton(R.string.save, null)
        .setNegativeButton(android.R.string.cancel, null)
    if (!isNew) builder.setNeutralButton(R.string.remove, null)
    val dialog = builder.create()

    fun save() {
        val named = place.copy(name = SavedPlaces.clean(form.savePlaceName.text.toString()))
        val problem = savedPlaces.save(named)
        if (problem != null) {
            form.savePlaceNameLayout.error = getString(when (problem) {
                SavedPlaces.NameProblem.BLANK -> R.string.place_name_required
                SavedPlaces.NameProblem.TAKEN -> R.string.place_name_taken
            })
            return
        }
        dialog.dismiss()
        onPlaceSaved(named, showing = wasShowing)
    }
    dialog.setOnShowListener {
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { save() }
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
            dialog.dismiss()
            removeSavedPlace(place)
        }
    }
    form.savePlaceName.setOnEditorActionListener { _, _, _ -> save(); true }
    form.savePlaceName.doAfterTextChanged { form.savePlaceNameLayout.error = null }
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    dialog.show()
}

internal fun MainActivity.pickSavedStart() {
    val places = savedPlaces.all()
    if (places.isEmpty()) {
        snackbar(R.string.no_saved_places, Snackbar.LENGTH_LONG).show()
        return
    }
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.saved_places_title)
        .setItems(places.map { it.label }.toTypedArray()) { _, position ->
            chooseStart(CustomStart(places[position].name,
                GeoPoint(places[position].latitude, places[position].longitude)))
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

internal fun MainActivity.pickRecentStart() {
    val places = recentSuggestions()
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.start_pick_recent)
        .setItems(places.map { it.name }.toTypedArray()) { _, position ->
            chooseStart(CustomStart(places[position].name,
                GeoPoint(places[position].latitude, places[position].longitude)))
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

internal fun MainActivity.searchForStart() {
    val form = DialogPickStartBinding.inflate(layoutInflater)
    val adapter = placeSuggestions(withLines = false)
    form.pickStartInput.setAdapter(adapter)
    form.pickStartInput.threshold = 2
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.start_pick_search)
        .setView(form.root)
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    fun pick(place: OfflinePlace) {
        dialog.dismiss()
        chooseStart(CustomStart(place.name, GeoPoint(place.latitude, place.longitude)))
    }
    form.pickStartInput.setOnItemClickListener { _, _, position, _ -> adapter.getItem(position)?.let(::pick) }
    form.pickStartInput.setOnEditorActionListener { _, _, _ ->
        val query = form.pickStartInput.text.toString().trim()
        if (query.isNotEmpty()) lifecycleScope.launch {
            val matches = withContext(Dispatchers.IO) { suggestionsFor(query, withLines = false) }
            if (!dialog.isShowing || form.pickStartInput.text.toString().trim() != query) return@launch
            (bestMatch(matches, query) ?: matches.firstOrNull { it.kind != NOTHING_KIND })?.let(::pick)
        }
        true
    }
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    dialog.show()
    // Nothing typed offers the saved places and recent destinations, as the search box does.
    form.pickStartInput.setOnClickListener {
        if (form.pickStartInput.text.isNullOrBlank()) adapter.filter.filter("") {
            // The list comes a moment later, when the dialog may be gone.
            if (dialog.isShowing) form.pickStartInput.showDropDown()
        }
    }
}
