package no.lionflow.app.car

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.PixelFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.core.content.ContextCompat
import no.lionflow.app.BuildConfig
import no.lionflow.app.R
import no.lionflow.app.api.Http
import no.lionflow.app.car.ui.Kit
import no.lionflow.app.car.ui.Palette
import no.lionflow.app.nav.NavRoute
import no.lionflow.app.nav.Navigator
import no.lionflow.app.world.Art
import no.lionflow.app.world.Gl
import no.lionflow.app.world.Source
import no.lionflow.app.world.World
import no.lionflow.app.world.leftHand
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.nio.Buffer
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The 3D world on the car's screen ([World]), under what Android Auto and LionFlow draw on top. It has a thread of its
 * own that draws, so it stays smooth whatever the rest of the app does. Until it has something to show, on phones that
 * can't, and if anything goes wrong, [live] is false and the flat map is drawn instead.
 */
internal class NavWorld(private val ctx: Context, private val log: (String, Throwable?) -> Unit, private val source: Source = WorldSource(ctx), /** The world can be seen now: what lies over it is to be drawn again. */ private val seen: () -> Unit) {
    private val app = CarHub.app(ctx)
    private var stage: Stage? = null

    /** The world can be seen: nothing else needs to draw a map. */
    val live: Boolean get() = stage?.live == true
    /** It will most likely be there in a moment: no use fetching a flat map meanwhile. */
    val soon: Boolean get() = stage.let { it != null && !it.live && !it.failed && SystemClock.elapsedRealtime() - it.made < 3_000 }

    /** How many pictures have been drawn. */
    @Volatile var drawn = 0; private set

    /** Nothing of the world is seen for now (the whole route shows over it): it rests. */
    fun hold(on: Boolean) { stage?.held = on }

    /** The view the world shows in, or null on a phone where it has failed before. */
    fun view(c: Context): View? {
        if (!allowed()) return null
        return Stage(c).also { stage = it }
    }

    // A graphics driver that stops the whole app can't be caught here. So each start is counted, and the count is only
    // cleared when the world has been drawn for a while: after three starts in a row that never got that far, it stays
    // off until the next version of the app.
    private fun tries(): Int { val s = app.settings.raw(TRIES).split(':'); return if (s.size == 2 && s[0] == BuildConfig.VERSION_CODE.toString()) s[1].toIntOrNull() ?: 0 else 0 }
    private fun allowed() = tries() < 3
    private fun tried(n: Int) = app.settings.setRaw(TRIES, "${BuildConfig.VERSION_CODE}:$n")

    private var shownRoute: NavRoute? = null; private var shownLine: World.Line? = null
    private var fed = 0; private var yellow = false; private var left = false
    private var shownLook = ""

    private var last: Navigator.Pos? = null

    /** Tells the world where the car is and what lies ahead. Cheap: called with every picture. */
    fun feed(s: Navigator.State?, here: Navigator.Pos?, pal: Palette, satellite: Boolean, flat: Boolean, closer: Int, w: Int, h: Int, free: RectF) {
        val st = stage ?: return
        // In a long tunnel there is no position at all after a while: then the last one, and the car's speed.
        val here = here ?: last ?: return
        last = here
        // Yellow lines between the directions, as the roads have there. (The country may not be known at first.)
        if (fed++ % 100 == 0) (Where.country(ctx) ?: java.util.Locale.getDefault().country).let { yellow = it in setOf("NO", "US", "CA"); left = leftHand(here.lat, here.lon, it) }
        val set = app.settings.value
        val key = "$yellow:$left:${pal.dark}:$satellite:${pal.accent}:${pal.accentInk}:${set.mapCar}:${set.mapCarPaint}:${set.mapPlain}"
        if (key != shownLook) {
            shownLook = key
            val look = World.Look(pal.dark, satellite, yellow, (if (pal.dark) pal.accent else LIGHT_ROUTE.takeIf { pal.accentInk == Palette.LIGHT.accentInk } ?: pal.accent) and 0xffffff, paint(set.mapCarPaint), set.mapCar, set.mapPlain, left)
            st.tell { it.look = look }
        }
        val r = s?.route
        if (r !== shownRoute) { shownRoute = r; val l = r?.let { World.Line(it.lat, it.lon, it.m) }; shownLine = l; st.tell { it.route = l } }
        if (r != null) st.tunnels?.let { (l, list) -> if (l === shownLine) Navigator.tunnels(r, list) }
        val p = s?.progress
        val on = r != null && p != null && p.offM < 40.0
        val pose = World.Pose(here.lat, here.lon, here.bearing, if (here.waits) 0.0 else here.speed ?: 0.0, if (on) p!!.along else null, here.at / 1000.0, here.accuracy, no.lionflow.app.car.CarHub.carSpeed())
        val stops = if (r == null) emptyList() else s.points.mapIndexed { i, q -> World.Stop(q.lat, q.lon, if (i == s.points.size - 1) World.GOAL else if (q.charging) World.CHARGER else World.WAY) }
        val turn = s?.step?.takeIf { on && !it.turn.arrives }?.m
        st.set(Now(pose, stops, turn, closer, flat, w, h, RectF(free)))
    }

