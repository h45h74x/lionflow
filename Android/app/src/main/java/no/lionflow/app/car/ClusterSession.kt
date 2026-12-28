package no.lionflow.app.car

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import no.lionflow.app.R
import no.lionflow.app.car.ui.ClusterModel
import no.lionflow.app.car.ui.ClusterPaint
import no.lionflow.app.car.ui.Kit
import no.lionflow.app.car.ui.Palette
import no.lionflow.app.car.ui.Stage
import no.lionflow.app.nav.Navigator
import no.lionflow.app.ui.fmtDistance
import kotlin.math.roundToInt

/**
 * LionFlow on the driver's display behind the steering wheel (#48), for cars whose Android Auto lets navigation apps
 * show something there: the map around the car, with the route while navigating (the car itself adds the next turn).
 * With "Gauges on the driver's display" on in Settings it shows a live dial for charge, eco and power instead, with the
 * range from the owner's own driving and the battery (see [ClusterPaint]). Cars that don't offer it never ask for this
 * session, so nothing changes there.
 */
internal class ClusterSession : Session() {
    override fun onCreateScreen(intent: Intent): Screen = ClusterScreen(carContext)
}

internal class ClusterScreen(ctx: CarContext) : Screen(ctx), SurfaceCallback {
    private var container: SurfaceContainer? = null
    private var visible: Rect? = null
    private val main = Handler(Looper.getMainLooper())
    private val icons = CarIcons(ctx)
    private val map = NavMap(ctx, lifecycleScope, { what, e -> log(what, e) }, { main.post { draw() } })
    private val battery: Boolean get() = CarHub.app(carContext).settings.value.clusterBattery

    /** Drawn again while the screen is on: the needle and the map often as the car moves, else now and then. */
    private val tick = object : Runnable {
        override fun run() {
            if (battery) {
                listen(true)
                val now = SystemClock.elapsedRealtime(); val moving = ease(now)
                val s = slow(now)
                // Nothing is drawn when nothing would look different. A slow phone gets fewer pictures, not a full hand.
                val looks = "${(needle * 400).roundToInt()}|$said|$known|${s.range}|${s.from}|${s.pct?.toInt()}|${s.charging}|${s.clock}|${s.arrival}"
                if (looks != drawn) { drawn = looks; draw() }
                main.postDelayed(this, if (moving) maxOf(50L, cost * 4) else 250L)
                return
            }
            listen(false); drawn = ""
            draw()
            val moving = (Navigator.pos.value?.speed ?: CarHub.here.value?.speed?.toDouble() ?: 0.0) > 1.0
            main.postDelayed(this, if (moving) 150L else 2_000L)
        }
    }
    /** How long one picture takes, in ms. */
    private var cost = 0L

    private fun log(what: String, e: Throwable?) {
        android.util.Log.w("LionFlowCluster", what, e)
        try { CarHub.app(carContext).remote.addLog("Android Auto driver display: $what" + (e?.let { ": ${it.javaClass.simpleName} ${it.message}" } ?: "")) } catch (_: Exception) { }
    }

    init {
        try { ctx.getCarService(AppManager::class.java).setSurfaceCallback(this) } catch (e: Exception) { log("no surface", e) }
        log("shown", null)
        CarHub.refresh(ctx)
        CarHub.loadTrips(ctx)   // for the range from the owner's own driving
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { map.on = true; main.removeCallbacks(tick); main.post(tick) }
            override fun onStop(owner: LifecycleOwner) { map.on = false; main.removeCallbacks(tick); listen(false) }
            override fun onDestroy(owner: LifecycleOwner) {
                main.removeCallbacks(tick); listen(false)
                try { carContext.getCarService(AppManager::class.java).setSurfaceCallback(null) } catch (_: Exception) { }
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { CarHub.status.collect { main.post { draw() } } }
        }
    }

