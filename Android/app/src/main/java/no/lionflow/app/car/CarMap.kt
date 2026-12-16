package no.lionflow.app.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import no.lionflow.app.api.Http
import no.lionflow.app.car.ui.MapView
import okhttp3.Request
import java.io.File
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * The map behind a route in the car, put together from ready-made map pictures (tiles) fetched over the network.
 * Runs on a background thread only: nothing here may be called on the main thread. (The map library the phone app
 * uses could hold up the main thread in the car, so it is not used here.)
 */
internal object CarMap {
    const val CREDIT = "© OpenStreetMap"
    private const val ESRI_TILES = "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
    private const val ESRI_CREDIT = "Imagery © Esri, Maxar, Earthstar Geographics"
    private const val MAPTILER_TILES = "https://api.maptiler.com/tiles/satellite-v2/{z}/{x}/{y}.jpg?key="
    private const val MAPTILER_CREDIT = "© MapTiler © OpenStreetMap contributors"
    private const val MAPTILER_OUT = "maptilerOut"

    /**
     * Satellite pictures: MapTiler's (with LionFlow's key) while its monthly allowance lasts; Esri's World Imagery
     * when the key is used up (MapTiler then refuses: tried again a day later) or the build has no key.
     */
    private fun maptiler(ctx: Context): Boolean {
        if (no.lionflow.app.BuildConfig.MAPTILER_KEY.isBlank()) return false
        val out = (ctx.applicationContext as no.lionflow.app.LionFlowApp).settings.raw(MAPTILER_OUT).toLongOrNull() ?: 0L
        return System.currentTimeMillis() - out > 86_400_000L
    }
    private fun maptilerRefused(ctx: Context) = (ctx.applicationContext as no.lionflow.app.LionFlowApp).settings.setRaw(MAPTILER_OUT, System.currentTimeMillis().toString())

    /** Checks once that MapTiler still takes the key (before the phone's map asks it for pictures). Off the main thread. */
    fun checkSatellite(ctx: Context) {
        if (!maptiler(ctx)) return
        try {
            val req = Request.Builder().url(MAPTILER_TILES.replace("{z}/{x}/{y}", "0/0/0") + no.lionflow.app.BuildConfig.MAPTILER_KEY).header("User-Agent", Http.CONTACT_AGENT).build()
            Http.client.newCall(req).execute().use { r -> if (r.code in listOf(401, 403, 429)) maptilerRefused(ctx) }
        } catch (_: Exception) { }
    }

    /** The tile address for map libraries, with {z}, {x} and {y}. */
    fun satelliteTiles(ctx: Context): String = if (maptiler(ctx)) MAPTILER_TILES + no.lionflow.app.BuildConfig.MAPTILER_KEY else ESRI_TILES
    /** MapTiler's tiles are 512 pixels, Esri's 256. */
    fun satelliteTileSize(ctx: Context): Int = if (maptiler(ctx)) 512 else 256
    fun satelliteCredit(ctx: Context): String = if (maptiler(ctx)) MAPTILER_CREDIT else ESRI_CREDIT

    /** Whether the maps show satellite pictures: chosen on the map on the phone or with the button in the car. */
    fun satellite(ctx: Context): Boolean = (ctx.applicationContext as no.lionflow.app.LionFlowApp).settings.raw("mapSatellite") == "1"
    fun setSatellite(ctx: Context, on: Boolean) = (ctx.applicationContext as no.lionflow.app.LionFlowApp).settings.setRaw("mapSatellite", if (on) "1" else "0")