    private class Now(val pose: World.Pose, val stops: List<World.Stop>, val turn: Double?, val closer: Int, val flat: Boolean, val w: Int, val h: Int, val free: RectF)

    /**
     * The view, with the thread that draws in it. A surface of its own: what is drawn goes straight to the screen, without
     * waiting for (or being held up by) anything else the app or the phone's main thread is doing.
     */
    private inner class Stage(c: Context) : SurfaceView(c), SurfaceHolder.Callback {
        @Volatile var live = false
        @Volatile var failed = false
        val made = SystemClock.elapsedRealtime()
        @Volatile var held = false
        @Volatile var tunnels: Pair<World.Line, List<Pair<Double, Double>>>? = null
        @Volatile private var now: Now? = null
        private val told = ConcurrentLinkedQueue<(World) -> Unit>()
        private var painter: Painter? = null

        init { holder.setFormat(PixelFormat.RGBX_8888); holder.addCallback(this) }

        fun set(n: Now) { now = n; painter?.wake() }
        fun tell(what: (World) -> Unit) { told += what }

        override fun surfaceCreated(h: SurfaceHolder) { stop(); shownLook = ""; shownRoute = null; painter = Painter(h.surface).also { it.start() } }
        override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) { painter?.let { it.w = w; it.h = hh } }
        override fun surfaceDestroyed(h: SurfaceHolder) = stop()
        private fun stop() { val t = painter ?: return; painter = null; live = false; t.finish() }

