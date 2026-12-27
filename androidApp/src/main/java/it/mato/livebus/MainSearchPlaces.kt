package it.mato.livebus

import org.osmdroid.views.overlay.infowindow.InfoWindow
import it.mato.livebus.databinding.ItemSavedPlaceBinding
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import android.view.inputmethod.InputMethodManager
import android.text.TextUtils
import android.content.Context
import android.content.res.ColorStateList
import android.database.DataSetObserver
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Filter
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import it.mato.livebus.databinding.ItemPlaceSuggestionBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.util.UUID

private const val MAX_SUGGESTIONS = 12
private const val LESS_WALKING = "less_walking"
private const val MAX_LINE_SUGGESTIONS = 3
internal const val LINE_KIND = "line"
/** A suggestion that is only the message that there is none. */
internal const val NOTHING_KIND = "nothing"
private val LINE_QUERY = Regex("""(?:linea|line|bus|tram|route)\s+(\S.*)""", RegexOption.IGNORE_CASE)

/** What the search offers for [query]: lines, then the rider's own places, then the bundled city. Off the main thread. */
internal fun MainActivity.suggestionsFor(query: String, withLines: Boolean): List<OfflinePlace> {
    // Nothing typed lists every saved place; one letter is too vague to search, one digit can be a line.
    if (query.isBlank()) return SavedPlaces.merge(savedPlaces.all(), recentSuggestions(), query, MAX_SUGGESTIONS)
    val lines = if (withLines) lineSuggestions(query) else emptyList()
    if (query.trim().length < 2) return lines
    val found = try {
        PlaceSuggestion.collapseNearby(
            offlineCity.search(query, currentLocation.latitude, currentLocation.longitude))
    } catch (error: Exception) {
        Log.e(MainActivity.TAG, "Offline destination search failed", error)
        return SavedPlaces.merge(savedPlaces.search(query), emptyList(), query, MAX_SUGGESTIONS)
    }
    val matches = lines + SavedPlaces.merge(savedPlaces.search(query), found, query, MAX_SUGGESTIONS - lines.size)
    if (matches.isNotEmpty() || query.trim().length < 3) return matches
    return listOf(OfflinePlace(query, query, 0.0, 0.0, NOTHING_KIND, false))
}

/** The lines "4", "linea 4" or "star 1" may mean: that one first, then a few that start the same. */
private fun MainActivity.lineSuggestions(query: String): List<OfflinePlace> {
    val asked = LINE_QUERY.matchEntire(query.trim())
    val wanted = (asked?.groupValues?.get(1) ?: query).filterNot(Char::isWhitespace)
    if (wanted.isEmpty() || (asked == null && !wanted[0].isDigit() && wanted.length < 3)) return emptyList()
    val lines = try { allBusLines() } catch (error: Exception) {
        Log.w(MainActivity.TAG, "Lines could not be searched", error)
        return emptyList()
    }
    return BusFilter.startingWith(lines, wanted).take(MAX_LINE_SUGGESTIONS).map { line ->
        OfflinePlace(line, line, 0.0, 0.0, LINE_KIND, line.filterNot(Char::isWhitespace).equals(wanted, ignoreCase = true))
    }
}

/** How far a place is from the rider, when they are somewhere known. */
private fun MainActivity.metresAway(place: OfflinePlace): Float? {
    if (originLocation == null || place.kind == LINE_KIND || place.kind == NOTHING_KIND) return null
    return GeoPoint(place.latitude, place.longitude).distanceToAsDouble(currentLocation).toFloat()
}

/**
 * Enter: goes to what was typed when that is one place, or the best match that starts with it. When
 * nothing fits that well the suggestions stay up to choose from, rather than an error over the map,
 * unless there is something else to try, in [onNothing].
 */
internal fun MainActivity.submitSearch(
    others: List<String> = emptyList(),
    onNothing: (() -> Unit)? = null,
    withLines: Boolean = others.isEmpty()
) {
    val query = binding.destinationInput.text.toString().trim()
    if (query.isBlank() || lastGeocodedAddress?.first == query || MapPin.parse(query) != null) {
        findDestinationRoute()
        return
    }
    lifecycleScope.launch {
        for (attempt in listOf(query) + others) {
            val matches = withContext(Dispatchers.IO) { suggestionsFor(attempt, withLines = withLines) }
            // Typed on meanwhile: that is a new question.
            if (binding.destinationInput.text.toString().trim() != query) return@launch
            val pick = bestMatch(matches, attempt) ?: continue
            binding.destinationInput.dismissDropDown()
            chooseDestination(pick)
            return@launch
        }
        if (onNothing != null) {
            onNothing()
            return@launch
        }
        binding.destinationInput.requestFocus()
        // Setting the list again shows it even after it was dismissed.
        destinationAdapter.filter.filter(query) {
            val input = binding.destinationInput
            if (!isFinishing && !isDestroyed && input.isAttachedToWindow &&
                input.hasFocus() && input.text.toString().trim() == query) input.showDropDown()
        }
    }
}

