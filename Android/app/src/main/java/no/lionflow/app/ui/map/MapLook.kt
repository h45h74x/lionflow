package no.lionflow.app.ui.map

import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer

/**
 * More contrast in OpenFreeMap's dark map, where buildings, roads and the ground are almost the same black:
 * the ground a little lighter than the background, buildings lighter still with an edge, roads lighter by how
 * big they are, water blue-grey and parks a touch green, and names easier to read.
 */
object MapLook {
    private fun fill(st: Style, id: String, color: String, outline: String? = null) {
        (st.getLayer(id) as? FillLayer)?.setProperties(
            *listOfNotNull(PropertyFactory.fillColor(color), outline?.let { PropertyFactory.fillOutlineColor(it) }).toTypedArray()
        )
    }

    private fun line(st: Style, id: String, color: String) {
        (st.getLayer(id) as? LineLayer)?.setProperties(PropertyFactory.lineColor(color))
    }

    /** What [seeThrough] took off each map, to put the same back. */
    private val hidden = java.util.WeakHashMap<Style, Set<String>>()

    /**
     * With satellite pictures ([pictures] is their layer) on, the filled areas the map paints over them (the grey
     * houses above all) are left out: the pictures show the houses themselves. Roads and names stay.
     */
    fun seeThrough(st: Style, pictures: String, on: Boolean) {
        val now = hidden[st]
        if (on && now == null) {
            val over = st.layers.dropWhile { it.id != pictures }.filter { it is FillLayer && it.visibility.value != Property.NONE }
            over.forEach { it.setProperties(PropertyFactory.visibility(Property.NONE)) }
            hidden[st] = over.map { it.id }.toSet()
        } else if (!on && now != null) {
            now.forEach { st.getLayer(it)?.setProperties(PropertyFactory.visibility(Property.VISIBLE)) }
            hidden.remove(st)
        }
    }

    fun apply(st: Style, dark: Boolean) {
        if (!dark) return
        try {
            st.getLayer("background")?.setProperties(PropertyFactory.backgroundColor("#0B0C0E"))
            fill(st, "landuse_residential", "#14161A")
            fill(st, "landcover_wood", "#122019")
            fill(st, "landuse_park", "#122019")
            fill(st, "water", "#0F2233")
            line(st, "waterway", "#1A3A55")
            fill(st, "building", "#2A2E36", "#3B414B")
            line(st, "highway_path", "#2C3038")
            line(st, "highway_minor", "#3A3F48")
            line(st, "highway_major_casing", "#5A616C")
            line(st, "highway_major_inner", "#474D57")
            line(st, "highway_major_subtle", "#474D57")
            line(st, "highway_motorway_casing", "#6A717C")
            line(st, "highway_motorway_inner", "#565D68")
            line(st, "highway_motorway_subtle", "#565D68")
            line(st, "aeroway-taxiway", "#2C3038")
            for (id in listOf("railway", "railway_minor", "railway_transit")) line(st, id, "#3A3F48")
            // Names: lighter text on a dark edge, so they read on the lighter roads too.
            for (layer in st.layers) if (layer is SymbolLayer) layer.setProperties(
                PropertyFactory.textColor("#C9CDD4"), PropertyFactory.textHaloColor("#0B0C0E"), PropertyFactory.textHaloWidth(1.4f),
            )
        } catch (_: Exception) {
            // A style that changed its layers: it stays as it comes.
        }
    }
}