        private inner class Painter(private val surface: Surface) : Thread("lionflow-3d"), Choreographer.FrameCallback {
            @Volatile var w = 0; @Volatile var h = 0
            @Volatile private var running = true
            @Volatile private var hands: Handler? = null
            fun wake() { if (idle) hands?.post { if (idle) { idle = false; beat?.removeFrameCallback(this); beat?.postFrameCallback(this) } } }
            fun finish() { running = false; hands?.let { q -> q.post { Looper.myLooper()?.quit() } }; try { join(2_000) } catch (_: InterruptedException) { } }

            private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY; private var con: EGLContext = EGL14.EGL_NO_CONTEXT; private var out: EGLSurface = EGL14.EGL_NO_SURFACE

            private fun begin(smooth: Boolean) {
                dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                val v = IntArray(2); check(EGL14.eglInitialize(dpy, v, 0, v, 1)) { "no EGL" }
                var cfg: EGLConfig? = null
                // Smooth edges when the phone can; else without.
                val ways = listOf(intArrayOf(EGL14.EGL_SAMPLE_BUFFERS, 1, EGL14.EGL_SAMPLES, 4, EGL14.EGL_DEPTH_SIZE, 24), intArrayOf(EGL14.EGL_DEPTH_SIZE, 24), intArrayOf(EGL14.EGL_DEPTH_SIZE, 16))
                for (more in if (smooth) ways else ways.drop(1)) {
                    val ask = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8) + more + intArrayOf(EGL14.EGL_NONE)
                    val got = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
                    if (EGL14.eglChooseConfig(dpy, ask, 0, got, 0, 1, n, 0) && n[0] > 0) { cfg = got[0]; break }
                }
                checkNotNull(cfg) { "no fitting screen format" }
                con = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
                check(con != EGL14.EGL_NO_CONTEXT) { "no OpenGL ES 3" }
                out = EGL14.eglCreateWindowSurface(dpy, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
                check(out != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(dpy, out, out, con)) { "no surface (${EGL14.eglGetError()})" }
            }

            private fun end() {
                try {
                    EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (out != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, out)
                    if (con != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, con)
                    EGL14.eglReleaseThread()
                } catch (_: Throwable) { }
            }

            private var world: World? = null
            private var beat: Choreographer? = null
            /** It has been drawn long enough to be trusted. */
            private var proven = false

            override fun run() {
                val before = tries(); tried(before + 1); started = SystemClock.elapsedRealtime()
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                    Looper.prepare(); hands = Handler(Looper.myLooper()!!)
                    val weak = weak(); begin(smooth = weak > 0)
                    if (!running) return
                    world = World(PhoneGl, source, WorldArt(ctx), { what -> log("3D world: $what", null) }, workers = if (weak == 0) 1 else 2).also { it.level = level }
                    beat = Choreographer.getInstance().also { it.postFrameCallback(this) }
                    Looper.loop()
                } catch (e: Throwable) { failed = true; log("3D world", e) }
                finally { val failed = running; live = false; world?.close(); end(); if (!proven) tried(if (failed) before + 1 else before) }
            }

            // ---------------- how much this phone can take ----------------

            private var most = World.MOST
            /** From the phone's memory: 0 the weakest, up to 3. */
            private fun weak(): Int {
                val am = ctx.getSystemService(ActivityManager::class.java); val i = ActivityManager.MemoryInfo(); am?.getMemoryInfo(i); val gb = i.totalMem / 1e9
                val by = when { am?.isLowRamDevice == true || gb < 1.7 -> 0; gb < 3.3 || Runtime.getRuntime().availableProcessors() < 6 -> 1; gb < 5.8 || Build.VERSION.SDK_INT < 29 -> 2; else -> 3 }
                most = if (by == 0) 0 else if (gb < 2.4) 1 else World.MOST
                // Where it ended the last time is the best place to start.
                val s = app.settings.raw(LEVEL).split(':')
                if (s.size == 3 && s[0] == BuildConfig.VERSION_CODE.toString()) { level = s[1].toIntOrNull()?.coerceIn(0, most) ?: by; scale = s[2].toFloatOrNull()?.coerceIn(0.4f, 1f) ?: 1f } else { level = by; scale = if (by == 0) 0.7f else 1f }
                return by
            }
            private var level = 2; private var scale = 1f; private var asked = 0f
            private var sum = 0.0; private var worst = 0.0; private var counted = 0; private var easy = 0; private var tooMuch = World.MOST + 1
            private var hot = 0; private var checked = 0L; private var fast = false

            /** After every few pictures: less to draw when they take too long, more when there is plenty of time. */
            private fun judge(world: World, ms: Double) {
                sum += ms; worst = maxOf(worst, ms); counted++
                if (counted < 40 && !(counted >= 10 && sum / counted > 50)) return
                val mean = (sum - worst) / (counted - 1); sum = 0.0; worst = 0.0; counted = 0
                val was = "$level:$scale"
                fast = if (fast) mean < 11 else mean < 7.5
                if (mean > 25) {
                    easy = 0
                    if (level > 0) { tooMuch = level; level = if (mean > 45) maxOf(0, level - 2) else level - 1 } else if (scale > 0.42f) scale = maxOf(0.42f, scale * if (mean > 45) 0.65f else 0.82f)
                } else if (mean < 9) {
                    if (++easy >= 12) { easy = 0; if (scale < 0.99f) scale = minOf(1f, scale / 0.82f) else if (level < most && level + 1 < tooMuch) level++ }
                } else easy = 0
                if (was != "$level:$scale") { log("3D world: ${mean.toInt()} ms a picture, now level $level at ${(scale * 100).toInt()} %", null); app.settings.setRaw(LEVEL, "${BuildConfig.VERSION_CODE}:$level:$scale") }
                world.level = if (hot >= 3) 0 else if (hot >= 2) minOf(level, 1) else level
            }

