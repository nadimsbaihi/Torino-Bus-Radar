package it.mato.livebus

import android.view.View
import android.widget.Button
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.infowindow.MarkerInfoWindow

/** The bubble over a tapped marker; over a bus it also offers [lineAction], a label and what it does. */
internal class BusBubble(
    mapView: MapView,
    private val lineAction: (LiveVehicle) -> Pair<String, () -> Unit>?
) : MarkerInfoWindow(R.layout.bubble_marker, mapView) {
    init {
        MapBubble.style(view)
    }

    /** The marker the open bubble is over, or null. */
    val marker: Marker? get() = if (isOpen) markerReference else null

    /** The bus the open bubble is about, or null. */
    val vehicleId: String? get() = if (isOpen) (markerReference?.relatedObject as? LiveVehicle)?.id else null

    override fun onOpen(item: Any?) {
        super.onOpen(item)
        val button = view.findViewById<Button>(R.id.bubbleLine)
        val action = ((item as? Marker)?.relatedObject as? LiveVehicle)?.let(lineAction)
        button.visibility = if (action == null) View.GONE else View.VISIBLE
        button.text = action?.first
        button.setOnClickListener { action?.second?.invoke() }
    }
}
