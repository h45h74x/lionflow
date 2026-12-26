package no.lionflow.app.car

import android.app.Presentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import no.lionflow.app.car.ui.Palette
import no.lionflow.app.nav.NavGeo
import no.lionflow.app.nav.NavPoint
import no.lionflow.app.nav.NavRoute
import no.lionflow.app.nav.NavStep
import no.lionflow.app.nav.NavTracker
import no.lionflow.app.nav.Navigator
import no.lionflow.app.nav.Turn
import no.lionflow.app.world.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import kotlin.math.cos
import kotlin.math.sin

/**
 * The 3D world on a real Android, on a display of its own as in the car: that the graphics chip takes all of it, that it
 * is seen under what LionFlow draws on top, and that it keeps going while the car drives. The map is a made-up village
 * that lies with the test, so nothing is fetched.
 */
class WorldOnPhoneTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val w = 1280
    private val h = 720
    private val said = ArrayList<String>()

    private val village = object : Source {
        private fun file(n: String) = try { inst.context.assets.open("world/$n").use { it.readBytes() } } catch (_: java.io.IOException) { ByteArray(0) }
        override fun map(z: Int, x: Int, y: Int) = file("$z-$x-$y.pbf")
        /** Gentle hills. */
        override fun heights(z: Int, x: Int, y: Int): IntArray {
            val n = 256.0 * (1 shl z)
            return IntArray(65_536) { i ->
                val gx = (x * 256 + i % 256) / n * 9000; val gy = (y * 256 + i / 256) / n * 9000
                val m = 32_768 + 60 + 25 * sin(gx * 6.283) + 25 * cos(gy * 6.283)
                ((m.toInt() shr 8) shl 16) or ((m.toInt() and 255) shl 8) or ((m % 1.0) * 256).toInt()
            }
        }
        override fun photo(z: Int, x: Int, y: Int, n: Int): IntArray? = null
    }

    private fun route(): NavRoute {
        val p = String(inst.context.assets.open("world/route.csv").use { it.readBytes() }).trim().lines().map { l -> l.split(',').let { it[0].toDouble() to it[1].toDouble() } }
        val la = DoubleArray(p.size) { p[it].first }; val lo = DoubleArray(p.size) { p[it].second }; val m = DoubleArray(p.size)
        for (i in 1 until p.size) m[i] = m[i - 1] + NavGeo.metres(la[i - 1], lo[i - 1], la[i], lo[i])
        val turn = m.indexOfFirst { it > 3035 }
        val steps = listOf(NavStep(Turn.RIGHT, turn, m[turn], 0, "Right", "Right", "Right", ""), NavStep(Turn.DESTINATION, p.size - 1, m.last(), 0, "There", "There", "There", ""))
        return NavRoute(la, lo, m, DoubleArray(p.size) { m[it] / 14 }, steps, listOf(NavPoint("There", la.last(), lo.last())), intArrayOf(p.size - 1), "")
    }

    private fun drive(dark: Boolean, name: String) {
        // What the car shows arrives here; only the newest picture is kept.
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        val back = HandlerThread("pictures").apply { start() }
        var newest: Image? = null; var shown = 0
        reader.setOnImageAvailableListener({ r -> synchronized(said) { r.acquireLatestImage()?.let { newest?.close(); newest = it; shown++ } } }, Handler(back.looper))
        val display = ctx.getSystemService(DisplayManager::class.java).createVirtualDisplay("test", w, h, 160, reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
        val world = NavWorld(ctx, { what, e -> Log.w("WorldTest", what, e); synchronized(said) { said += what + (e?.let { ": $it" } ?: "") } }, village) { }
        var show: Presentation? = null
        inst.runOnMainSync {
            val p = Presentation(ctx, display.display); val root = FrameLayout(p.context)
            root.addView(world.view(p.context)!!, FrameLayout.LayoutParams(-1, -1))
            // LionFlow's own drawing on top: a square in a corner, the rest is left clear.
            root.addView(object : View(p.context) {
                private val pink = Paint().apply { color = PINK }
                override fun onDraw(c: Canvas) = c.drawRect(0f, 0f, 60f, 60f, pink)
            }, FrameLayout.LayoutParams(-1, -1))
            p.setContentView(root)
            p.window!!.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
            p.show(); show = p
        }
        val r = route(); val tracker = NavTracker(r); val start = SystemClock.elapsedRealtime()
        var along = 2700.0; var last = 0L; var liveAt = 0L; var state: Navigator.State? = null; var pos: Navigator.Pos? = null
        while (true) {
            val t = SystemClock.elapsedRealtime()
            if (t - last >= 1000) {
                // A new position every second, 13 m/s, once the world is there.
                if (last != 0L && liveAt != 0L) along += 13.0 * (t - last) / 1000
                last = t
                val (i, f) = r.at(along); val la = r.lat[i] + (r.lat[i + 1] - r.lat[i]) * f; val lo = r.lon[i] + (r.lon[i + 1] - r.lon[i]) * f
                pos = Navigator.Pos(la, lo, 13.0, r.headingAt(along), 5.0, t)
                state = Navigator.State(Navigator.Phase.DRIVING, r.points, route = r, progress = tracker.update(NavTracker.Fix(la, lo, 13.0, r.headingAt(along), 5.0)))
            }
            inst.runOnMainSync { world.feed(state, pos, if (dark) Palette.DARK else Palette.LIGHT, false, false, 0, w, h, RectF(420f, 70f, w.toFloat(), h.toFloat())) }
            if (world.live && liveAt == 0L) liveAt = t
            if (liveAt != 0L && t - liveAt > 14_000) break
            assertTrue("the world shows within a minute: ${synchronized(said) { said.toList() }}", t - start < 60_000)
            Thread.sleep(100)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        synchronized(said) {
            val p = newest!!.planes[0]; val wide = Bitmap.createBitmap(p.rowStride / p.pixelStride, h, Bitmap.Config.ARGB_8888)
            wide.copyPixelsFromBuffer(p.buffer); Canvas(out).drawBitmap(wide, 0f, 0f, null)
        }
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let { File(it) } ?: ctx.cacheDir
        dir.mkdirs()
        FileOutputStream(File(dir, "world-$name.png")).use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val log = synchronized(said) { said.toList() }
        File(dir, "world-$name.txt").writeText("live after ${liveAt - start} ms, ${world.drawn} pictures drawn, $shown shown\n" + log.joinToString("\n") + "\n")
        inst.runOnMainSync { show!!.dismiss() }
        display.release(); reader.close(); back.quitSafely()

        assertEquals("what is drawn on top is seen", PINK, out.getPixel(20, 20))
        val colours = HashSet<Int>(); for (y in 100 until h step 7) for (x in 80 until w step 7) colours += out.getPixel(x, y)
        assertTrue("a whole world of colours under it, not one: ${colours.size}", colours.size > 800)
        assertTrue("it goes on: ${world.drawn} pictures", world.drawn > 12)
        assertTrue("nothing went wrong: $log", log.none { "Exception" in it || "3D world: tile" in it || "3D world: route" in it })
    }

    @Test fun byDay() = drive(false, "day")
    @Test fun byNight() = drive(true, "night")

    private companion object { const val PINK = 0xFFFF00FF.toInt() }
}