            // ---------------- the pictures ----------------

            private var last = 0L; private var n = 0; private var started = 0L
            @Volatile private var idle = false

            override fun doFrame(at: Long) {
                if (!running) { Looper.myLooper()?.quit(); return }
                val world = world ?: return; val a = now
                val calm = a == null || held || (world.still && !world.waiting && n > 90)
                // 30 pictures a second, at an even pace; 60 on phones that do it easily; a few when nothing moves.
                val gap = when { calm || !world.ready -> 0L; hot >= 3 -> 48_000_000L; hot >= 2 || !fast -> 31_000_000L; else -> 15_000_000L }
                if (calm) { idle = true; beat?.postFrameCallbackDelayed(this, 250) } else { idle = false; beat?.postFrameCallback(this) }
                if (a == null || held || at - last < gap || w <= 0) return
                last = at
                val t0 = SystemClock.elapsedRealtimeNanos()
                if (asked != scale && a.w > 0) { asked = scale; val bw = (a.w * scale).toInt(); val bh = (a.h * scale).toInt(); post { if (running) holder.setFixedSize(bw, bh) } }
                while (true) (told.poll() ?: break)(world)
                val kx = w.toFloat() / a.w.coerceAtLeast(1); val ky = h.toFloat() / a.h.coerceAtLeast(1)
                world.size(w, h, a.free.left * kx, a.free.top * ky, a.free.right * kx, a.free.bottom * ky)
                world.stops = a.stops; world.turnAt = a.turn; world.closer = a.closer; world.flat = a.flat; world.clock = System.currentTimeMillis()
                world.moved(a.pose); tunnels = world.tunnels
                // Even steps from picture to picture, whatever small delays there are in between.
                world.frame((at + (t0 - System.nanoTime())) / 1e9)
                if (!world.ready) return
                PhoneGl.finish()
                val ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
                if (!EGL14.eglSwapBuffers(dpy, out)) throw IllegalStateException("the picture couldn't be shown (${EGL14.eglGetError()})")
                if (world.ready && !live) { live = true; log("3D world on: ${w}x$h, level $level, after ${(SystemClock.elapsedRealtime() - started) / 100 / 10.0} s, ${GLES30.glGetString(GLES30.GL_RENDERER)}", null); post { seen() } }
                n++; drawn++
                if (n == 150) { proven = true; tried(0) }
                if (Build.VERSION.SDK_INT >= 29 && t0 - checked > 10_000_000_000L) { checked = t0; hot = try { ctx.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0 } catch (_: Exception) { 0 } }
                if (world.ready && !calm && n > 12) judge(world, ms)
            }
        }
    }

    companion object {
        private const val TRIES = "world3dTries"; private const val LEVEL = "world3dLevel"
        private const val LIGHT_ROUTE = 0x9FDC1E
        const val CREDIT = "© OpenFreeMap © OpenMapTiles © OpenStreetMap"

        /** The colours the car can have, by the name they are kept under: what they are called, and the paint. */
        val PAINTS = listOf("white" to ("White" to 0xF1F3F5), "pink" to ("Pink" to 0xF08DB8), "red" to ("Red" to 0xC4161F), "orange" to ("Orange" to 0xF07418), "yellow" to ("Yellow" to 0xF6C414), "green" to ("Green" to 0x2C7A48),
            "blue" to ("Blue" to 0x1E5CC0), "purple" to ("Purple" to 0x6B3BAA), "lightgrey" to ("Light grey" to 0xB4B9BF), "darkgrey" to ("Dark grey" to 0x474C53), "black" to ("Black" to 0x101215))
        /** The kinds of car, as in [no.lionflow.app.world.Models.KINDS], and what they are called. */
        val KINDS = listOf("small" to "Small car", "estate" to "Estate car", "suv" to "SUV", "pickup" to "Pickup")
        fun paint(key: String) = PAINTS.firstOrNull { it.first == key }?.second?.second ?: 0xF1F3F5
    }
}