/** The place Enter goes to: one named exactly so, the only one, or the first whose name starts so. */
internal fun bestMatch(matches: List<OfflinePlace>, query: String): OfflinePlace? {
    val places = matches.filter { it.kind != NOTHING_KIND }
    val wanted = SavedPlaces.key(query)
    return places.firstOrNull { it.exactMatch } ?: places.singleOrNull()
        ?: places.firstOrNull { it.kind != LINE_KIND && wanted.isNotEmpty() && SavedPlaces.key(it.name).startsWith(wanted) }
}

/** The search suggestions: the rider's saved places first, then the bundled city. */
internal fun MainActivity.placeSuggestions(withLines: Boolean = true): ArrayAdapter<OfflinePlace> {
    val activity = this
    return object : ArrayAdapter<OfflinePlace>(
        activity, android.R.layout.simple_dropdown_item_1line
    ) {
        private val searchFilter = object : Filter() {
            override fun performFiltering(constraint: CharSequence?): FilterResults {
                val matches = suggestionsFor(constraint?.toString().orEmpty(), withLines)
                return FilterResults().apply { values = matches; count = matches.size }
            }

            override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                @Suppress("UNCHECKED_CAST")
                val matches = results?.values as? List<OfflinePlace> ?: emptyList()
                setNotifyOnChange(false)
                clear()
                addAll(matches)
                notifyDataSetChanged()
            }

            override fun convertResultToString(resultValue: Any?) =
                (resultValue as? OfflinePlace)?.label.orEmpty()
        }

        // The row that says nothing was found is there to be read, not picked.
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = getItem(position)?.kind != NOTHING_KIND

        override fun getFilter(): Filter = searchFilter

        // Each suggestion says what kind of place it is, so a saved place, a stop and an address differ at a glance.
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.let(ItemPlaceSuggestionBinding::bind)
                ?: ItemPlaceSuggestionBinding.inflate(layoutInflater, parent, false)
            val suggestion = (getItem(position) ?: return row.root).let { place ->
                PlaceSuggestion.of(activity, place, metresAway(place))
            }
            row.suggestionIcon.setImageResource(suggestion.icon)
            ImageViewCompat.setImageTintList(row.suggestionIcon, ColorStateList.valueOf(getColor(R.color.deep_green)))
            row.suggestionName.text = suggestion.title
            row.suggestionDetail.text = suggestion.detail
            row.suggestionDetail.visibility = if (suggestion.detail.isEmpty()) View.GONE else View.VISIBLE
            return row.root
        }
    }
}

internal fun MainActivity.setupDestinationPicker() {
    val adapter = placeSuggestions()
    destinationAdapter = adapter
    binding.destinationInput.setAdapter(adapter)
    // From the first digit on: line 4 is one digit long.
    binding.destinationInput.threshold = 1
    // The list shows once filtering is done, after the adapter changes; check the bar's corners then.
    adapter.registerDataSetObserver(object : DataSetObserver() {
        override fun onChanged() { binding.searchCard.post(::joinSearchBarToSuggestions) }
        override fun onInvalidated() { binding.searchCard.post(::joinSearchBarToSuggestions) }
    })
    binding.destinationInput.setOnDismissListener { joinSearchBarToSuggestions() }
    binding.destinationInput.doAfterTextChanged {
        binding.destinationLayout.error = null
        refreshSavedPlaceButton()
        updateRouteCard()
    }
    // An empty search box offers the saved places. The clear-text icon relies on the
    // field's own focus listener, so keep it and add to it.
    val keepClearIconInSync = binding.destinationInput.onFocusChangeListener
    binding.destinationInput.setOnFocusChangeListener { view, focused ->
        keepClearIconInSync?.onFocusChange(view, focused)
        if (focused) showSavedSuggestions()
    }
    binding.destinationInput.setOnClickListener { showSavedSuggestions() }
    binding.savedPlaceButton.setOnClickListener { onSavedPlaceButton() }
    binding.savedPlaceButton.setOnLongClickListener {
        it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        showAllSavedPlaces()
        true
    }
    binding.destinationInput.setOnItemClickListener { _, _, position, _ ->
        adapter.getItem(position)?.let(::chooseDestination)
    }
    binding.destinationInput.setOnEditorActionListener { _, _, _ ->
        submitSearch()
        true
    }
}

