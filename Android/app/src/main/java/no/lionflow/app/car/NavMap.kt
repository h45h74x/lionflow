package no.lionflow.app.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.lionflow.app.car.ui.Kit
import no.lionflow.app.car.ui.MapView
import no.lionflow.app.car.ui.TripPaint
import no.lionflow.app.nav.NavGeo
import no.lionflow.app.nav.NavRoute
import no.lionflow.app.nav.NavTracker
import no.lionflow.app.nav.Navigator
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The map while navigating: over the whole surface, turned the way the car drives, with the route, the next turn and
 * the stops on it. Used for the car's screen and for the driver's display (which gets nothing but the map).
 */
internal class NavMap(private val ctx: Context, private val scope: CoroutineScope, private val log: (String, Throwable?) -> Unit, private val redraw: () -> Unit, /** The 3D world this map is shown in, where there is one; the map here is then only drawn until that is ready. */ val world: NavWorld? = null) {
    /** 3D: seen from behind the car. */
    var tilt = false
    /** The setting for the map seen straight from above ("1"). */
    companion object { const val FLAT = "navFlat" }
    /** Steps closer (+) or further out (−) than the zoom that follows the speed. */
    var closer = 0
    /** The whole way that is left, north up. */
    var overview = false
    /** Off while nothing shows: no pictures are fetched. */
    var on = false

    // How far ahead the map reaches, in metres, and the way it is turned; both move gently towards where they should be.
    private var reach = 0.0
    private var heading = 0.0
    private var turned = false

    // The map picture last fetched, the area it shows, and what it was made for.
    private var pic: Bitmap? = null
    private var picView: MapView? = null
    private var picKind = ""
    private var job: Job? = null
    private var asked = 0L

    /** Where the car is on the screen's map: on the route while it follows it, moved on smoothly between two positions. */
    private class Car(val lat: Double, val lon: Double, val heading: Double?, val along: Double?)

    private fun car(s: Navigator.State?, here: Navigator.Pos?): Car? {
        val r = s?.route; val p = s?.progress
        val age = here?.let { ((android.os.SystemClock.elapsedRealtime() - it.at) / 1000.0).coerceIn(0.0, 1.5) } ?: 0.0
        val v = if (here?.waits == true) 0.0 else here?.speed ?: 0.0
        if (r != null && p != null && p.offM < 40.0) {
            // Moves on along the road for the time since the last position.
            val m = (p.along + if (v > 1.0) v * age else 0.0).coerceAtMost(r.totalM)
            val (i, f) = r.at(m)
            return Car(r.lat[i] + (r.lat[i + 1] - r.lat[i]) * f, r.lon[i] + (r.lon[i + 1] - r.lon[i]) * f, r.headingAt(m), m)
        }
        if (here == null) return null
        val b = here.bearing
        if (b == null || v < 1.5) return Car(here.lat, here.lon, b, p?.along)
        val (la, lo) = NavGeo.ahead(here.lat, here.lon, b, v * age)
        return Car(la, lo, b, p?.along)
    }

    private class Shown(val pal: no.lionflow.app.car.ui.Palette, val w: Int, val h: Int, val free: RectF)
    private var shown: Shown? = null

    /** Tells the 3D world where the car is now; needs no drawing here. */
    fun feed(s: Navigator.State?, here: Navigator.Pos?) { val q = shown ?: return; world?.feed(s, here, q.pal, CarMap.satellite(ctx), !tilt, closer, q.w, q.h, q.free) }
    val live: Boolean get() = world?.live == true && !overview

    private fun kind(dark: Boolean, sat: Boolean) = "$dark:$sat"