/** Fetches what the world is made of, and keeps it on the phone: the same roads are often driven again. */
internal class WorldSource(private val ctx: Context) : Source {
    private val dir = File(ctx.cacheDir, "car-world").apply { mkdirs() }

    init { tidy() }

    /** The oldest go when it gets too big. */
    private fun tidy() {
        Thread {
            try {
                val all = dir.walkTopDown().filter { it.isFile }.toList(); var sum = all.sumOf { it.length() }
                if (sum > KEEP) for (f in all.sortedBy { it.lastModified() }) { if (sum < KEEP * 0.7) break; sum -= f.length(); f.delete() }
            } catch (_: Exception) { }
        }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    private val locks = Array(64) { Any() }

    /** From the phone when it is there and not too old, else from the net; an old one is better than none. Empty: the server has nothing there. Asked for twice at once, it is fetched once. */
    private fun get(file: File, days: Int, vararg urls: String): ByteArray? = synchronized(locks[(file.path.hashCode() and 0x7fffffff) % locks.size]) { fetch(file, days, urls) }

    private fun fetch(file: File, days: Int, urls: Array<out String>): ByteArray? {
        val age = if (file.exists()) System.currentTimeMillis() - file.lastModified() else Long.MAX_VALUE
        if (age < days * 86_400_000L) return file.readBytes()
        for (u in urls) try {
            quick.newCall(Request.Builder().url(u).header("User-Agent", Http.CONTACT_AGENT).build()).execute().use { r ->
                if (r.isSuccessful) { val b = r.body?.bytes() ?: ByteArray(0); keep(file, b); return b }
                if (r.code == 404 && urls.size == 1) { keep(file, ByteArray(0)); return ByteArray(0) }
            }
        } catch (_: java.io.IOException) { }
        return if (file.exists()) file.readBytes() else null
    }

    private fun keep(f: File, b: ByteArray) = try { f.parentFile?.mkdirs(); val t = File(f.path + ".new"); t.writeBytes(b); t.renameTo(f); Unit } catch (_: Exception) { }

    /** Where the newest map lies: its address changes every week. */
    private fun template(): String? = synchronized(LOCK) {
        address?.let { return it }
        val b = get(File(dir, "planet.json"), 3, "https://tiles.openfreemap.org/planet") ?: return null
        return try { JSONObject(String(b)).getJSONArray("tiles").getString(0).takeIf { it.startsWith("https://") && "{z}" in it }.also { address = it } } catch (_: Exception) { null }
    }

    override fun map(z: Int, x: Int, y: Int): ByteArray? {
        val f = File(dir, "map/$z/$x/$y.pbf")
        val t = template() ?: return if (f.exists()) f.readBytes() else null
        return get(f, 45, t.replace("{z}", "$z").replace("{x}", "$x").replace("{y}", "$y"))
    }

    override fun heights(z: Int, x: Int, y: Int): IntArray? {
        val b = height(z, x, y)
        if (b == null || b.isEmpty()) return null
        val o = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inPremultiplied = false }
        val p = BitmapFactory.decodeByteArray(b, 0, b.size, o) ?: return null
        if (p.width != 256 || p.height != 256) return null
        return IntArray(65_536).also { p.getPixels(it, 0, 256, 0, 0, 256, 256); p.recycle() }
    }

    private fun height(z: Int, x: Int, y: Int) = get(File(dir, "height/$z/$x/$y.png"), 365, "https://s3.eu-central-1.amazonaws.com/elevation-tiles-prod-eu/terrarium/$z/$x/$y.png", "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/$z/$x/$y.png")

