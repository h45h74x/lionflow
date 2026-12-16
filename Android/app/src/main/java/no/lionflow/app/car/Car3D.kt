package no.lionflow.app.car

import android.content.Context
import no.lionflow.app.car.ui.TripModel
import android.os.Handler
import android.os.Looper
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.Style
import org.maplibre.android.snapshotter.MapSnapshotter
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.PropertyFactory
import kotlin.math.cos
import kotlin.math.ln

/**
 * The map in real 3D in the car, as on the phone: buildings standing up, the view laid back behind the car and
 * turned the way it drives. Made as a still picture by the map library (off screen, a few times a minute while the
 * car moves), as the car's screen can only show pictures. The route and the car are drawn on top of it.
 */
internal object Car3D {

    private const val LIGHT = "https://tiles.openfreemap.org/styles/positron"
    private const val DARK = "https://tiles.openfreemap.org/styles/dark"
    private val main = Handler(Looper.getMainLooper())
    private var snapper: MapSnapshotter? = null
    private var snapperFor: String? = null
    @Volatile private var busy = false
    @Volatile private var busySince = 0L

    /** The zoom where [reachM] metres from the car reach half of a picture [h] pixels high. */
    fun zoomFor(lat: Double, h: Int, reachM: Double): Double {
        val metres = 40_075_016.7 * cos(Math.toRadians(lat))
        return ln(metres * (h / 2.0) / (512.0 * reachM)) / ln(2.0)
    }

    private fun buildings(dark: Boolean) = FillExtrusionLayer("lf-3d", "openmaptiles").apply {
        sourceLayer = "building"
        setProperties(
            PropertyFactory.fillExtrusionColor(android.graphics.Color.parseColor(if (dark) "#3A3F48" else "#D3D7DD")),
            PropertyFactory.fillExtrusionHeight(Expression.coalesce(Expression.get("render_height"), Expression.literal(8))),
            PropertyFactory.fillExtrusionBase(Expression.coalesce(Expression.get("render_min_height"), Expression.literal(0))),
            PropertyFactory.fillExtrusionOpacity(0.9f),
        )
    }

    /** The satellite pictures with the buildings on top. */
    private fun satelliteStyle(ctx: Context): String = """
        {"version":8,
         "sources":{
           "sat":{"type":"raster","tiles":["${CarMap.satelliteTiles(ctx)}"],"tileSize":${CarMap.satelliteTileSize(ctx)},"maxzoom":19},
           "openmaptiles":{"type":"vector","url":"https://tiles.openfreemap.org/planet"}},
         "layers":[{"id":"sat","type":"raster","source":"sat"}]}
    """.trimIndent()

    /**
     * Asks for a 3D picture [w] × [h] with the car at [lat], [lon] low in the middle, looking towards [bearing].
     * [done] gets it on the main thread, or null when it failed. While one is being made, further asks are left out.
     */
    fun request(ctx: Context, w: Int, h: Int, lat: Double, lon: Double, bearing: Float, zoom: Double, dark: Boolean, satellite: Boolean, done: (TripModel.Scene?, String?) -> Unit) {
        // One that never answered doesn't hold the next ones up for ever.
        if (busy && android.os.SystemClock.elapsedRealtime() - busySince < 20_000L) return
        if (w < 64 || h < 64) return
        busy = true
        busySince = android.os.SystemClock.elapsedRealtime()
        main.post {
            try {
                MapLibre.getInstance(ctx.applicationContext)
                // The car about two thirds of the way down, so most of the picture is the road ahead.
                val cam = CameraPosition.Builder().target(LatLng(lat, lon)).zoom(zoom).tilt(60.0).bearing(bearing.toDouble())
                    .padding(0.0, h * 0.45, 0.0, 0.0).build()
                val key = "$w x $h:$dark:$satellite"
                var s = snapper
                if (s == null || snapperFor != key) {
                    s?.cancel()
                    val style = (if (satellite) Style.Builder().fromJson(satelliteStyle(ctx)) else Style.Builder().fromUri(if (dark) DARK else LIGHT))
                        .withLayer(buildings(dark && !satellite))
                    s = MapSnapshotter(ctx.applicationContext, MapSnapshotter.Options(w, h).withStyleBuilder(style).withCameraPosition(cam).withLogo(false).withPixelRatio(1f))
                    snapper = s; snapperFor = key
                } else s.setCameraPosition(cam)
                s.start({ snap ->
                    busy = false
                    done(TripModel.Scene(snap.bitmap, lat, lon) { la, lo -> snap.pixelForLatLng(LatLng(la, lo)) }, null)
                }, { error ->
                    busy = false
                    // A new picture maker next time, in case this one is stuck.
                    snapper = null; snapperFor = null
                    done(null, error)
                })
            } catch (e: Throwable) {
                busy = false
                snapper = null; snapperFor = null
                done(null, "${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** Lets go of the map library's picture maker when the screen goes away. */
    fun release() {
        main.post { try { snapper?.cancel() } catch (_: Throwable) { }; snapper = null; snapperFor = null; busy = false }
    }
}