/**
 * What picking a suggestion does: a line shows on the map, a stop lists its next buses (from where it
 * can be gone to as well), and anything else becomes the destination.
 */
internal fun MainActivity.chooseDestination(place: OfflinePlace) {
    if (place.kind == LINE_KIND) {
        binding.destinationInput.setText("", false)
        hideKeyboard()
        showOnlyLine(place.name, frame = true)
        return
    }
    val stop = place.kind == StopDirectory.BUS_STOP ||
        (place.kind == SavedPlace.KIND && savedPlaces.byName(place.name)?.stopId != null)
    if (!stop) return planTo(place)
    lifecycleScope.launch {
        val opened = try {
            openAsStop(place)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(MainActivity.TAG, "Could not open the stop", error)
            false
        }
        if (!opened) planTo(place)
    }
}

internal fun MainActivity.hideKeyboard() {
    getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(binding.root.windowToken, 0)
    binding.destinationInput.clearFocus()
}

/** Makes [place] the destination and plans a journey there. */
internal fun MainActivity.planTo(place: OfflinePlace) {
    lastGeocodedAddress = place.name to (place.latitude to place.longitude)
    lastResolvedPlace = place
    binding.destinationInput.setText(place.name, false)
    showDestination(place)
}

/** Press and hold the bookmark: every saved place in one list, to pick one. */
internal fun MainActivity.showAllSavedPlaces() {
    val places = savedPlaces.all()
    if (places.isEmpty()) {
        snackbar(R.string.no_saved_places, Snackbar.LENGTH_LONG).show()
        return
    }
    binding.destinationInput.dismissDropDown()
    val rows = object : ArrayAdapter<String>(this, 0, places.map { it.label }) {
        var edit: (SavedPlace) -> Unit = {}
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.let(ItemSavedPlaceBinding::bind)
                ?: ItemSavedPlaceBinding.inflate(layoutInflater, parent, false)
            val place = places[position]
            row.savedPlaceLabel.text = place.label
            row.savedPlaceEdit.contentDescription = getString(R.string.edit_place_named, place.name)
            row.savedPlaceEdit.setOnClickListener { edit(place) }
            return row.root
        }
    }
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.saved_places_title)
        .setAdapter(rows) { _, position ->
            chooseDestination(places[position].asOfflinePlace(exactMatch = true))
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    rows.edit = { place ->
        dialog.dismiss()
        showSavedPlaceDialog(place, isNew = false)
    }
}

/** Forgets where the rider has been, with a moment to change their mind. */
internal fun MainActivity.clearRecentDestinations() {
    val places = recentDestinations.all()
    recentDestinations.clear()
    snackbar(R.string.recents_cleared, Snackbar.LENGTH_LONG).setAction(R.string.undo) {
        places.asReversed().forEach { recentDestinations.add(it.name, it.latitude, it.longitude) }
    }.show()
}

internal fun MainActivity.showDestination(place: OfflinePlace) {
    clearAskedSpot()
    InfoWindow.closeAllInfoWindowsOn(binding.map)
    directDestination = GeoPoint(place.latitude, place.longitude)
    binding.map.overlays.removeAll { it is Marker || it is Polyline }
    addYouMarker()
    addExactDestinationMarker(place.latitude, place.longitude)
    binding.map.controller.setZoom(16.0)
    // Before the map is laid out a move would wait, and then play over the journey's framing.
    if (binding.map.isLayoutOccurred) binding.map.controller.animateTo(directDestination)
    else binding.map.controller.setCenter(directDestination)
    binding.map.invalidate()
    refreshSavedPlaceButton()
    findDestinationRoute()
}