    override fun warm(z: Int, x: Int, y: Int) {
        val f = File(dir, "map/$z/$x/$y.pbf")
        if (!f.exists()) map(z, x, y)
        // The heights come in tiles twice as wide.
        val h = File(dir, "height/${z - 1}/${x / 2}/${y / 2}.png")
        if (!h.exists()) height(z - 1, x / 2, y / 2)
    }

    override fun parts(z: Int, x: Int, y: Int): List<() -> Unit> {
        // The heights: for a near tile from the one it lies in and those beside it on its own side, for a far one all around.
        val near = z >= 14; val dz = if (near) z - 1 else z; val hx = if (near) x / 2 else x; val hy = if (near) y / 2 else y
        val dx = if (!near) listOf(0, -1, 1) else listOf(0, if (x % 2 == 0) -1 else 1); val dy = if (!near) listOf(0, -1, 1) else listOf(0, if (y % 2 == 0) -1 else 1)
        val n = 1 shl dz
        return dy.flatMap { j -> dx.map { i -> Pair((hx + i + n) % n, hy + j) } }.filter { it.second in 0 until n && !File(dir, "height/$dz/${it.first}/${it.second}.png").exists() }.map { (a, b) -> { height(dz, a, b); Unit } }
    }

    override fun photo(z: Int, x: Int, y: Int, n: Int): IntArray? {
        // As fine as the ground's picture is, and no finer.
        val size = CarMap.satelliteTileSize(ctx); var more = 0; while (size shl more < n && more < 2) more++
        val k = 1 shl more; val out = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888); val c = Canvas(out); val p = Paint(Paint.FILTER_BITMAP_FLAG); val s = n.toFloat() / k; var got = 0
        CarMap.tiles(ctx, List(k * k) { Triple(z + more, x * k + it % k, y * k + it / k) }, satellite = true) { at, b ->
            val i = at % k; val j = at / k
            got++; c.drawBitmap(b, Rect(0, 0, b.width, b.height), RectF(i * s, j * s, (i + 1) * s, (j + 1) * s), p)
        }
        // With holes in it, the painted ground is better; what came is kept, so the next try takes little.
        if (got < k * k) { out.recycle(); return null }
        val px = IntArray(n * n); out.getPixels(px, 0, n, 0, 0, n, n); out.recycle()
        // Red and blue change places for the graphics chip.
        for (i in px.indices) { val v = px[i]; px[i] = (v and 0xff00) or ((v shr 16) and 255) or ((v and 255) shl 16) }
        return px
    }

    private companion object {
        const val KEEP = 180L * 1024 * 1024; val LOCK = Any(); var address: String? = null
        /** Where the coverage is bad, better to give up soon and try again than to hold the rest up. */
        val quick by lazy { Http.client.newBuilder().connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS).readTimeout(12, java.util.concurrent.TimeUnit.SECONDS).callTimeout(20, java.util.concurrent.TimeUnit.SECONDS).build() }
    }
}

