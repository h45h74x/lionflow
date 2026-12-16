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
    fun request(ctx: Context, w: Int, h: Int, lat: Double, lon: Double, bearing: Float, zoom: Double, reachM: Double, dark: Boolean, satellite: Boolean, done: (TripModel.Scene?, String?) -> Unit) {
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
                    // The picture is copied and where places land is worked out here, at once: the map library may
                    // reuse or free its own picture and its means of placing points once the next one is asked for.
                    val pic = snap.bitmap.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    val place = Ground.fit(lat, lon, bearing.toDouble(), reachM) { la, lo -> snap.pixelForLatLng(LatLng(la, lo)) }
                    if (pic == null || place == null) done(null, "the picture or its layout couldn't be read")
                    else done(TripModel.Scene(pic, lat, lon) { la, lo -> place.at(la, lo) }, null)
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

    /**
     * Where places on the ground land in a picture laid back like this: the ground seen through a camera is a plane
     * seen in perspective, which four points fix exactly (a homography). Worked out from four points ahead of the car,
     * placed by the map library, so any place can then be put in the picture without it.
     */
    class Ground private constructor(private val lat0: Double, private val lon0: Double, private val h: DoubleArray, private val sign: Double) {
        fun at(lat: Double, lon: Double): android.graphics.PointF? {
            val n = (lat - lat0) * 111_320.0
            val e = (lon - lon0) * 111_320.0 * cos(Math.toRadians(lat0))
            val w = h[6] * e + h[7] * n + 1.0
            if (w * sign <= 1e-6) return null   // behind the camera
            return android.graphics.PointF(((h[0] * e + h[1] * n + h[2]) / w).toFloat(), ((h[3] * e + h[4] * n + h[5]) / w).toFloat())
        }

        companion object {
            fun fit(lat0: Double, lon0: Double, bearingDeg: Double, reachM: Double, pixel: (Double, Double) -> android.graphics.PointF?): Ground? {
                val b = Math.toRadians(bearingDeg)
                // Ahead of the car (forward, to the right) in metres, as east and north.
                val ahead = listOf(0.15 to -0.5, 0.15 to 0.5, 1.2 to 0.5, 1.2 to -0.5).map { (f, r) ->
                    val fwd = f * reachM; val right = r * reachM
                    (fwd * kotlin.math.sin(b) + right * cos(b)) to (fwd * cos(b) - right * kotlin.math.sin(b))
                }
                val px = ahead.map { (e, n) ->
                    pixel(lat0 + n / 111_320.0, lon0 + e / (111_320.0 * cos(Math.toRadians(lat0)))) ?: return null
                }
                // h·(e, n, 1) = w·(x, y, 1), with the last number of h set to 1: eight equations, eight unknowns.
                val a = Array(8) { DoubleArray(9) }
                for (i in 0 until 4) {
                    val (e, n) = ahead[i]; val x = px[i].x.toDouble(); val y = px[i].y.toDouble()
                    a[2 * i] = doubleArrayOf(e, n, 1.0, 0.0, 0.0, 0.0, -x * e, -x * n, x)
                    a[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, e, n, 1.0, -y * e, -y * n, y)
                }
                for (col in 0 until 8) {
                    val piv = (col until 8).maxByOrNull { kotlin.math.abs(a[it][col]) } ?: return null
                    if (kotlin.math.abs(a[piv][col]) < 1e-12) return null
                    val t = a[col]; a[col] = a[piv]; a[piv] = t
                    for (r in 0 until 8) if (r != col) {
                        val f = a[r][col] / a[col][col]
                        if (f != 0.0) for (k in col..8) a[r][k] -= f * a[col][k]
                    }
                }
                val h = DoubleArray(8) { a[it][8] / a[it][it] }
                // The side of the camera the ground ahead is on.
                val (e0, n0) = ahead[0]
                val sign = Math.signum(h[6] * e0 + h[7] * n0 + 1.0).takeIf { it != 0.0 } ?: return null
                return Ground(lat0, lon0, h, sign)
            }
        }
    }

    /** Lets go of the map library's picture maker when the screen goes away. */
    fun release() {
        main.post { try { snapper?.cancel() } catch (_: Throwable) { }; snapper = null; snapperFor = null; busy = false }
    }
}
