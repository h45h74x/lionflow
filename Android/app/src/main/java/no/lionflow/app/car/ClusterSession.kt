package no.lionflow.app.car

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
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
import no.lionflow.app.ui.fmtDistance

/**
 * LionFlow on the driver's display behind the steering wheel (#48), for cars whose Android Auto lets navigation apps
 * show something there. The driver's display only takes a picture LionFlow draws itself: the time, the battery % with
 * a bar and the range, large and plain. Cars that don't offer it never ask for this session, so nothing changes there.
 */
internal class ClusterSession : Session() {
    override fun onCreateScreen(intent: Intent): Screen = ClusterScreen(carContext)
}

internal class ClusterScreen(ctx: CarContext) : Screen(ctx), SurfaceCallback {
    private var container: SurfaceContainer? = null
    private var visible: Rect? = null
    private val main = Handler(Looper.getMainLooper())
    /** The clock moves on: drawn again every 20 seconds while the screen is on. */
    private val tick = object : Runnable {
        override fun run() { draw(); main.postDelayed(this, 20_000) }
    }

    private fun log(what: String, e: Throwable?) {
        android.util.Log.w("LionFlowCluster", what, e)
        try { CarHub.app(carContext).remote.addLog("Android Auto driver display: $what" + (e?.let { ": ${it.javaClass.simpleName} ${it.message}" } ?: "")) } catch (_: Exception) { }
    }

    init {
        try { ctx.getCarService(AppManager::class.java).setSurfaceCallback(this) } catch (e: Exception) { log("no surface", e) }
        log("shown", null)
        CarHub.refresh(ctx)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { main.removeCallbacks(tick); main.post(tick) }
            override fun onStop(owner: LifecycleOwner) { main.removeCallbacks(tick) }
            override fun onDestroy(owner: LifecycleOwner) {
                main.removeCallbacks(tick)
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

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) { container = surfaceContainer; draw() }
    override fun onVisibleAreaChanged(visibleArea: Rect) { visible = visibleArea; draw() }
    override fun onStableAreaChanged(stableArea: Rect) { }
    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) { if (container === surfaceContainer) container = null }

    private fun draw() {
        val sc = container ?: return
        val s = sc.surface ?: return
        if (!s.isValid || sc.width <= 0 || sc.height <= 0) return
        val c = try { s.lockCanvas(null) } catch (e: Exception) { log("couldn't draw", e); return }
        try { paint(c, sc.width, sc.height) } catch (e: Throwable) { log("drawing", e) }
        finally { try { s.unlockCanvasAndPost(c) } catch (_: Exception) { } }
    }

    private fun paint(c: Canvas, w: Int, h: Int) {
        c.drawColor(Color.BLACK)
        val area = visible?.takeIf { it.width() > 0 && it.height() > 0 && it.right <= w && it.bottom <= h } ?: Rect(0, 0, w, h)
        val cx = area.exactCenterX()
        val unit = minOf(area.height().toFloat(), area.width() * 0.6f)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; color = Color.WHITE }

        val settings = CarHub.app(carContext).settings.value
        val st = CarHub.status.value
        val time = java.text.SimpleDateFormat(no.lionflow.app.ui.l10n.TimeFmt.pattern("HH:mm"), no.lionflow.app.ui.l10n.L10n.locale)
            .format(java.util.Date())

        // The time on top, large; the battery and the range under it.
        var y = area.top + area.height() * 0.30f
        text.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        text.textSize = unit * 0.24f
        c.drawText(time, cx, y, text)

        val pct = st?.batteryPct
        if (pct == null) {
            text.typeface = Typeface.DEFAULT
            text.textSize = unit * 0.10f
            text.color = 0xFFB0B4BA.toInt()
            c.drawText("LionFlow", cx, area.top + area.height() * 0.62f, text)
            return
        }
        val lion = 0xFFC8F560.toInt()
        val low = pct < 20
        y = area.top + area.height() * 0.60f
        text.textSize = unit * 0.20f
        text.color = if (low) 0xFFFF6B5B.toInt() else lion
        c.drawText((if (st.isCharging) "⚡ " else "") + "${pct.toInt()} %", cx, y, text)

        // The battery bar.
        val barW = minOf(area.width() * 0.7f, unit * 1.2f)
        val barH = unit * 0.035f
        val top = y + unit * 0.07f
        val r = barH / 2
        val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2E3238.toInt() }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = text.color }
        c.drawRoundRect(RectF(cx - barW / 2, top, cx + barW / 2, top + barH), r, r, back)
        c.drawRoundRect(RectF(cx - barW / 2, top, cx - barW / 2 + barW * (pct.coerceIn(0.0, 100.0) / 100.0).toFloat(), top + barH), r, r, fill)

        st.rangeKm?.let { km ->
            text.typeface = Typeface.DEFAULT
            text.textSize = unit * 0.11f
            text.color = 0xFFD8DADD.toInt()
            c.drawText("≈ " + fmtDistance(km, settings), cx, top + barH + unit * 0.16f, text)
        }
    }
}