/** The names and signs that stand in the world, drawn with the phone's own letters. */
internal class WorldArt(private val ctx: Context) : Art {
    private fun pic(w: Int, h: Int, draw: (Canvas) -> Unit): Art.Pic {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); draw(Canvas(b))
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h); b.recycle()
        for (i in px.indices) { val v = px[i]; px[i] = (v and 0xff00ff00.toInt()) or ((v shr 16) and 255) or ((v and 255) shl 16) }
        return Art.Pic(w, h, px)
    }

    override fun name(text: String, rank: Int, dark: Boolean): Art.Pic {
        val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 38f; typeface = Kit.medium; color = if (dark) 0xFFF4F5F7.toInt() else 0xFF1B1F24.toInt() }
        val w = (t.measureText(text) + 46f).toInt()
        return pic(w, 62) { c ->
            c.drawRoundRect(RectF(1f, 1f, w - 1f, 61f), 18f, 18f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (dark) 0xDC14181E.toInt() else 0xF0FFFFFF.toInt() })
            c.drawText(text, 23f, 31f - (t.ascent() + t.descent()) / 2, t)
        }
    }

    override fun sign(kind: Int, dark: Boolean): Art.Pic = pic(116, 116) { c ->
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = 0x55000000; c.drawCircle(58f, 61f, 54f, p)
        p.color = when (kind) { World.CHARGER -> Palette.DARK.accent; World.GOAL -> 0xFFFFFFFF.toInt(); else -> Palette.DARK.orange }; c.drawCircle(58f, 57f, 53f, p)
        val ink = 0xFF10140A.toInt()
        if (kind == World.CHARGER) ContextCompat.getDrawable(ctx, R.drawable.ic_car_bolt)?.mutate()?.let { it.setTint(ink); it.setBounds(24, 23, 92, 91); it.draw(c) }
        else if (kind == World.GOAL) {
            // A chequered flag's squares.
            p.color = ink; c.save(); c.clipPath(android.graphics.Path().apply { addCircle(58f, 57f, 38f, android.graphics.Path.Direction.CW) })
            for (j in 0 until 6) for (i in 0 until 6) if ((i + j) % 2 == 0) c.drawRect(20f + i * 13f, 19f + j * 13f, 33f + i * 13f, 32f + j * 13f, p)
            c.restore()
        } else { p.color = ink; c.drawCircle(58f, 57f, 20f, p) }
    }
}