    /**
     * Draws the map over [full]; [free] is the part nothing covers (Android Auto's cards lie over the rest).
     * [marks] off leaves out everything but the map, the route and the car.
     */
    fun draw(c: Canvas, k: Kit, full: RectF, free: RectF, s: Navigator.State?, here: Navigator.Pos?, marks: Boolean) {
        val pal = k.pal
        if (!live) c.drawColor(if (pal.dark) 0xFF0B0C0E.toInt() else 0xFFE3E6EA.toInt())
        val r = s?.route
        val at = car(s, here)
        val sat = CarMap.satellite(ctx)
        world?.hold(overview)
        if (s != null && r != null && overview) { whole(c, k, full, free, s, at, sat); credit(c, k, free, sat); return }
        if (world != null) {
            shown = Shown(pal, full.width().toInt(), full.height().toInt(), RectF(free))
            feed(s, here)
            // The world shows through where nothing is drawn.
            if (world.live) { if (marks) credit(c, k, free, sat, true); return }
        }
        if (at == null) {
            if (s != null && r != null) whole(c, k, full, free, s, null, sat)
            return
        }

        // How close: further out the faster it goes, closer in before a turn.
        val v = here?.speed ?: 0.0
        val toStep = s?.progress?.toStep
        var want = when { v > 24 -> 900.0; v > 15 -> 550.0; v > 8 -> 330.0; else -> 210.0 }
        if (toStep != null && toStep < 350) want = min(want, 230.0)
        want = (want * 1.6.pow(-closer)).coerceIn(90.0, 60_000.0)
        reach = if (reach == 0.0) want else reach + (want - reach) * 0.06
        at.heading?.let { h ->
            val d = NavGeo.turn(heading, h)
            heading = if (!turned) h else (heading + (if (abs(d) < 0.4) 0.0 else d * 0.14) + 360.0) % 360.0
            turned = true
        }

        // The car low in the middle of the free part; [reach] metres from it to the top.
        val ax = free.centerX(); val ay = free.top + free.height() * 0.72f
        val metresPerUnit = 40_075_016.7 * Math.cos(Math.toRadians(at.lat))
        val perUnit = (ay - free.top).coerceAtLeast(20f) / (reach / metresPerUnit)
        // In 3D the ground is laid back; as wide as reaches both sides of the surface with the car in the middle.
        val half = max(ax - full.left, full.right - ax)
        val box = RectF(ax - half, full.top, ax + half, full.bottom)

        val need = if (tilt) TripPaint.followReach(box, true) else (hypot(half.toDouble(), max(ay - full.top, full.bottom - ay).toDouble()) * 1.02).toFloat()
        val view = picture(k, at, perUnit, need, kind(pal.dark, sat), sat)
        val px = view.x(at.lon); val py = view.y(at.lat)
        val scale = (perUnit / unit(view)).toFloat()
        val mtx = Matrix()
        mtx.setTranslate(-px, -py); mtx.postScale(scale, scale)
        if (tilt) TripPaint.layBack(mtx, box, heading.toFloat()) else { mtx.postRotate(-heading.toFloat()); mtx.postTranslate(ax, ay) }

        c.save(); c.clipRect(full); c.save(); c.concat(mtx)
        val b = pic
        if (b != null) c.drawBitmap(b, null, view.box, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        c.drawRect(view.box, k.fill(Kit.alpha(pal.bg, if (pal.dark) 0.10f else 0.04f)))
        if (s != null && r != null) route(c, k, r, s.progress, at, { la, lo -> view.x(lo) to view.y(la) }, k.u / scale * (if (tilt) 1.4f else 1f), back = reach * (if (tilt) 0.5 else 1.2), on = reach * (if (tilt) 9.0 else 3.0))
        c.restore()
        if (tilt) c.drawRect(RectF(full.left, full.top, full.right, full.top + full.height() * 0.22f), Paint().apply {
            shader = LinearGradient(0f, full.top, 0f, full.top + full.height() * 0.22f, pal.bg, Kit.alpha(pal.bg, 0f), Shader.TileMode.CLAMP)
        })
        c.restore()

        val pt = FloatArray(2)
        if (s != null && r != null) marks(c, k, full, s) { la, lo -> pt[0] = view.x(lo); pt[1] = view.y(la); mtx.mapPoints(pt); pt[0] to pt[1] }
        pt[0] = px; pt[1] = py; mtx.mapPoints(pt)
        arrow(c, k, pt[0], pt[1], if (at.heading == null) 0f else NavGeo.turn(heading, at.heading).toFloat())
        if (marks) credit(c, k, free, sat)
    }

    private fun unit(v: MapView) = v.box.width() / (MapView.mx(v.east) - MapView.mx(v.west))

    private fun area(lat: Double, lon: Double, perUnit: Double, px: Float): MapView {
        val half = px / perUnit
        val cx = MapView.mx(lon); val cy = MapView.my(lat)
        return MapView(RectF(0f, 0f, 2 * px, 2 * px), MapView.lon(cx - half), MapView.lon(cx + half), MapView.lat(cy - half), MapView.lat(cy + half))
    }

    /** The map picture to draw on (the one there is, also while a better one is on its way), and asks for a new one in time. */
    private fun picture(k: Kit, at: Car, perUnit: Double, need: Float, kind: String, sat: Boolean): MapView {
        val v = picView
        if (v == null || pic == null || picKind != kind) {
            val a = area(at.lat, at.lon, perUnit, need * 1.35f)
            fetch(a, k.pal.dark, kind, sat)
            // Another look than the one shown: the old picture stays until the new one is there.
            return if (v != null && pic != null) v else a
        }
        val ratio = perUnit / unit(v)
        val away = hypot((v.x(at.lon) - v.box.centerX()).toDouble(), (v.y(at.lat) - v.box.centerY()).toDouble())
        if (ratio > 1.9 || ratio < 0.7 || away + need / ratio > v.box.width() / 2 * 0.98) fetch(area(at.lat, at.lon, perUnit, need * 1.35f), k.pal.dark, kind, sat)
        return v
    }

    private fun fetch(v: MapView, dark: Boolean, kind: String, sat: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!on || job?.isActive == true || now - asked < 700L || world?.soon == true) return
        asked = now
        // Big pictures a bit less sharp: they are turned and laid back anyway.
        val scale = max(1f, v.box.width() / 1500f)
        job = scope.launch {
            val got = try { withContext(Dispatchers.IO) { CarMap.picture(ctx.applicationContext, v, dark, scale, sat) } }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Throwable) { log("map picture", e); null }
            if (got != null) { pic = got; picView = v; picKind = kind; redraw() }
        }
    }

    // ---------------- what lies on the map ----------------

    /**
     * The route on the ground: driven in grey, ahead in the accent colour, and a white arrow at the next turn.
     * [place] gives the drawing position of a place (null: can't be placed), [u] is the unit for line widths there.
     */
    private fun route(c: Canvas, k: Kit, r: NavRoute, p: NavTracker.Progress?, at: Car, place: (Double, Double) -> Pair<Float, Float>?, u: Float, back: Double, on: Double) {
        val pal = k.pal
        val along = at.along ?: 0.0
        fun path(from: Double, to: Double): Path? {
            if (to - from < 1.0) return null
            val (a, fa) = r.at(from); val (b, fb) = r.at(to)
            val out = Path(); var drawing = false
            fun add(la: Double, lo: Double) {
                val q = place(la, lo)
                if (q == null) { drawing = false; return }
                if (drawing) out.lineTo(q.first, q.second) else { out.moveTo(q.first, q.second); drawing = true }
            }
            add(r.lat[a] + (r.lat[a + 1] - r.lat[a]) * fa, r.lon[a] + (r.lon[a + 1] - r.lon[a]) * fa)
            // Not every point of a long stretch far ahead.
            val step = max(1, (b - a) / 1500)
            var i = a + 1
            while (i <= b) { add(r.lat[i], r.lon[i]); i += step }
            add(r.lat[b] + (r.lat[b + 1] - r.lat[b]) * fb, r.lon[b] + (r.lon[b + 1] - r.lon[b]) * fb)
            return out
        }
        val edge = Kit.alpha(if (pal.dark) pal.bg else 0xFFFFFFFF.toInt(), 0.8f)
        path((along - back).coerceAtLeast(0.0), along)?.let { c.drawPath(it, k.stroke(edge, 2.6f * u)); c.drawPath(it, k.stroke(pal.driven, 1.7f * u)) }
        path(along, (along + on).coerceAtMost(r.totalM))?.let {
            c.drawPath(it, k.stroke(edge, 3.4f * u))
            c.drawPath(it, k.stroke(if (pal.dark) pal.accent else pal.accentInk, 2.3f * u))
        }
        // The turn to take next, on the road itself.
        val st = p?.next?.let { r.steps.getOrNull(it) } ?: return
        if (st.turn.arrives || p.toStep > 700.0 || p.toStep > on) return
        val from = max(st.m - 28.0, along); val to = min(st.m + 32.0, r.totalM)
        val white = path(from, to) ?: return
        c.drawPath(white, k.stroke(0xFF10140A.toInt(), 1.5f * u)); c.drawPath(white, k.stroke(0xFFFFFFFF.toInt(), 1.0f * u))
        val (i, f) = r.at(to); val h = r.at((to - 6.0).coerceAtLeast(0.0))
        val e = place(r.lat[i] + (r.lat[i + 1] - r.lat[i]) * f, r.lon[i] + (r.lon[i + 1] - r.lon[i]) * f) ?: return
        val b = place(r.lat[h.first] + (r.lat[h.first + 1] - r.lat[h.first]) * h.second, r.lon[h.first] + (r.lon[h.first + 1] - r.lon[h.first]) * h.second) ?: return
        val dx = e.first - b.first; val dy = e.second - b.second; val d = hypot(dx, dy)
        if (d < 0.01f) return
        val nx = dx / d; val ny = dy / d; val z = 2.1f * u
        val head = Path().apply {
            moveTo(e.first + nx * z, e.second + ny * z); lineTo(e.first - ny * z * 0.95f, e.second + nx * z * 0.95f); lineTo(e.first + ny * z * 0.95f, e.second - nx * z * 0.95f); close()
        }
        c.drawPath(head, k.fill(0xFFFFFFFF.toInt())); c.drawPath(head, k.stroke(0xFF10140A.toInt(), 0.25f * u))
    }

    /** The stops still to come and the destination, upright on the screen. */
    private fun marks(c: Canvas, k: Kit, full: RectF, s: Navigator.State, place: (Double, Double) -> Pair<Float, Float>?) {
        val u = k.u; val pal = k.pal
        val keep = 1.5f * u
        s.points.forEachIndexed { i, p ->
            val (x, y) = place(p.lat, p.lon) ?: return@forEachIndexed
            if (x.isNaN() || y.isNaN() || x < full.left + keep || x > full.right - keep || y < full.top + keep || y > full.bottom - keep) return@forEachIndexed
            if (i < s.points.size - 1) {
                if (p.charging) k.bolt(c, x, y, 2.9f * u, pal.accent, pal.onAccent)
                else { c.drawCircle(x, y, 2.5f * u, k.fill(pal.bg)); c.drawCircle(x, y, 2f * u, k.fill(pal.orange)) }
            } else {
                c.drawCircle(x, y, 2.9f * u, k.fill(pal.bg)); c.drawCircle(x, y, 2.4f * u, k.fill(pal.text)); c.drawCircle(x, y, 1f * u, k.fill(pal.bg))
            }
        }
    }

    private fun arrow(c: Canvas, k: Kit, x: Float, y: Float, deg: Float) {
        val u = k.u; val r = 3.9f * u; val pal = k.pal
        c.drawCircle(x, y, r * 1.8f, k.fill(Kit.alpha(pal.orange, 0.22f)))
        c.save(); c.rotate(deg, x, y)
        val a = Path().apply { moveTo(x, y - r * 1.25f); lineTo(x + r, y + r); lineTo(x, y + r * 0.45f); lineTo(x - r, y + r); close() }
        c.drawPath(a, k.fill(0xFFFFFFFF.toInt())); c.drawPath(a, k.stroke(pal.orange, 0.7f * u))
        c.restore()
    }

    /** Who made the map, as its licence asks for. */
    private fun credit(c: Canvas, k: Kit, free: RectF, sat: Boolean, world: Boolean = false) {
        val text = if (sat) CarMap.satelliteCredit(ctx) + (if (world) " " + CarMap.CREDIT else "") else if (world) NavWorld.CREDIT else CarMap.CREDIT
        val p = k.text(2.3f, if (sat || world) 0xE6FFFFFF.toInt() else k.pal.muted, Kit.regular, Paint.Align.RIGHT)
        if (sat || world) p.setShadowLayer(0.6f * k.u, 0f, 0f, 0xFF000000.toInt())
        c.drawText(k.ellipsize(text, p, free.width() * 0.7f), free.right - 1.2f * k.u, free.bottom - 1.2f * k.u, p)
    }

    // ---------------- the whole way ----------------

    private var wholeView: MapView? = null
    private var wholePic: Bitmap? = null
    private var wholeKey = ""
    private var wholeJob: Job? = null

    private fun whole(c: Canvas, k: Kit, full: RectF, free: RectF, s: Navigator.State, at: Car?, sat: Boolean) {
        val r = s.route ?: return
        val pal = k.pal; val u = k.u
        val from = at?.along?.let { r.at(it).first } ?: 0
        // Fitted again for each tenth of the way, so it isn't moving all the time.
        val key = "${System.identityHashCode(r)}:${from * 10 / r.size}:${full.width().toInt()}x${full.height().toInt()}:${free.left.toInt()}-${free.right.toInt()}:${kind(pal.dark, sat)}"
        if (key != wholeKey) {
            wholeKey = key; wholePic = null
            val n = r.size - from; val step = max(1, n / 600)
            val idx = (from until r.size step step).toList() + (r.size - 1)
            val inner = RectF(free.left + 8 * u, free.top + 8 * u, free.right - 8 * u, free.bottom - 8 * u)
            val v = MapView.fitting(DoubleArray(idx.size) { r.lat[idx[it]] }, DoubleArray(idx.size) { r.lon[idx[it]] }, RectF(full), inner)
            wholeView = v
            wholeJob?.cancel()
            if (on) wholeJob = scope.launch {
                val got = try { withContext(Dispatchers.IO) { CarMap.picture(ctx.applicationContext, v, pal.dark, satellite = sat) } }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Throwable) { log("map picture", e); null }
                if (wholeKey == key) { wholePic = got; redraw() }
            }
        }
        val v = wholeView ?: return
        wholePic?.let { c.drawBitmap(it, null, full, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)) }
        route(c, k, r, null, at ?: Car(r.lat[0], r.lon[0], null, 0.0), { la, lo -> v.x(lo) to v.y(la) }, u * 0.7f, 0.0, r.totalM)
        marks(c, k, full, s) { la, lo -> v.x(lo) to v.y(la) }
        at?.let { a -> arrow(c, k, v.x(a.lon), v.y(a.lat), (a.heading ?: 0.0).toFloat()) }
    }

    /** The screen goes away: nothing more is fetched. */
    fun hide() { on = false; job?.cancel(); wholeJob?.cancel() }
}