    // The driver's display only shows the map part of the navigation template; the button is there because the
    // template needs one.
    override fun onGetTemplate(): Template = NavigationTemplate.Builder()
        .setActionStrip(ActionStrip.Builder().addAction(Action.Builder()
            .setIcon(carContext.icon(R.drawable.ic_car_refresh))
            .setOnClickListener { CarHub.refresh(carContext, force = true) }.build()).build())
        .build()

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        container = surfaceContainer; draw()
        log("${surfaceContainer.width} x ${surfaceContainer.height}, ${surfaceContainer.dpi} dpi", null)
    }
    override fun onVisibleAreaChanged(visibleArea: Rect) {
        if (visibleArea != visible) log("free part ${visibleArea.toShortString()}", null)
        visible = Rect(visibleArea); draw()
    }
    override fun onStableAreaChanged(stableArea: Rect) { }
    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) { if (container === surfaceContainer) container = null }

    private fun draw() {
        val sc = container ?: return
        val s = sc.surface ?: return
        if (!s.isValid || sc.width <= 0 || sc.height <= 0) return
        val began = SystemClock.elapsedRealtime()
        val c = try { s.lockCanvas(null) } catch (e: Exception) { log("couldn't draw", e); return }
        try { if (battery) paint(c, sc.width, sc.height, sc.dpi) else paintMap(c, sc) } catch (e: Throwable) { log("drawing", e) }
        finally { try { s.unlockCanvasAndPost(c) } catch (_: Exception) { } }
        cost = SystemClock.elapsedRealtime() - began
    }

    /** Only the map (as Android Auto asks of the driver's display): the area around the car, and the route when there is one. */
    private fun paintMap(c: Canvas, sc: SurfaceContainer) {
        val st = Stage(sc.width, sc.height, sc.dpi, visible, visible, 0, 0)
        val free = visible?.takeIf { it.width() > sc.width / 4 && it.height() > sc.height / 4 } ?: Rect(0, 0, sc.width, sc.height)
        val here = Navigator.pos.value?.takeIf { Navigator.active } ?: CarHub.here.value?.let { l ->
            Navigator.Pos(l.latitude, l.longitude, if (l.hasSpeed()) l.speed.toDouble() else null, if (l.hasBearing() && l.speed > 1.5f) l.bearing.toDouble() else null, l.accuracy.toDouble(), l.elapsedRealtimeNanos / 1_000_000L)
        } ?: CarHub.status.value?.let { s -> s.lat?.let { la -> s.lon?.let { lo -> Navigator.Pos(la, lo, null, null, 50.0, 0L) } } }
        map.draw(c, Kit(CarTheme.refresh(carContext), st, icons), RectF(0f, 0f, sc.width.toFloat(), sc.height.toFloat()), RectF(free), Navigator.state.value, here, false)
    }

    // ---------------- the gauges ----------------

    /** What changes slowly, worked out every other second. */
    private class Slow(val range: String?, val unit: String, val from: String, val pct: Double?, val charging: Boolean, val clock: String, val arrival: String?, val regen: Boolean)
    private var slow: Slow? = null; private var slowAt = 0L

    /** Where the needle is and what it says: both follow the car softly. */
    private var needle = 0.0; private var kw = 0.0; private var known = false; private var easedAt = 0L
    private var said: String? = null; private var saidAt = 0L
    private var drawn = ""

    /** The phone's barometer tells hills, so going down one isn't taken for using a lot. */
    private val barometer = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) { CarHub.power.pressure(e.values[0].toDouble(), SystemClock.elapsedRealtime()) }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) { }
    }
    private var sensing = false
    /** Only listened with here when LionFlow isn't open on the car's other screen, which does it too. */
    private val guard = ParkGuard(ctx)

    private fun listen(on: Boolean) {
        if (on && ParkGuard.running == 0) guard.start() else if (!on) guard.stop()
        if (on == sensing) return
        sensing = on
        try {
            val sm = carContext.getSystemService(android.hardware.SensorManager::class.java) ?: return
            if (on) sm.getDefaultSensor(android.hardware.Sensor.TYPE_PRESSURE)?.let { sm.registerListener(barometer, it, 200_000, main) } else sm.unregisterListener(barometer)
        } catch (e: Exception) { log("barometer", e) }
    }

    private fun slow(now: Long): Slow {
        slow?.takeIf { now - slowAt < 2_000 }?.let { return it }
        slowAt = now
        val s = CarHub.app(carContext).settings.value
        val st = CarHub.status.value; val live = CarHub.live.value
        val fuel = st?.energyType == "Fuel"
        val pct = if (fuel) st?.fuelPct ?: st?.batteryPct else live.pct ?: st?.batteryPct
        val usable = st?.let { no.lionflow.app.model.ChargePower.usableKwh(it) } ?: 60.0
        CarHub.power.car(st?.energyType ?: "Electric", usable)
        // The range from the owner's own driving, as on the phone; the car's own until there are enough trips.
        val own = st?.let { no.lionflow.app.model.RealRange.estimate(CarHub.trips.value.orEmpty(), pct, it.energyType, usable)?.km }
        val km = own ?: if (fuel) st?.fuelRangeKm ?: st?.rangeKm else live.rangeKm ?: st?.rangeKm
        val text = fmtDistance(km ?: 0.0, s)
        val nav = Navigator.state.value?.takeIf { it.active && it.progress != null }
        val clock = java.text.SimpleDateFormat(no.lionflow.app.ui.l10n.TimeFmt.pattern("HH:mm"), no.lionflow.app.ui.l10n.L10n.locale)
        return Slow(if (km == null) null else text.substringBeforeLast(' '), text.substringAfterLast(' '),
            no.lionflow.app.ui.l10n.tr(if (own != null) "Your driving" else "Est. range"), pct, st?.isCharging == true, clock.format(java.util.Date()),
            nav?.let { clock.format(java.util.Date(System.currentTimeMillis() + (it.secLeft * 1000).toLong())) + " · " + fmtDistance(it.progress!!.toEnd / 1000.0, s) },
            regen = !fuel).also { slow = it }
    }

    /** Moves the needle on towards what the car does now. Returns whether it is still moving. */
    private fun ease(now: Long): Boolean {
        val s = Navigator.state.value
        if (s?.testDrive == true) Navigator.pos.value?.speed?.let { CarHub.power.pretend(it, now) }
        val dt = (now - easedAt).coerceIn(0L, 1_000L) / 1000.0; easedAt = now
        val to = CarHub.power.kw(now)
        known = to != null
        val f = 1 - Math.exp(-dt / 0.20)
        kw += ((to ?: 0.0) - kw) * f
        val place = CarHub.power.place(kw)
        val moved = Math.abs(place - needle)
        needle = place
        // The figure changes a few times a second at most, so it can be read.
        if (!known) said = null else if (said == null || now - saidAt > 350) { said = "${Math.abs(kw).roundToInt()}"; saidAt = now }
        return moved > 0.0005 || (to != null && Math.abs(to - kw) > 0.3)
    }

    private fun gauges(now: Long): ClusterModel {
        val s = slow(now)
        return ClusterModel(if (known) needle.toFloat() else null, said, s.range, s.unit, s.from, s.pct, s.charging, s.clock, s.arrival, s.regen)
    }

    /** Where the needle is now, for the tests. */
    internal val shown: Double get() = needle

    internal fun paint(c: Canvas, w: Int, h: Int, dpi: Int) {
        c.drawColor(Color.BLACK)
        val area = visible?.takeIf { it.width() > 0 && it.height() > 0 && it.right <= w && it.bottom <= h } ?: Rect(0, 0, w, h)
        val accent = try { CarHub.app(carContext).settings.value.accent } catch (_: Exception) { "lime" }
        ClusterPaint.draw(c, Kit(Palette.DARK.withAccent(accent), Stage(w, h, dpi, visible, visible, 0, 0), icons), RectF(area), gauges(SystemClock.elapsedRealtime()))
    }
}