/** [Gl] on the phone: every call goes straight on to the graphics chip. */
internal object PhoneGl : Gl {
    private val one = ThreadLocal.withInitial { IntArray(1) }
    private inline fun gen(f: (IntArray) -> Unit): Int { val a = one.get()!!; f(a); return a[0] }
    private inline fun del(v: Int, f: (IntArray) -> Unit) { val a = one.get()!!; a[0] = v; f(a) }
    override fun createShader(type: Int) = GLES30.glCreateShader(type)
    override fun shaderSource(s: Int, src: String) = GLES30.glShaderSource(s, src)
    override fun compileShader(s: Int) = GLES30.glCompileShader(s)
    override fun shaderOk(s: Int) = gen { GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, it, 0) } != 0
    override fun shaderLog(s: Int): String = GLES30.glGetShaderInfoLog(s).orEmpty()
    override fun createProgram() = GLES30.glCreateProgram()
    override fun attachShader(p: Int, s: Int) = GLES30.glAttachShader(p, s)
    override fun linkProgram(p: Int) = GLES30.glLinkProgram(p)
    override fun programOk(p: Int) = gen { GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, it, 0) } != 0
    override fun programLog(p: Int): String = GLES30.glGetProgramInfoLog(p).orEmpty()
    override fun deleteShader(s: Int) = GLES30.glDeleteShader(s)
    override fun useProgram(p: Int) = GLES30.glUseProgram(p)
    override fun uniformAt(p: Int, name: String) = GLES30.glGetUniformLocation(p, name)
    override fun uniform1i(l: Int, v: Int) = GLES30.glUniform1i(l, v)
    override fun uniform1f(l: Int, v: Float) = GLES30.glUniform1f(l, v)
    override fun uniform2f(l: Int, a: Float, b: Float) = GLES30.glUniform2f(l, a, b)
    override fun uniform3f(l: Int, a: Float, b: Float, c: Float) = GLES30.glUniform3f(l, a, b, c)
    override fun uniform4f(l: Int, a: Float, b: Float, c: Float, d: Float) = GLES30.glUniform4f(l, a, b, c, d)
    override fun uniformMatrix(l: Int, m: FloatArray) = GLES30.glUniformMatrix4fv(l, 1, false, m, 0)
    override fun genBuffer() = gen { GLES30.glGenBuffers(1, it, 0) }
    override fun bindBuffer(target: Int, b: Int) = GLES30.glBindBuffer(target, b)
    override fun bufferData(target: Int, size: Int, data: Buffer?, usage: Int) = GLES30.glBufferData(target, size, data, usage)
    override fun deleteBuffer(b: Int) = del(b) { GLES30.glDeleteBuffers(1, it, 0) }
    override fun genVertexArray() = gen { GLES30.glGenVertexArrays(1, it, 0) }
    override fun bindVertexArray(v: Int) = GLES30.glBindVertexArray(v)
    override fun deleteVertexArray(v: Int) = del(v) { GLES30.glDeleteVertexArrays(1, it, 0) }
    override fun enableVertexAttrib(i: Int) = GLES30.glEnableVertexAttribArray(i)
    override fun vertexAttribPointer(i: Int, size: Int, type: Int, norm: Boolean, stride: Int, off: Int) = GLES30.glVertexAttribPointer(i, size, type, norm, stride, off)
    override fun vertexAttribDivisor(i: Int, d: Int) = GLES30.glVertexAttribDivisor(i, d)
    override fun genTexture() = gen { GLES30.glGenTextures(1, it, 0) }
    override fun activeTexture(unit: Int) = GLES30.glActiveTexture(unit)
    override fun bindTexture(target: Int, t: Int) = GLES30.glBindTexture(target, t)
    override fun texImage2D(target: Int, level: Int, internal: Int, w: Int, h: Int, format: Int, type: Int, data: Buffer?) = GLES30.glTexImage2D(target, level, internal, w, h, 0, format, type, data)
    override fun texParameteri(target: Int, name: Int, v: Int) = GLES30.glTexParameteri(target, name, v)
    override fun generateMipmap(target: Int) = GLES30.glGenerateMipmap(target)
    override fun deleteTexture(t: Int) = del(t) { GLES30.glDeleteTextures(1, it, 0) }
    override fun genFramebuffer() = gen { GLES30.glGenFramebuffers(1, it, 0) }
    override fun bindFramebuffer(target: Int, f: Int) = GLES30.glBindFramebuffer(target, f)
    override fun framebufferTexture2D(target: Int, att: Int, texTarget: Int, t: Int, level: Int) = GLES30.glFramebufferTexture2D(target, att, texTarget, t, level)
    override fun framebufferOk() = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
    override fun drawBuffersNone() { GLES30.glDrawBuffers(1, intArrayOf(GLES30.GL_NONE), 0); GLES30.glReadBuffer(GLES30.GL_NONE) }
    override fun viewport(x: Int, y: Int, w: Int, h: Int) = GLES30.glViewport(x, y, w, h)
    override fun clearColor(r: Float, g: Float, b: Float, a: Float) = GLES30.glClearColor(r, g, b, a)
    override fun clear(mask: Int) = GLES30.glClear(mask)
    override fun enable(cap: Int) = GLES30.glEnable(cap)
    override fun disable(cap: Int) = GLES30.glDisable(cap)
    override fun depthFunc(f: Int) = GLES30.glDepthFunc(f)
    override fun depthMask(on: Boolean) = GLES30.glDepthMask(on)
    override fun colorMask(on: Boolean) = GLES30.glColorMask(on, on, on, on)
    override fun blendFunc(a: Int, b: Int) = GLES30.glBlendFunc(a, b)
    override fun cullFace(m: Int) = GLES30.glCullFace(m)
    override fun polygonOffset(a: Float, b: Float) = GLES30.glPolygonOffset(a, b)
    override fun drawArrays(mode: Int, first: Int, n: Int) = GLES30.glDrawArrays(mode, first, n)
    override fun drawElements(mode: Int, n: Int, type: Int, off: Int) = GLES30.glDrawElements(mode, n, type, off)
    override fun drawElementsInstanced(mode: Int, n: Int, type: Int, off: Int, count: Int) = GLES30.glDrawElementsInstanced(mode, n, type, off, count)
    override fun deleteFramebuffer(f: Int) = del(f) { GLES30.glDeleteFramebuffers(1, it, 0) }
    override fun finish() = GLES30.glFinish()
    override fun error() = GLES30.glGetError()
}