    private val mem = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /**
     * One map tile from OpenStreetMap's own tile server (no key needed; used as its tile policy asks: the app named in
     * the User-Agent, tiles kept on the phone for 30 days, only what is shown is fetched).
     */
    private fun tile(ctx: Context, z: Int, x: Int, y: Int, satellite: Boolean = false): Bitmap? {
        val key = (if (satellite) "sat/" else "") + "$z/$x/$y"
        mem.get(key)?.let { return it }
        val dir = File(ctx.cacheDir, "car-tiles/${if (satellite) "sat" else "osm"}/$z/$x").apply { mkdirs() }
        val file = File(dir, if (satellite) "$y.jpg" else "$y.png")
        val fresh = file.exists() && System.currentTimeMillis() - file.lastModified() < 30L * 86_400_000L
        fun address(template: String) = template.replace("{z}", "$z").replace("{y}", "$y").replace("{x}", "$x")
        fun fetch(url: String): Pair<Int, ByteArray?> {
            val req = Request.Builder().url(url).header("User-Agent", Http.CONTACT_AGENT).build()
            return Http.client.newCall(req).execute().use { r -> r.code to (if (r.isSuccessful) r.body?.bytes() else null) }
        }
        val bytes = if (fresh) file.readBytes() else try {
            var got = fetch(if (satellite) address(satelliteTiles(ctx)) else "https://tile.openstreetmap.org/$z/$x/$y.png")
            // MapTiler's allowance used up (or the key refused): Esri's pictures from now on, for a day.
            if (satellite && got.second == null && got.first in listOf(401, 403, 429) && maptiler(ctx)) {
                maptilerRefused(ctx)
                got = fetch(address(ESRI_TILES))
            }
            got.second?.also { try { file.writeBytes(it) } catch (_: Exception) { } }
        } catch (_: Exception) { if (file.exists()) file.readBytes() else null }
        val b = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } ?: return null
        mem.put(key, b)
        return b
    }

    /** OpenStreetMap's map is light and colourful: toned down for the light look, turned dark for the dark look. */
    private fun look(dark: Boolean): ColorMatrixColorFilter {
        val m = ColorMatrix()
        if (dark) {
            m.set(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f))
            m.postConcat(ColorMatrix().apply { setSaturation(0.18f) })
            m.postConcat(ColorMatrix(floatArrayOf(0.62f, 0f, 0f, 0f, 12f, 0f, 0.64f, 0f, 0f, 14f, 0f, 0f, 0.7f, 0f, 19f, 0f, 0f, 0f, 1f, 0f)))
        } else {
            m.setSaturation(0.45f)
        }
        return ColorMatrixColorFilter(m)
    }

    /** The map for [view], at about [scale] screen pixels per map pixel (1 = full sharpness). Null if nothing came. */
    fun picture(ctx: Context, view: MapView, dark: Boolean, scale: Float = 1f, satellite: Boolean = false): Bitmap? {
        val w = max(64, (view.box.width() / scale).toInt()); val h = max(64, (view.box.height() / scale).toInt())
        val x0 = MapView.mx(view.west); val x1 = MapView.mx(view.east)
        val y0 = MapView.my(view.north); val y1 = MapView.my(view.south)
        if (x1 <= x0 || y1 <= y0) return null
        // The zoom where one tile (256 px) is about as big as it will be drawn.
        val z = floor(ln(w / (x1 - x0) / 256.0) / ln(2.0) + 0.5).toInt().coerceIn(2, if (satellite) 19 else 18)
        val n = 1 shl z
        val tx0 = floor(x0 * n).toInt(); val tx1 = floor(x1 * n).toInt()
        val ty0 = max(0, floor(y0 * n).toInt()); val ty1 = min(n - 1, floor(y1 * n).toInt())
        if ((tx1 - tx0 + 1) * (ty1 - ty0 + 1) > 60) return null
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(if (dark) 0xFF0E1013.toInt() else 0xFFECEEF2.toInt())
        // Satellite pictures as they are (a little darker in the dark look); the street map toned to the look.
        val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = if (!satellite) look(dark) else if (dark) ColorMatrixColorFilter(ColorMatrix().apply { setScale(0.78f, 0.78f, 0.78f, 1f) }) else null
        }
        var any = false
        for (ty in ty0..ty1) for (tx in tx0..tx1) {
            val b = tile(ctx, z, ((tx % n) + n) % n, ty, satellite) ?: continue
            any = true
            val l = ((tx.toDouble() / n - x0) / (x1 - x0) * w).toFloat(); val r = (((tx + 1).toDouble() / n - x0) / (x1 - x0) * w).toFloat()
            val t = ((ty.toDouble() / n - y0) / (y1 - y0) * h).toFloat(); val bo = (((ty + 1).toDouble() / n - y0) / (y1 - y0) * h).toFloat()
            c.drawBitmap(b, Rect(0, 0, b.width, b.height), RectF(l, t, r, bo), p)
        }
        return if (any) out else null
    }
}