/** A press that lingers is easily an accident: mark the spot and ask there before going. */
internal fun MainActivity.askAboutMapPoint(point: GeoPoint, name: String? = null) {
    clearAskedSpot()
    InfoWindow.closeAllInfoWindowsOn(binding.map)
    val spotTitle = name?.takeIf { it.isNotBlank() }
    val pin = Marker(binding.map).apply {
        position = point
        // The pin's tip, not its middle, marks the spot.
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
        title = spotTitle ?: getString(R.string.map_pin_confirm_title)
        // Coordinates say nothing to most people; they only stand in until the address next to them is found.
        snippet = if (spotTitle != null) getString(R.string.map_pin_confirm_title)
            else MapPin.format(point.latitude, point.longitude)
        icon = destinationPinIcon()
        setInfoWindow(SpotInfoWindow(binding.map,
            onGo = { askedSpot?.position?.let { goToMapPoint(it, askedName) } },
            onCancel = ::clearAskedSpot))
    }
    askedSpot = pin
    askedName = spotTitle
    if (spotTitle == null) nameAskedSpot(pin)
    binding.map.overlays.add(pin)
    pin.showInfoWindow()
    binding.map.controller.animateTo(point)
    binding.map.invalidate()
}

/** Finds what is next to the pin, to ask about "Via Roma 14" rather than about two numbers. */
private fun MainActivity.nameAskedSpot(pin: Marker) {
    val at = pin.position
    lifecycleScope.launch {
        val near = try {
            withContext(Dispatchers.IO) { offlineCity.nearestAddress(at.latitude, at.longitude) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(MainActivity.TAG, "No address for the spot", error)
            null
        } ?: return@launch
        if (askedSpot !== pin) return@launch
        askedName = getString(R.string.near_place, near)
        pin.snippet = TextUtils.htmlEncode(askedName)
        pin.showInfoWindow()
    }
}

internal fun MainActivity.clearAskedSpot() {
    val pin = askedSpot ?: return
    askedSpot = null
    pin.closeInfoWindow()
    binding.map.overlays.remove(pin)
    binding.map.invalidate()
}

/** Press and hold on the map: go there, whether or not the city data has an address for it. */
internal fun MainActivity.goToMapPoint(point: GeoPoint, name: String? = null) {
    if (!name.isNullOrBlank()) {
        planTo(OfflinePlace(name, name, point.latitude, point.longitude, "place", true))
        return
    }
    val text = MapPin.format(point.latitude, point.longitude)
    // Reading the coordinates back is how the usual search finds the pin again, for
    // replanning and for restoring the journey next time.
    val spot = MapPin.parse(text) ?: return
    lastGeocodedAddress = text to spot
    lastResolvedPlace = null
    binding.destinationInput.dismissDropDown()
    binding.destinationInput.setText(text, false)
    showDestination(OfflinePlace(text, text, spot.first, spot.second, "pin", true))
}

/** Recent destinations, minus any the rider has since saved under a name. */
internal fun MainActivity.recentSuggestions(): List<OfflinePlace> {
    val saved = savedPlaces.all()
    return recentDestinations.all().filter { recent ->
        saved.none { it.isAt(recent.latitude, recent.longitude) || SavedPlaces.key(it.name) == SavedPlaces.key(recent.name) }
    }
}

/** While the suggestions show, they hang from the search bar as one card, so the bar's bottom corners square off. */
internal fun MainActivity.joinSearchBarToSuggestions() {
    val card = binding.searchCard
    val radius = resources.getDimension(R.dimen.search_bar_radius)
    val bottom = if (binding.destinationInput.isPopupShowing) 0f else radius
    card.shapeAppearanceModel = card.shapeAppearanceModel.toBuilder()
        .setTopLeftCornerSize(radius).setTopRightCornerSize(radius)
        .setBottomLeftCornerSize(bottom).setBottomRightCornerSize(bottom)
        .build()
}

/** With nothing typed, the search box offers the saved places, then recent destinations. */
internal fun MainActivity.showSavedSuggestions() {
    val input = binding.destinationInput
    if (!input.text.isNullOrBlank() || (savedPlaces.isEmpty() && recentDestinations.all().isEmpty())) return
    destinationAdapter.filter.filter("") {
        if (!isFinishing && !isDestroyed && input.isAttachedToWindow &&
            input.hasFocus() && input.text.isNullOrBlank()) input.showDropDown()
    }
}

/** The saved place the search box shows, whether by its name or by the spot it points to. */
internal fun MainActivity.currentSavedPlace(): SavedPlace? {
    val typed = binding.destinationInput.text.toString().trim()
    if (typed.isEmpty()) return null
    savedPlaces.byName(typed)?.let { return it }
    val spot = lastGeocodedAddress?.takeIf { it.first == typed }?.second ?: return null
    return savedPlaces.at(spot.first, spot.second)
}

internal fun MainActivity.refreshSavedPlaceButton() {
    val saved = currentSavedPlace() != null
    if (saved == savedButtonFilled) return
    savedButtonFilled = saved
    binding.savedPlaceButton.setIconResource(
        if (saved) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark)
    binding.savedPlaceButton.contentDescription = getString(
        if (saved) R.string.edit_saved_place else R.string.save_destination)
}

internal fun MainActivity.onSavedPlaceButton() {
    currentSavedPlace()?.let { showSavedPlaceDialog(it, isNew = false); return }
    val typed = binding.destinationInput.text.toString().trim()
    // Nothing to save: what the rider can want from a bookmark then is the places behind it.
    if (typed.isEmpty()) {
        showAllSavedPlaces()
        return
    }
    lifecycleScope.launch {
        val spot = try {
            geocode(typed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(MainActivity.TAG, "Could not resolve the destination to save", error)
            null
        }
        if (isFinishing || isDestroyed || binding.destinationInput.text.toString().trim() != typed) return@launch
        if (spot == null) {
            binding.destinationLayout.error = getString(R.string.save_needs_known_place)
            return@launch
        }
        val found = lastResolvedPlace?.takeIf { it.name == typed && it.kind != SavedPlace.KIND }
        showSavedPlaceDialog(
            SavedPlace(UUID.randomUUID().toString(), typed, found?.label.orEmpty(),
                spot.first, spot.second),
            isNew = true)
    }
}

internal fun MainActivity.onPlaceSaved(place: SavedPlace, showing: Boolean = true) {
    if (!showing) {
        // Renamed from the list: the search box has nothing to do with it.
        refreshSavedPlaceButton()
        snackbar(getString(R.string.place_saved, place.name), Snackbar.LENGTH_SHORT).show()
        return
    }
    // From now on the search box goes by the new name.
    val coords = place.latitude to place.longitude
    lastGeocodedAddress = place.name to coords
    if (plannedDestination?.second == coords) plannedDestination = place.name to coords
    lastResolvedPlace = place.asOfflinePlace(exactMatch = true)
    binding.destinationInput.setText(place.name, false)
    refreshSavedPlaceButton()
    snackbar(getString(R.string.place_saved, place.name),
        Snackbar.LENGTH_SHORT).show()
}

internal fun MainActivity.removeSavedPlace(place: SavedPlace) {
    savedPlaces.remove(place)
    // The journey on screen keeps its destination, now as a plain pin that still replans
    // without the name.
    val pin = MapPin.format(place.latitude, place.longitude)
    val placeKey = SavedPlaces.key(place.name)
    val wasShownByName = placeKey.isNotEmpty() &&
        SavedPlaces.key(binding.destinationInput.text.toString()) == placeKey
    if (wasShownByName) {
        val coords = place.latitude to place.longitude
        lastGeocodedAddress = pin to coords
        if (plannedDestination?.second == coords) plannedDestination = pin to coords
        binding.destinationInput.setText(pin, false)
    }
    refreshSavedPlaceButton()
    snackbar(getString(R.string.place_removed, place.name),
        Snackbar.LENGTH_LONG).setAction(R.string.undo) {
        if (savedPlaces.save(place) != null) return@setAction
        if (binding.destinationInput.text.toString().trim() == pin) onPlaceSaved(place)
        else refreshSavedPlaceButton()
        openStop?.let { stopWindow?.setSaved(savedPlaces.byStop(it.id) != null) }
    }.show()
}

internal fun MainActivity.setupSearchPresets() {
    val preferences = getSharedPreferences(MainActivity.JOURNEY_STORE, Context.MODE_PRIVATE)
    includeTrains = preferences.getBoolean(INCLUDE_TRAINS, true)
    binding.includeTrainsSwitch.isChecked = includeTrains
    binding.includeTrainsSwitch.setOnCheckedChangeListener { _, checked ->
        includeTrains = checked
        preferences.edit().putBoolean(INCLUDE_TRAINS, checked).apply()
        replanForPreset()
    }
    fun preference(less: Boolean) = if (less) WalkingPreference.LESS else WalkingPreference.BALANCED
    walkingPreference = preference(preferences.getBoolean(LESS_WALKING, false))
    binding.lessWalkingSwitch.isChecked = walkingPreference == WalkingPreference.LESS
    binding.lessWalkingSwitch.setOnCheckedChangeListener { _, checked ->
        walkingPreference = preference(checked)
        preferences.edit().putBoolean(LESS_WALKING, checked).apply()
        replanForPreset()
    }
}
