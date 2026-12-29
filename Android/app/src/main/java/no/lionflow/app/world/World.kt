package no.lionflow.app.world

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Pictures with text or a symbol, drawn by the phone. */
interface Art {
    class Pic(val w: Int, val h: Int, /** Red lowest, clear parts with nothing in the highest. */ val px: IntArray)
    fun name(text: String, rank: Int, dark: Boolean): Pic?
    fun sign(kind: Int, dark: Boolean): Pic?
}

/**
 * The world in 3D as it is driven through: land with its real heights, roads with their lines, houses, trees, water,
 * sky and light, the route lying on the road, and the car seen from behind. All of it is drawn by the graphics chip
 * from OpenStreetMap's data, many times a second.
 *
 * Everything here runs on the thread that draws, except [build], which working threads do.
 */
class World(private val gl: Gl, source: Source, private val art: Art?, private val log: (String) -> Unit, private val hasten: Boolean = false, workers: Int = 2) {
    class Look(val dark: Boolean, val satellite: Boolean, /** Yellow lines between the directions, as in Norway. */ val yellow: Boolean, val accent: Int, /** The car: its colour, and one of [Models.KINDS]. */ val paint: Int, val kind: String, /** Houses as grey blocks. */ val plain: Boolean = false, /** One drives on the left here. */ val left: Boolean = false)
    /** The route: places and the metres along it. */
    class Line(lat: DoubleArray, lon: DoubleArray, val m: DoubleArray) {
        /** The same places on the flat map (0–1). */
        val x = DoubleArray(m.size) { Merc.x(lon[it]) }; val y = DoubleArray(m.size) { Merc.y(lat[it]) }
        val end get() = m.last()
        private fun at(d: Double): Int { val i = m.binarySearch(d).let { if (it >= 0) it else -it - 2 }; return i.coerceIn(0, m.size - 2) }
        /** The place [d] metres along, as the mean of the road just before and after: bends and corners are taken in a curve. */
        fun soft(d: Double, w: Double = 5.0): DoubleArray {
            var sx = 0.0; var sy = 0.0
            for (k in -2..2) { val q = (d + k * w / 2).coerceIn(0.0, end); val i = at(q); val l = m[i + 1] - m[i]; val f = if (l <= 0) 0.0 else ((q - m[i]) / l).coerceIn(0.0, 1.0); sx += x[i] + (x[i + 1] - x[i]) * f; sy += y[i] + (y[i + 1] - y[i]) * f }
            return doubleArrayOf(sx / 5, sy / 5)
        }
        /** The direction from [a] to [b] metres along (0 = north, to the east), or null when they are the same place. */
        fun way(a: Double, b: Double): Double? { val p = soft(a); val q = soft(b); val dx = q[0] - p[0]; val dy = p[1] - q[1]; return if (hypot(dx, dy) < 1e-8) null else atan2(dx, dy) }
    }
    class Stop(val lat: Double, val lon: Double, val kind: Int)
    /** Where the car is. [along]: metres along the route, when it is on it. [at]: seconds, on the same clock as [frame]. [wrong]: how many metres wrong it may be. [car]: the speed the car itself tells right now, when it does. */
    class Pose(val lat: Double, val lon: Double, val heading: Double?, val speed: Double, val along: Double?, val at: Double, val wrong: Double = 8.0, val car: Double? = null)
    companion object { private val SIDES = doubleArrayOf(1.0, -1.0); const val WAY = 0; const val CHARGER = 1; const val GOAL = 2; private const val FOV = 48.0; private const val SPRING = 1.7; private const val HOLD = 3.5; private const val PULL = 22.0; private const val PIPE = 4.0; private const val NONE = 1e18; private const val REACH = 480.0; private const val WALL = 2.9
        /** How much is drawn: 3 everything, 2 a little less, 1 for older phones, 0 for the weakest. */
        const val MOST = 3 }

    // ---------------- what to show; set from outside, between two pictures ----------------

    var look = Look(true, false, false, 0xC8F560, 0xE9EDF0, "suv"); set(v) { if (v.satellite != field.satellite || v.plain != field.plain) drop(); if (v.dark != field.dark) { forgetNames(); pick = -1.0 }; if (v.paint != field.paint || v.kind != field.kind) { carShape?.free(); carShape = null }; field = v; shadowAt = null }
    var route: Line? = null; set(v) { if (v !== field) { field = v; ribbon?.free(); ribbon = null; ribbonFrom = -1e9; lanes = null; arrowFor = -1.0; simAlong = null; under = null; holes = emptyList(); warmed = -1e9; pick = -1.0 } }
    var stops: List<Stop> = emptyList()
    /** The next turn, in metres along the route; null when there is none to show. */
    var turnAt: Double? = null
    /** Steps closer (+) or further out (−). */
    var closer = 0
    /** Seen from above, as on an ordinary map. */
    /** Seen straight from above. */
    var flat = false
    /** How much is drawn, 0–[MOST]. */
    var level = 2; set(v) { val n = v.coerceIn(0, MOST); if (n != field) { field = n; dropShadow() } }
    private val lite get() = level < 2
    private val treeShare get() = doubleArrayOf(0.35, 0.6, 0.85, 1.0)[level]
    private val treeReach get() = doubleArrayOf(420.0, 700.0, 1100.0, 1350.0)[level]
    private val houseReach get() = floatArrayOf(700f, 1000f, 1400f, 1600f)[level]
    private var pose: Pose? = null
    fun moved(p: Pose) { pose = p }

    private var w = 0; private var h = 0
    private var fx0 = 0f; private var fx1 = 0f; private var fy0 = 0f; private var fy1 = 0f
    /** The size of the picture, and the part of it nothing lies over (from the top left). */
    fun size(w: Int, h: Int, left: Float, top: Float, right: Float, bottom: Float) { this.w = w; this.h = h; fx0 = left; fx1 = right; fy0 = top; fy1 = bottom }

    /** True once the land around the car is there to be seen. */
    @Volatile var ready = false; private set

    // ---------------- programs and shapes that are always there ----------------

    /** All programs, in the full form or the lighter one. Each is made when it is first needed, and the rest one by one while there is time. */
    private inner class Programs(private val light: Boolean, private val least: Boolean = false) {
        private val made = HashMap<String, Prog>()
        private fun of(name: String, v: String, f: String) = made.getOrPut(name) { Prog(gl, name, form(v), form(f)) }
        private fun form(s: String) = if (light) s.replaceFirst("\n", if (least) "\n#define LITE\n#define LEAST\n" else "\n#define LITE\n") else s
        val ground get() = of("ground", Shaders.GROUND_V, Shaders.GROUND_F); val road get() = of("road", Shaders.ROAD_V, Shaders.ROAD_F); val solid get() = of("solid", Shaders.SOLID_V, Shaders.SOLID_F)
        val tree get() = of("tree", Shaders.TREE_V, Shaders.TREE_F); val lamp get() = of("lamp", Shaders.LAMP_V, Shaders.LAMP_F); val pool get() = of("pool", Shaders.POOL_V, Shaders.POOL_F)
        val route get() = of("route", Shaders.ROUTE_V, Shaders.ROUTE_F); val car get() = of("car", Shaders.CAR_V, Shaders.CAR_F); val blob get() = of("blob", Shaders.BLOB_V, Shaders.BLOB_F)
        val arrow get() = of("arrow", Shaders.ARROW_V, Shaders.ARROW_F); val tube get() = of("tube", Shaders.TUBE_V, Shaders.TUBE_F); val sign get() = of("sign", Shaders.SIGN_V, Shaders.SIGN_F)
        val sky get() = of("sky", Shaders.SKY_V, Shaders.SKY_F); val veil get() = of("veil", Shaders.VEIL_V, Shaders.VEIL_F); val hall get() = of("hall", Shaders.HALL_V, Shaders.HALL_F)
        val darkSolid get() = of("solid shadow", Shaders.DARK_SOLID_V, Shaders.DARK_F); val darkTree get() = of("tree shadow", Shaders.DARK_TREE_V, Shaders.DARK_F)
        private val first = ArrayDeque<() -> Prog>(listOf({ ground }, { road }, { solid }, { tree }, { route }, { car }, { blob }, { sky }))
        /** Makes the next of those the first picture needs; true when all of them are there. */
        fun start(): Boolean { first.removeFirstOrNull()?.invoke(); return first.isEmpty() }
        private val later = ArrayDeque<() -> Prog>(listOf({ arrow }, { veil }, { hall }, { lamp }, { pool }, { tube }, { sign }))
        fun one() { later.removeFirstOrNull()?.invoke() }
    }
    private val full by lazy { Programs(false) }; private val simpler by lazy { Programs(true) }; private val simplest by lazy { Programs(true, true) }
    private val prog get() = if (level == 0) simplest else if (lite) simpler else full

    private val simple = listOf(Attr(0, 3, Gl.FLOAT, false, 0), Attr(1, 4, Gl.BYTE, true, 12), Attr(2, 4, Gl.UBYTE, true, 16))
    private fun shape(m: Mesh, crease: Double): Shape { val (v, i) = m.build(crease); return Shape(gl, v, i.a, i.n, 20, simple) }
    private val square = Verts(8).f(-1f).f(-1f).f(1f).f(-1f).f(1f).f(1f).f(-1f).f(1f).let { Shape(gl, it, intArrayOf(0, 1, 2, 0, 2, 3), 6, 8, listOf(Attr(0, 2, Gl.FLOAT, false, 0))) }
    private val coniferFine by lazy { Models.conifer(2).build(75.0) }; private val coniferPlain by lazy { Models.conifer(1).build(20.0) }; private val coniferFar = Models.conifer(0).build(20.0)
    private val leafyFine by lazy { Models.leafy(2).build(179.0) }; private val leafyPlain by lazy { Models.leafy(1).build(70.0) }; private val leafyFar = Models.leafy(0).build(70.0)
    private val coniferNear get() = if (lite) coniferPlain else coniferFine
    private val leafyNear get() = if (lite) leafyPlain else leafyFine
    private val lampMesh = Models.lamp().build(10.0)
    private val tube = Models.tube(20).let { (v, i) -> Shape(gl, v, i.a, i.n, 12, listOf(Attr(0, 3, Gl.FLOAT, false, 0))) }
    private var carShape: Shape? = null
    private val noise = noiseTexture()
    private var shadowTex = 0; private var shadowFbo = 0

    /** Soft random spots in four sizes of their own, that repeat without seams. */
    private fun noiseTexture(): Int {
        val n = 256; val r = Random(5); val out = IntArray(n * n)
        for (ch in 0..3) {
            val f = FloatArray(n * n); var amp = 0.5f; var cell = 32 shr (ch and 1)
            while (cell >= 1) {
                val g = n / cell; val v = FloatArray(g * g) { r.nextFloat() }
                for (y in 0 until n) for (x in 0 until n) {
                    val gx = x / cell; val gy = y / cell; var tx = (x % cell) / cell.toFloat(); var ty = (y % cell) / cell.toFloat(); tx = tx * tx * (3 - 2 * tx); ty = ty * ty * (3 - 2 * ty)
                    val a = v[gy * g + gx]; val b = v[gy * g + (gx + 1) % g]; val c = v[(gy + 1) % g * g + gx]; val d = v[(gy + 1) % g * g + (gx + 1) % g]
                    f[y * n + x] += amp * ((a + (b - a) * tx) * (1 - ty) + (c + (d - c) * tx) * ty)
                }
                amp *= 0.55f; cell /= 2
            }
            val lo = f.min(); val hi = f.max()
            for (i in f.indices) out[i] = out[i] or (((f[i] - lo) / (hi - lo) * 255).toInt() shl (8 * ch))
        }
        return texture(n, n, out, true, true)
    }

    private fun texture(w: Int, h: Int, px: IntArray, mips: Boolean, repeat: Boolean = false) = texture(w, h, numbers(px), mips, repeat)
    private fun texture(w: Int, h: Int, b: ByteBuffer, mips: Boolean, repeat: Boolean = false): Int {
        val t = gl.genTexture(); gl.activeTexture(Gl.TEXTURE0); gl.bindTexture(Gl.TEX2D, t)
        gl.texImage2D(Gl.TEX2D, 0, Gl.RGBA8, w, h, Gl.RGBA, Gl.UBYTE, b)
        if (mips) gl.generateMipmap(Gl.TEX2D)
        gl.texParameteri(Gl.TEX2D, Gl.MIN, if (mips) Gl.MIPMAP else Gl.LINEAR); gl.texParameteri(Gl.TEX2D, Gl.MAG, Gl.LINEAR)
        val e = if (repeat) Gl.REPEAT else Gl.CLAMP; gl.texParameteri(Gl.TEX2D, Gl.WRAP_S, e); gl.texParameteri(Gl.TEX2D, Gl.WRAP_T, e)
        return t
    }

    // ---------------- the tiles ----------------

    /** What of a tile is on the graphics chip. */
    private inner class Tile(val d: TileData, val near: Boolean) {
        val x = d.x; val y = d.y
        val span = 1.0 / (1 shl d.z)
        lateinit var ground: Shape; val body = d.ready!!.body
        var map = 0; var roads: Shape? = null; var solid: Shape? = null; var conifers: Many? = null; var leafy: Many? = null; var posts: Many? = null; var pools: Many? = null
        /** Sent to the chip in parts, one for each picture, so none of them is held up. */
        private val steps = ArrayDeque<() -> Unit>().apply {
            val r = d.ready!!
            add { map = texture(r.groundN, r.groundN, r.ground, true) }
            add { ground = Shape(gl, r.land, r.landIdx, 16, listOf(Attr(0, 3, Gl.FLOAT, false, 0), Attr(1, 4, Gl.BYTE, true, 12))) }
            if (r.roads != null) add { roads = Shape(gl, r.roads, r.roadIdx!!, 40, listOf(Attr(0, 3, Gl.FLOAT, false, 0), Attr(1, 2, Gl.FLOAT, false, 12), Attr(2, 4, Gl.FLOAT, false, 20), Attr(3, 4, Gl.UBYTE, true, 36))) }
            if (r.solid != null) add { solid = Shape(gl, r.solid, r.solidIdx!!, 32, listOf(Attr(0, 3, Gl.FLOAT, false, 0), Attr(1, 4, Gl.BYTE, true, 12), Attr(2, 2, Gl.FLOAT, false, 16), Attr(3, 4, Gl.UBYTE, true, 24), Attr(4, 1, Gl.FLOAT, false, 28))) }
            add { conifers = many(d.conifers, 20, coniferNear, coniferFar, d.coniferAt); leafy = many(d.leafy, 20, leafyNear, leafyFar, d.leafyAt) }
            add { posts = many(d.lamps, 16, lampMesh, null, null); pools = if (d.lamps.n > 0) flatMany(d.lamps) else null; d.ready = null }
        }
        /** Sends the next part; true when all of it is there. */
        fun step(): Boolean { steps.removeFirstOrNull()?.invoke(); return steps.isEmpty() }
        var born = 0.0
        /** A satellite picture lies on it; else when to ask for one ([Double.MAX_VALUE]: on its way). */
        var photo = false; var photoAt = 0.0; var photoFails = 0
        fun lay(px: ByteBuffer) { val old = map; map = texture(d.groundN, d.groundN, px, true); if (old != 0) gl.deleteTexture(old); photo = true; d.water = null; d.dim = null }

        inner class Many(val n: Int, val near: IntArray, val nearCount: Int, val far: IntArray?, val farCount: Int, val buffers: List<Int>, val at: IntArray?) {
            /** Draws the ones from number [from], [n] of them, close-up or simple. */
            fun some(close: Boolean, from: Int, n: Int) {
                if (n <= 0) return
                gl.bindVertexArray(if (close || far == null) near[0] else far[0]); gl.bindBuffer(Gl.ARRAY, buffers[0])
                gl.vertexAttribPointer(3, 4, Gl.FLOAT, false, 20, from * 20); gl.vertexAttribPointer(4, 4, Gl.UBYTE, true, 20, from * 20 + 16)
                gl.drawElementsInstanced(Gl.TRIANGLES, if (close || far == null) nearCount else farCount, Gl.UINT, 0, n)
            }
        }

        /** How far the car is from the square [q] of the trees, and whether any of it can be in the picture. */
        fun plotAway(q: Int): Double { val s = span * metres / TileData.PLOTS; val x0 = offX() + q % TileData.PLOTS * s; val y1 = offY() - q / TileData.PLOTS * s; return hypot(max(max(x0, -(x0 + s)), 0.0), max(max(-y1, y1 - s), 0.0)) }
        fun plotSeen(q: Int): Boolean { val s = span * metres / TileData.PLOTS; return seen(offX() + q % TileData.PLOTS * s, offY() - q / TileData.PLOTS * s, s) }

        /** The same shape in many places: [at] has a place (and more) for each. */
        private fun many(at: Verts, stride: Int, a: Pair<Verts, Idx>, b: Pair<Verts, Idx>?, plots: IntArray?): Many? {
            if (at.n == 0) return null
            val inst = gl.genBuffer(); gl.bindBuffer(Gl.ARRAY, inst); gl.bufferData(Gl.ARRAY, at.n * 4, at.buffer(), Gl.STATIC)
            val made = arrayListOf(inst)
            fun one(m: Pair<Verts, Idx>): IntArray {
                val vao = gl.genVertexArray(); gl.bindVertexArray(vao)
                val v = gl.genBuffer(); made += v; gl.bindBuffer(Gl.ARRAY, v); gl.bufferData(Gl.ARRAY, m.first.n * 4, m.first.buffer(), Gl.STATIC)
                for (q in simple) { gl.enableVertexAttrib(q.at); gl.vertexAttribPointer(q.at, q.size, q.type, q.norm, 20, q.off) }
                gl.bindBuffer(Gl.ARRAY, inst)
                gl.enableVertexAttrib(3); gl.vertexAttribPointer(3, 4, Gl.FLOAT, false, stride, 0); gl.vertexAttribDivisor(3, 1)
                if (stride > 16) { gl.enableVertexAttrib(4); gl.vertexAttribPointer(4, 4, Gl.UBYTE, true, stride, 16); gl.vertexAttribDivisor(4, 1) }
                val i = gl.genBuffer(); made += i; val ib = ByteBuffer.allocateDirect(m.second.n * 4).order(ByteOrder.nativeOrder()); ib.asIntBuffer().put(m.second.a, 0, m.second.n)
                gl.bindBuffer(Gl.ELEMENTS, i); gl.bufferData(Gl.ELEMENTS, m.second.n * 4, ib, Gl.STATIC)
                gl.bindVertexArray(0)
                return intArrayOf(vao)
            }
            return Many(at.n * 4 / stride, one(a), a.second.n, b?.let { one(it) }, b?.second?.n ?: 0, made, plots)
        }

        private fun flatMany(at: Verts): Many {
            val vao = gl.genVertexArray(); gl.bindVertexArray(vao); val v = gl.genBuffer(); gl.bindBuffer(Gl.ARRAY, v)
            val q = Verts(8).f(-1f).f(-1f).f(1f).f(-1f).f(1f).f(1f).f(-1f).f(1f); gl.bufferData(Gl.ARRAY, 32, q.buffer(), Gl.STATIC)
            gl.enableVertexAttrib(0); gl.vertexAttribPointer(0, 2, Gl.FLOAT, false, 8, 0)
            val inst = gl.genBuffer(); gl.bindBuffer(Gl.ARRAY, inst); gl.bufferData(Gl.ARRAY, at.n * 4, at.buffer(), Gl.STATIC)
            gl.enableVertexAttrib(3); gl.vertexAttribPointer(3, 4, Gl.FLOAT, false, 16, 0); gl.vertexAttribDivisor(3, 1)
            val i = gl.genBuffer(); val ib = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder()); ib.asIntBuffer().put(intArrayOf(0, 1, 2, 0, 2, 3)); gl.bindBuffer(Gl.ELEMENTS, i); gl.bufferData(Gl.ELEMENTS, 24, ib, Gl.STATIC)
            gl.bindVertexArray(0)
            return Many(at.n / 4, intArrayOf(vao), 6, null, 0, listOf(v, inst, i), null)
        }

        /** Where the tile's corner is from the car, and how much its metres differ from the car's. */
        fun offX() = (x * span - carX) * metres; fun offY() = -(y * span - carY) * metres
        fun scale() = span * metres / d.size
        fun away(): Double { val s = span * metres; val dx = max(max(offX(), -(offX() + s)), 0.0); val dy = max(max(-offY(), offY() - s), 0.0); return hypot(dx, dy) }
        fun free() {
            steps.clear(); if (::ground.isInitialized) ground.free(); if (map != 0) gl.deleteTexture(map); roads?.free(); solid?.free()
            for (m in listOf(conifers, leafy, posts, pools)) m?.let { gl.deleteVertexArray(it.near[0]); it.far?.let { f -> gl.deleteVertexArray(f[0]) }; it.buffers.forEach(gl::deleteBuffer) }
        }
    }

    class Key(val z: Int, val x: Int, val y: Int) { override fun equals(other: Any?) = other is Key && z == other.z && x == other.x && y == other.y; override fun hashCode() = (z * 31 + x) * 31 + y }

    private val source = source
    private val dem = Dem(source, if (workers < 2) 8 else 24)
    /** Fetches the road ahead long before it is needed, at its leisure. */
    private val fetcher: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "lionflow-fetch").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val workers: ExecutorService = Executors.newFixedThreadPool(workers) { r -> Thread(r, "lionflow-world").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 } }
    /** Several things from the net at the same time: waiting for one after the other is what takes the time. */
    private val net: ExecutorService = Executors.newFixedThreadPool(if (workers < 2) 2 else 4) { r -> Thread(r, "lionflow-net").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 } }
    /** Lays the route on the roads, however much else there is to do. */
    private val router: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "lionflow-route").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 2 } }
    private val tiles = HashMap<Key, Tile>()
    private val asked = HashMap<Key, Double>()
    private val fails = HashMap<Key, Int>()
    private val made = ConcurrentLinkedQueue<Triple<Key, TileData?, Int>>()
    @Volatile private var round = 0
    /** Satellite pictures ready to be laid over their tiles. */
    private class Shot(val key: Key, val d: TileData, val px: ByteBuffer?)
    private val shots = ConcurrentLinkedQueue<Shot>()
    /** Goes up with every tile that arrives, so what lies on the ground is laid out again. */
    private var changes = 0
    @Volatile private var closed = false

    private var coming: Pair<Key, Tile>? = null
    /** The land of the tiles there are, for the working threads too (a new list with every change). */
    @Volatile private var lands: Map<Key, TileData> = emptyMap()
    private fun changed() { changes++; lands = tiles.entries.associate { it.key to it.value.d }; here.lands = lands }

    /** Everything is made anew (to or from satellite pictures). The last picture stays until there is land again. */
    private fun drop() { ready = false; round++; coming?.second?.free(); coming = null; tiles.values.forEach { it.free() }; tiles.clear(); asked.clear(); fails.clear(); changed() }

    private fun build(k: Key, sat: Boolean, plain: Boolean, turn: Int, dots: Int, bake: DoubleArray?) {
        if (turn != round || closed) return
        // Nothing is drawn until the land is there: then this may take what the phone has.
        val calm = Thread.MIN_PRIORITY + 1; val want = if (ready) calm else Thread.NORM_PRIORITY
        if (Thread.currentThread().priority != want) Thread.currentThread().priority = want
        val t = try { TileBuild(source, dem, sat, dots, bake, plain).let { if (k.z == TileBuild.NEAR) it.near(k.x, k.y) else it.far(k.x, k.y) } }
            catch (e: Throwable) { log("tile ${k.z}/${k.x}/${k.y}: ${e.javaClass.simpleName} ${e.message}"); null }
        made += Triple(k, t, turn)
    }

    private var tended = -1.0
    private fun tend(now: Double) {
        // A part at a time goes up to the chip, so the picture never stutters.
        var room = if (hasten) 999 else if (!ready) 12 else 1
        while (room-- > 0) {
            val c = coming
            if (c != null) { if (c.second.step()) { coming = null; tiles.remove(c.first)?.free(); tiles[c.first] = c.second.apply { born = now }; changed(); shadowAt = null }; continue }
            val (k, t, turn) = made.poll() ?: break
            if (turn != round) continue
            asked.remove(k)
            if (t == null) { fails.merge(k, 1, Int::plus); asked[k] = now + min(60.0, 3.0 * (fails[k] ?: 1)); continue }
            fails.remove(k); coming = k to Tile(t, k.z == TileBuild.NEAR)
        }
        shots.poll()?.let { s ->
            val t = tiles[s.key]
            if (t != null && t.d === s.d) { if (s.px != null) t.lay(s.px) else { t.photoFails++; t.photoAt = now + min(60.0, 3.0 * t.photoFails) } }
        }
        if (now - tended < 0.25 && !hasten) return
        tended = now
        val want = ArrayList<Pair<Key, Double>>()
        fun gap(p: Double, lo: Int, n: Int) = max(max(lo.toDouble() / n - p, p - (lo + 1.0) / n), 0.0)
        fun look(z: Int, ahead: Double, reach: Double, most: Int) {
            val n = 1 shl z; val px = carX + sin(camHead) * ahead / metres; val py = carY - cos(camHead) * ahead / metres; val r = reach / metres
            val list = ArrayList<Pair<Key, Double>>()
            for (y in floor((py - r) * n).toInt()..floor((py + r) * n).toInt()) for (x in floor((px - r) * n).toInt()..floor((px + r) * n).toInt()) {
                if (y < 0 || y >= n) continue
                val d = min(hypot(gap(px, x, n), gap(py, y, n)), hypot(gap(carX, x, n), gap(carY, y, n)) * 1.4) * metres
                if (d < reach) list += Key(z, x, y) to d
            }
            // The one the car is on first of all.
            list.sortWith(compareBy({ it.second }, { hypot(gap(carX, it.first.x, n), gap(carY, it.first.y, n)) })); want += list.take(most)
        }
        look(TileBuild.NEAR, 420.0, doubleArrayOf(420.0, 650.0, 900.0, 1050.0)[level], intArrayOf(4, 5, 7, 9)[level])
        look(TileBuild.FAR, 3000.0, doubleArrayOf(5_000.0, 8_000.0, 10_000.0, 12_000.0)[level], intArrayOf(2, 3, 5, 6)[level])
        val keep = want.map { it.first }.toHashSet()
        for ((k, _) in want) {
            if (k in tiles) continue
            val a = asked[k]
            // A time in [asked]: being worked on (−1), or not to be tried again before then.
            if (a != null && (a < 0 || a > now)) continue
            asked[k] = -1.0
            val sat = look.satellite; val plain = look.plain; val turn = round; val dots = intArrayOf(256, 512, 1024, 1024)[level]; val bake = if (lite) doubleArrayOf(-sun[0] / sun[2], -sun[1] / sun[2]) else null
            try {
                for (part in source.parts(k.z, k.x, k.y)) net.execute { if (turn == round && !closed) try { part() } catch (_: Throwable) { } }
                workers.execute { build(k, sat, plain, turn, dots, bake) }
            } catch (_: Exception) { }
        }
        // The land is drawn at once, as on a map; the satellite pictures are laid over it as they come, the closest first.
        if (look.satellite) for ((k, _) in want) {
            val t = tiles[k] ?: continue
            if (t.photo || now < t.photoAt || t.d.water == null) continue
            t.photoAt = Double.MAX_VALUE; val d = t.d; val turn = round
            try { net.execute { if (turn == round && !closed) shots += Shot(k, d, try { source.photo(k.z, k.x, k.y, d.groundN)?.let { d.lay(it) } } catch (e: Throwable) { if (!closed) log("photo ${k.z}/${k.x}/${k.y}: ${e.javaClass.simpleName} ${e.message}"); null }) } } catch (_: Exception) { }
        }
        val most = keep.size + if (lite) 1 else 4
        if (tiles.size > most) { tiles.entries.filter { it.key !in keep }.sortedByDescending { it.value.away() }.take(tiles.size - most).forEach { it.value.free(); tiles.remove(it.key) }; changed() }
        ahead()
    }

    private var warmed = -1e9
    /** The next 25 km are fetched to the phone while there is time (and coverage). */
    private fun ahead() {
        val r = route ?: return; val s = simAlong ?: return
        if (s - warmed < 6_000 || hasten) return
        warmed = s; val turn = round
        try { fetcher.execute {
            val seen = HashSet<Key>(); var m = s
            while (m < min(r.end, s + 25_000) && !closed && turn == round) {
                val p = r.soft(m); val n = 1 shl TileBuild.NEAR; val fx = p[0] * n; val fy = p[1] * n; val x = fx.toInt(); val y = fy.toInt()
                if (seen.add(Key(TileBuild.NEAR, x, y))) source.warm(TileBuild.NEAR, x, y)
                // And the one beside it, on the side the road is closest to.
                val dx = fx - x - 0.5; val dy = fy - y - 0.5; val k = if (abs(dx) > abs(dy)) Key(TileBuild.NEAR, x + (if (dx > 0) 1 else -1), y) else Key(TileBuild.NEAR, x, y + (if (dy > 0) 1 else -1))
                if (seen.add(k)) source.warm(k.z, k.x, k.y)
                m += 350
            }
        } } catch (_: Exception) { }
    }

    /** The land and the roads as seen from a place ([x], [y] on the flat map): everything in metres from it. */
    private class Lay(var lands: Map<Key, TileData>, var x: Double, var y: Double, var metres: Double) {
        fun land(px: Double, py: Double): Double? {
            val mx = x + px / metres; val my = y - py / metres
            for (z in ZOOMS) { val n = 1 shl z; val t = lands[Key(z, floor(mx * n).toInt(), floor(my * n).toInt())] ?: continue; return t.land((mx * n - t.x) * t.size, -(my * n - t.y) * t.size) }
            return null
        }
        /** The road at a place, else the land: how high, and how much it rises to the east and to the north. [prev]: how high it was just before, to stay on a bridge or under it. */
        fun road(px: Double, py: Double, prev: Double?): DoubleArray? {
            val mx = x + px / metres; val my = y - py / metres; val n = 1 shl TileBuild.NEAR
            lands[Key(TileBuild.NEAR, floor(mx * n).toInt(), floor(my * n).toInt())]?.let { t -> t.net.at((mx * n - t.x) * t.size, -(my * n - t.y) * t.size, prev)?.let { return it } }
            return land(px, py)?.let { doubleArrayOf(it, 0.0, 0.0) }
        }
        private fun found(k: Key, t: TileData, f: RoadNet.Found, tube: Tube? = null): Road {
            val n = (1 shl TileBuild.NEAR) * t.size; val a = f.at
            return Road((k.x.toLong() shl 40) or (k.y.toLong() shl 20) or f.road.toLong() or (if (tube != null) Road.UNDER else 0L), t.x.toDouble() / (1 shl TileBuild.NEAR) + a[0] / n, t.y.toDouble() / (1 shl TileBuild.NEAR) - a[1] / n, a[2], a[3], a[4], f.one, f.lane, f.wide, f.small, a[5], tube?.mouth(a[0], a[1]) ?: Road.FAR, tube?.short == true, tube?.half ?: 0.0)
        }
        /** The roads within [r] metres of a place on the flat map; the tunnels too with [under]. */
        fun roads(mx: Double, my: Double, r: Double, under: Boolean = false): List<Road> {
            val out = ArrayList<Road>(); val n = 1 shl TileBuild.NEAR; val e = r / metres
            for (j in floor((my - e) * n).toInt()..floor((my + e) * n).toInt()) for (i in floor((mx - e) * n).toInt()..floor((mx + e) * n).toInt()) {
                val k = Key(TileBuild.NEAR, i, j); val t = lands[k] ?: continue
                t.net.near((mx * n - i) * t.size, -(my * n - j) * t.size, r) { out += found(k, t, it) }
                if (under) t.below?.near((mx * n - i) * t.size, -(my * n - j) * t.size, r) { out += found(k, t, it, t.tubes[it.road]) }
            }
            return out
        }
        /** The road [id] where it is closest to a place. */
        fun on(id: Long, mx: Double, my: Double, head: Double?): Road? {
            val n = 1 shl TileBuild.NEAR; val k = Key(TileBuild.NEAR, (id shr 40).toInt(), (id shr 20 and 0xfffff).toInt()); val t = lands[k] ?: return null
            val under = Road.under(id); val net = (if (under) t.below else t.net) ?: return null
            return net.on((id and (Road.UNDER - 1)).toInt(), (mx * n - k.x) * t.size, -(my * n - k.y) * t.size, head?.let { sin(it) } ?: 0.0, head?.let { cos(it) } ?: 0.0)?.let { found(k, t, it, if (under) t.tubes[it.road] else null) }
        }
        companion object { val ZOOMS = intArrayOf(TileBuild.NEAR, TileBuild.FAR) }
    }
    private val here = Lay(emptyMap(), 0.0, 0.0, Merc.ROUND)
    private fun land(x: Double, y: Double) = here.land(x, y)
    private fun road(x: Double, y: Double, prev: Double?) = here.road(x, y, prev)

    // ---------------- the car ----------------

    private var carX = 0.0; private var carY = 0.0
    /** Metres for the whole width of the map, where the car is. */
    private var metres = Merc.ROUND
    private var carZ = 0.0; private var zKnown = false
    private var simAlong: Double? = null; private var simV = 0.0
    private var carHead = 0.0; private var camHead = 0.0; private var aimed = false
    private var last = 0.0; private var brake = 0.0
    private var dist = 30.0; private var ratio = 0.42; private var lift = 0.0

    private var frames = 0
    /** How far what is drawn is from where the last position says, and how fast that closes: along the route, or on the map. */
    private var seenAt = -1.0; private var offA = 0.0; private var offV = 0.0; private var offX = 0.0; private var offY = 0.0; private var offVx = 0.0; private var offVy = 0.0; private var lastVx = 0.0; private var lastVy = 0.0
    private fun wrap(a: Double): Double { var d = a % (2 * PI); if (d > PI) d -= 2 * PI; if (d < -PI) d += 2 * PI; return d }

    private fun spot(r: Line, m: Double) = r.soft(m)
    private fun way(r: Line, a: Double, b: Double) = r.way(a, b)

    /** Where the position says the car is, moved on softly; and how far from there it is drawn, to be on the road (metres east and north). */
    private var rawX = 0.0; private var rawY = 0.0
    private var fixE = 0.0; private var fixN = 0.0; private var fixVe = 0.0; private var fixVn = 0.0
    private val street = Street({ x, y, r -> here.roads(x, y, r, true) }, { id, x, y, head -> here.on(id, x, y, head) })
    /** Along the route: how far to the right of the middle of the road one drives, as laid (metres along, metres). */
    private var lanes: Pair<DoubleArray, DoubleArray>? = null; private var side = 0.0
    private var several: BooleanArray? = null; private val lane = Lanes()
    private fun laneAt(m: Double): Double {
        val (a, o) = lanes ?: return 0.0; val i = a.binarySearch(m).let { if (it >= 0) it else -it - 2 }; if (i < 0) return o[0]; if (i >= a.size - 1) return o.last()
        return o[i] + (o[i + 1] - o[i]) * ((m - a[i]) / (a[i + 1] - a[i]).coerceAtLeast(1e-6))
    }

    /** Whether there are several lanes the same way [m] metres along the route. */
    private fun many(m: Double): Boolean { val a = lanes?.first ?: return false; val i = a.binarySearch(m).let { if (it >= 0) it else -it - 2 }; return several?.getOrNull(i.coerceAtLeast(0)) == true }
    /** Tells [lane] how far to the side of the middle of the road the new position is. [c]: the middle there, and the way the road runs. */
    private fun overtakes(p: Pose, c: DoubleArray) {
        val e = (Merc.x(p.lon) - c[0]) * metres; val n = -(Merc.y(p.lat) - c[1]) * metres; val right = e * cos(c[2]) - n * sin(c[2])
        lane.fix(if (look.left) -right else right, p.speed, p.wrong, p.at)
    }
    private fun overtakes(p: Pose, head: Double?) {
        val r = street.place(Merc.x(p.lon), Merc.y(p.lat), head)?.takeIf { it.wide } ?: return; val s = r.way(head ?: return)
        overtakes(p, doubleArrayOf(r.x, r.y, atan2(r.dx * s, r.dy * s)))
    }

    /** Puts the car on the road the position is nearest to, in its own lane. Gives the way the road runs there. */
    private fun keepToRoad(head: Double?, dt: Double): Double? {
        val h = head ?: carHead.takeIf { aimed }
        val r = street.place(rawX, rawY, h); bore = r?.takeIf { it.under }; var e = 0.0; var n = 0.0; var way: Double? = null
        if (r != null) {
            val s = r.way(h ?: 0.0); val dx = r.dx * s; val dy = r.dy * s; val lane = (if (look.left) -r.lane else r.lane) * (if (r.wide && this.lane.out) -1 else 1)
            // Only sideways: how far it has come along the road is as the position says.
            e = (r.x - rawX) * metres; n = -(r.y - rawY) * metres; val on = e * dx + n * dy; e += dy * lane - dx * on; n += -dx * lane - dy * on
            way = atan2(dx, dy).takeIf { h == null || abs(wrap(it - h)) < 1.1 }
        }
        if (!aimed) { fixE = e; fixN = n; fixVe = 0.0; fixVn = 0.0 }
        var left = dt
        while (left > 1e-6) {
            val t = min(left, 0.04); left -= t
            // Softly, also when it turns out to be another road: no more than so much of a pull to the side.
            var ae = HOLD * HOLD * (e - fixE) - 2 * HOLD * fixVe; var an = HOLD * HOLD * (n - fixN) - 2 * HOLD * fixVn; val a = hypot(ae, an); if (a > PULL) { ae *= PULL / a; an *= PULL / a }
            fixVe += ae * t; fixVn += an * t; fixE += fixVe * t; fixN += fixVn * t
        }
        return way
    }

    /** Without a route: the tunnel the car is in. */
    private var bore: Road? = null
    /** Without a route: the last position that is believed. */
    private var sure: Pose? = null; private var doubted = 0
    /** The satellites are gone in a tunnel, or close before one: the car goes on along the road from here, as fast as it drives. [owed]: metres it is behind, as the map there isn't read yet. */
    private var guess: Road? = null; private var guessHead = 0.0; private var owed = 0.0; private var out = false; private var looked = false
    /** There is a new position to go by. */
    private var fresh = false
    /** The speed from the satellites against the one the car tells. */
    private var gauge: Double? = null

    /** The road the car is on, when it goes into a tunnel close ahead (or is one). */
    private fun ahead(q: Pose): Road? {
        val h = q.heading?.let { Math.toRadians(it) } ?: return null; if (q.speed < 3) return null
        return street.place(rawX, rawY, h)?.takeIf { it.under || street.leads(it, h, max(60.0, q.speed * 5), metres) }
    }

    /** In a tunnel phones still give positions: a guess that is far off, or the last place over and over. */
    private fun believes(p: Pose): Boolean {
        val q = sure ?: return true
        if (p.wrong <= 12 || p.at - q.at > 1800 || p.at < q.at || guess == null && bore == null && ahead(q) == null) return true
        if (p.wrong >= 60) return false
        if (q.speed > 6 && p.speed < 2) return false
        if (p.wrong < 20 || hypot(Merc.x(p.lon) - rawX, Merc.y(p.lat) - rawY) * metres < 40) return true
        // Moving, and again and again somewhere else: then it did take another way.
        return p.speed > 2 && ++doubted >= 4
    }

    /** Goes on along the road without satellites. False when there is no tunnel here, and so no reason to guess. */
    private fun goOn(p: Pose, q: Pose, now: Double, dt: Double): Boolean {
        val g = guess ?: run {
            if (looked) return false
            looked = true; val r = ahead(q) ?: return false; val h = Math.toRadians(q.heading!!)
            // From where it is drawn, over onto the middle of the road.
            fixE += (rawX - r.x) * metres; fixN -= (rawY - r.y) * metres; val s = r.way(h); guessHead = atan2(r.dx * s, r.dy * s); owed = 0.0; out = false; r
        }
        val v = p.car?.let { c -> gauge?.let { it * c } } ?: q.speed; var at = g
        if (!out) {
            owed += v * dt; val go = min(owed, v * dt * 3); val to = street.along(g, guessHead, go, metres)
            at = to.road; guessHead = to.head; owed -= go - to.left; out = to.open
        }
        guess = at; street.guessed(at, now); rawX = at.x; rawY = at.y
        val moves = if (out || owed > v) 0.0 else v
        simV += (moves - simV) * min(1.0, dt * 3); offX = 0.0; offY = 0.0; offVx = 0.0; offVy = 0.0; lastVx = sin(guessHead) * moves / metres; lastVy = -cos(guessHead) * moves / metres
        return true
    }

    private fun drive(now: Double, dt: Double) {
        val p = pose ?: return; val r = route
        val age = (now - p.at).coerceAtLeast(0.0)
        var head: Double? = p.heading?.let { Math.toRadians(it) }; var aim = head
        if (r != null && p.along != null && r.m.size > 1) {
            // Along the road as fast as the car drives, a little faster or slower to where it really is.
            val to = p.along + p.speed * min(age, 2.5)
            val old = simAlong ?: to
            // A new position is never quite where the car was drawn: the difference is let out softly, like a spring, so
            // neither the place nor the speed jumps.
            if (p.at != seenAt) { if (many(p.along)) overtakes(p, r.soft(p.along).let { c -> doubleArrayOf(c[0], c[1], way(r, p.along - 9, p.along + 9) ?: 0.0) }); seenAt = p.at; offA = old + p.speed * dt - to; offV = simV - p.speed; if (abs(offA) > 150 || simAlong == null) { offA = 0.0; offV = 0.0 } }
            offV += (-SPRING * SPRING * offA - 2 * SPRING * offV) * dt; offA += offV * dt
            var s = (to + offA).coerceIn(0.0, r.end)
            // Not backwards for a small mistake.
            if (s < old && old - s < 12) s = old
            val v = if (dt > 0) ((s - old) / dt).coerceIn(0.0, 90.0) else p.speed
            brake += ((if (v < simV - 0.03) 1.0 else 0.0) - brake) * min(1.0, dt * 3); simV += (v - simV) * min(1.0, dt * 12); simAlong = s
            val q = spot(r, s); carX = q[0]; carY = q[1]
            head = way(r, s - 3, s + 3) ?: head
            // In its own lane, not on the middle of the road.
            side += (laneAt(s) * (if (lane.out && many(s)) -1 else 1) - side) * (if (aimed) 1 - exp(-dt * 2.0) else 1.0)
            (way(r, s - 7, s + 7) ?: head)?.let { h -> carX += cos(h) * side / metres; carY += sin(h) * side / metres }
            rawX = carX; rawY = carY; fixE = 0.0; fixN = 0.0; fixVe = 0.0; fixVn = 0.0; street.forget()
            val look = 9 + simV * 1.25; aim = way(r, s - 2, s + look) ?: head
            sure = null; guess = null; bore = null
        } else {
            simAlong = null
            fresh = p.at != seenAt; seenAt = p.at
            if (fresh) { fresh = believes(p); if (fresh) { sure = p; guess = null; looked = false; doubted = 0; if (p.car != null && p.speed > 8 && p.car > 2) gauge = (p.speed / p.car).coerceIn(0.4, 3.0).let { g -> gauge?.let { it + (g - it) * 0.2 } ?: g } } }
            val q = sure ?: p
            if (aimed && now - q.at > 1.6 && goOn(p, q, now, dt)) { head = guessHead; aim = guessHead; keepToRoad(head, dt)?.let { head = it; aim = it }; carX = rawX + fixE / metres; carY = rawY - fixN / metres; side = 0.0 }
            else head = free(q, now, dt).also { aim = it }
        }
        metres = Merc.span(carY); here.x = carX; here.y = carY; here.metres = metres
        if (head == null) head = carHead
        if (aim == null) aim = head
        if (!aimed) { carHead = head; camHead = aim; aimed = true }
        carHead = wrap(carHead + wrap(head - carHead) * (1 - exp(-dt * 7)))
        camHead = wrap(camHead + wrap(aim - camHead) * (1 - exp(-dt * 2.6)))
        (if (bore != null) land(0.0, 0.0) else road(0.0, 0.0, if (zKnown) carZ else null)?.get(0))?.let { z -> if (!zKnown || abs(z - carZ) > 25) { carZ = z; zKnown = true } else carZ += (z - carZ) * (1 - exp(-dt * 6)) }
    }

    /** Without a route: on from the last position [p]. Gives the way the car drives. */
    private fun free(p: Pose, now: Double, dt: Double): Double? {
        var head = p.heading?.let { Math.toRadians(it) }; val age = (now - p.at).coerceAtLeast(0.0)
        simV += (p.speed - simV) * min(1.0, dt * 3)
        var x = Merc.x(p.lon); var y = Merc.y(p.lat); val moves = head != null && p.speed > 1.0
        val vx = if (moves) sin(head!!) * p.speed / metres else 0.0; val vy = if (moves) -cos(head!!) * p.speed / metres else 0.0; val on = min(age, 2.0)
        x += vx * on; y += vy * on
        if (fresh) { street.fix(Merc.x(p.lon), Merc.y(p.lat), head.takeIf { p.speed > 1.5 }, p.speed, p.wrong, p.at, metres); overtakes(p, head); if (!aimed || hypot(x - rawX, y - rawY) * metres > 200) { offX = 0.0; offY = 0.0; offVx = 0.0; offVy = 0.0 } else { offX = rawX + vx * dt - x; offY = rawY + vy * dt - y; offVx = lastVx - vx; offVy = lastVy - vy } }
        offVx += (-SPRING * SPRING * offX - 2 * SPRING * offVx) * dt; offVy += (-SPRING * SPRING * offY - 2 * SPRING * offVy) * dt; offX += offVx * dt; offY += offVy * dt
        rawX = x + offX; rawY = y + offY; keepToRoad(head, dt)?.let { head = it }
        carX = rawX + fixE / metres; carY = rawY - fixN / metres; side = 0.0; lastVx = vx + offVx; lastVy = vy + offVy
        return head
    }

    // ---------------- light ----------------

    private var sun = doubleArrayOf(0.4, -0.5, 0.75)
    private val sunCol = FloatArray(3); private val ambUp = FloatArray(3); private val ambLow = FloatArray(3); private val skyTop = FloatArray(3); private val skyLow = FloatArray(3); private val glow = FloatArray(3)
    private var night = 0f
    /** The time of day the light is for, in milliseconds (UTC). */
    var clock = 0L
    private var lightFor = Triple(-1L, false, 0)

    private fun light() {
        val key = Triple(clock / 120_000, look.dark, (carY * 2000).toInt())
        if (key == lightFor) return
        lightFor = key; shadowAt = null
        // Where the sun stands now (good to about a degree).
        val lat = Math.toRadians(Merc.lat(carY)); val lon = Merc.lon(carX)
        val days = clock / 86_400_000.0 - 10_957.5; val g = Math.toRadians(357.529 + 0.98560028 * days); val q = 280.459 + 0.98564736 * days
        val l = Math.toRadians(q + 1.915 * sin(g) + 0.020 * sin(2 * g)); val e = Math.toRadians(23.439)
        val dec = asin(sin(e) * sin(l)); val ra = atan2(cos(e) * sin(l), cos(l))
        val gmst = 280.46061837 + 360.98564736629 * days; val ha = Math.toRadians(gmst + lon) - ra
        val alt = asin(sin(lat) * sin(dec) + cos(lat) * cos(dec) * cos(ha)); val az = atan2(-sin(ha), tan(dec) * cos(lat) - sin(lat) * cos(ha))
        fun set(a: FloatArray, r: Double, g2: Double, b: Double) { a[0] = r.toFloat(); a[1] = g2.toFloat(); a[2] = b.toFloat() }
        if (look.dark) {
            // Night: a moon high up to the left of the road, so houses keep their shape.
            night = 1f
            val a = 2.4; val h = Math.toRadians(42.0); sun = doubleArrayOf(sin(a) * cos(h), cos(a) * cos(h), sin(h))
            set(sunCol, 0.34, 0.46, 0.72); set(ambUp, 0.115, 0.150, 0.245); set(ambLow, 0.07, 0.07, 0.09)
            set(skyTop, 0.006, 0.014, 0.045); set(skyLow, 0.085, 0.105, 0.185); set(glow, 0.10, 0.12, 0.17)
        } else {
            night = 0f
            // Day: from where the sun is. Low sun gives warm light and long shadows, but never so low that the streets go dark.
            val d = Math.toDegrees(alt); val h = Math.toRadians(d.coerceIn(17.0, 58.0)); sun = doubleArrayOf(sin(az) * cos(h), cos(az) * cos(h), sin(h))
            val warm = (1 - (d - 4) / 18).coerceIn(0.0, 1.0)
            fun mix(a: Double, b: Double) = a + (b - a) * warm
            set(sunCol, mix(2.75, 3.05), mix(2.52, 2.00), mix(2.16, 1.08)); set(ambUp, mix(0.40, 0.42), mix(0.54, 0.47), mix(0.80, 0.70)); set(ambLow, mix(0.27, 0.30), mix(0.25, 0.23), mix(0.21, 0.19))
            set(skyTop, mix(0.15, 0.17), mix(0.39, 0.35), mix(0.86, 0.70)); set(skyLow, mix(0.72, 1.05), mix(0.98, 0.84), mix(1.28, 0.76)); set(glow, mix(0.80, 1.70), mix(0.66, 0.92), mix(0.45, 0.34))
        }
    }

    // ---------------- the camera ----------------

    private lateinit var cam: Mat.View
    private var vp = FloatArray(16)
    private var lensX = 0.0; private var lensY = 0.0
    private var dot = 0f

    private fun aim(dt: Double, first: Boolean) {
        val r = route; val s = simAlong; val t = turnAt
        val far = 1.42.pow(-closer.toDouble())
        var wantD = (17.0 + simV * 0.95) * far; var wantR = 0.40
        if (r != null && s != null && t != null && t - s in -12.0..240.0) { val k = ((230 - (t - s)) / 130).coerceIn(0.0, 1.0); wantR += 0.27 * k; wantD *= 1 + 0.22 * k }
        // Further out it is looked at from higher up, as on a map.
        wantR += ((wantD - 60) / 500).coerceIn(0.0, 1.1)
        if (flat) { wantD = (170.0 + simV * 9) * far; wantR = 40.0 }
        // In a tunnel close behind the car, under the roof.
        if (inside) { val back = (11.5 + simV * 0.09) * far.coerceIn(0.8, 1.25); var x = -sin(camHead) * back; var y = -cos(camHead) * back
            // Behind it as the tunnel bends, so the walls are never in the way.
            inHall()?.let { q -> x = 0.0; y = 0.0; for (k in -2..2) { val e = hallAt(q[0] - back + k * 2.0); x += (e[0] + e[2] * q[1] * 0.75) / 5; y += (e[1] + e[3] * q[1] * 0.75) / 5 } }
            view(doubleArrayOf(x, y, 4.2)); indoors = true; return }
        val first = first || indoors; indoors = false
        val k = if (first) 1.0 else 1 - exp(-dt * 1.7)
        dist += (wantD - dist) * k; ratio += (wantR - ratio) * k
        val ground = dist / sqrt(1 + ratio * ratio) * 1.08; var up = ground * ratio + 1.2
        val ex = -sin(camHead) * ground; val ey = -cos(camHead) * ground
        // Over any hill between the eye and the car.
        var need = 0.0
        for (i in 1..4) { val f = i / 4.0; land(ex * f, ey * f)?.let { g -> need = max(need, (g - carZ + 2.5 - (1.0 + (up - 1.0) * f)) / f) } }
        lift += (max(0.0, need) - lift) * (if (first) 1.0 else 1 - exp(-dt * 3)); up += lift
        view(doubleArrayOf(ex, ey, up))
    }

    /** Looks at the car from [eye], in metres from it. */
    private fun view(eye: DoubleArray) {
        cam = Mat.look(eye, doubleArrayOf(0.0, 0.0, 1.1))
        val cx = (fx0 + fx1) / 2 / w * 2 - 1; val cy = 1 - (fy0 + (fy1 - fy0) * (if (flat) 0.70 else 0.73)) / h * 2
        lensX = cx.toDouble(); lensY = cy.toDouble()
        vp = Mat.mul(Mat.lens(FOV, w.toDouble() / h, 1.4, 45_000.0, lensX, lensY), cam.matrix())
        dot = (2 * tan(Math.toRadians(FOV) / 2) / h).toFloat()
    }

    /** Where a place lands on the screen (−1 to 1, and how far away), or null behind the eye. */
    private fun project(x: Double, y: Double, z: Double): FloatArray? {
        val p = FloatArray(4) { (vp[it] * x + vp[4 + it] * y + vp[8 + it] * z + vp[12 + it]).toFloat() }
        return if (p[3] < 1f) null else floatArrayOf(p[0] / p[3], p[1] / p[3], p[3])
    }

    // ---------------- one picture ----------------

    fun frame(now: Double) {
        if (closed || w <= 0 || h <= 0 || pose == null) return
        val first = last == 0.0; val dt = if (first) 0.0 else (now - last).coerceIn(0.0, 0.25); last = now
        frames++; if (ready && frames % 12 == 0) prog.one()
        drive(now, dt); light(); tend(now); layRoute(now)
        // Nothing is drawn before there is land to stand on. The time until then goes to getting everything else ready.
        if (!ready) {
            val made = prog.start()
            ready = made && Key(TileBuild.NEAR, floor(carX * (1 shl TileBuild.NEAR)).toInt(), floor(carY * (1 shl TileBuild.NEAR)).toInt()) in tiles
            if (!ready) return
            // Now that there is land, the car stands on it.
            drive(now, 0.0); aim(dt, true)
        }
        tunnel(dt); if (inside) dig(now); aim(dt, first)
        if (!lite && !inside) shadows()
        gl.bindFramebuffer(Gl.FRAMEBUFFER, screen); gl.viewport(0, 0, w, h)
        gl.depthMask(true); gl.colorMask(true); gl.disable(Gl.BLEND); gl.enable(Gl.DEPTH_TEST); gl.depthFunc(Gl.LEQUAL); gl.disable(Gl.CULL)
        if (inside) hall() else outside(now)
        // Into the dark and out into the light: over from one to the other in the middle of it.
        val v = if (flat) 0.0 else if (inside) (1 - deep) * 2 else deep * 2
        if (v > 0.01) { gl.enable(Gl.BLEND); gl.blendFunc(Gl.SRC_ALPHA, Gl.ONE_MINUS_SRC_ALPHA); gl.disable(Gl.DEPTH_TEST); val p = prog.veil.use(); if (low || look.dark) p.f("uCol", .015f, .02f, .03f, v.toFloat()) else p.f("uCol", .80f, .86f, .91f, v.toFloat()); square.draw(); gl.enable(Gl.DEPTH_TEST); gl.disable(Gl.BLEND) }
    }

    /** What is drawn on in the end (0: the screen itself). */
    var screen = 0

    private fun common(p: Prog): Prog {
        p.use(); p.m("uVP", vp); p.f("uEye", cam.eye[0].toFloat(), cam.eye[1].toFloat(), cam.eye[2].toFloat()); p.f("uFwd", cam.fwd[0].toFloat(), cam.fwd[1].toFloat(), cam.fwd[2].toFloat())
        p.f("uSun", sun[0].toFloat(), sun[1].toFloat(), sun[2].toFloat()); p.v3("uSunCol", sunCol); p.v3("uAmbUp", ambUp); p.v3("uAmbLow", ambLow); p.v3("uSkyTop", skyTop); p.v3("uSkyLow", skyLow); p.v3("uGlow", glow)
        p.f("uHaze", if (look.dark) 1.7e-4f else 1.15e-4f); p.f("uNight", night); p.f("uDir", sin(carHead).toFloat(), cos(carHead).toFloat()); p.f("uBeam", 1.5f)
        val s = shadowAt; p.f("uShadowOn", if (s != null && !lite) 1f else 0f); p.f("uShadowDot", if (level > 2) 1f / 2048f else 1f / 1024f)
        if (inside) { p.f("uSun", 0f, 0f, 1f); p.f("uSunCol", .62f, .56f, .47f); p.f("uAmbUp", .34f, .33f, .31f); p.f("uAmbLow", .16f, .16f, .16f); p.f("uSkyTop", .16f, .155f, .145f); p.f("uSkyLow", .20f, .195f, .185f); p.f("uGlow", 0f, 0f, 0f); p.f("uHaze", 0f); p.f("uNight", 1f); p.f("uShadowOn", 0f) }
        else if (s != null) p.m("uShadowM", Mat.mul(s.m, Mat.place((carX - s.x) * metres, -(carY - s.y) * metres, carZ - s.z, 0.0, 1.0)))
        p.i("uNoise", 1); p.i("uShadow", 2)
        return p
    }
    private fun tile(p: Prog, t: Tile) { p.f("uTile", t.offX().toFloat(), t.offY().toFloat(), (-carZ).toFloat()); p.f("uScale", t.scale().toFloat()) }

    private fun outside(now: Double) {
        gl.clearColor(0.1f, 0.1f, 0.1f, 1f); gl.clear(Gl.COLOR_BIT or Gl.DEPTH_BIT)
        gl.activeTexture(Gl.TEXTURE0 + 1); gl.bindTexture(Gl.TEX2D, noise); gl.activeTexture(Gl.TEXTURE0 + 2); gl.bindTexture(Gl.TEX2D, shadowMap()); gl.activeTexture(Gl.TEXTURE0)
        val near = tiles.values.filter { it.near && seen(it) }.sortedBy { it.away() }; val far = tiles.values.filter { !it.near && seen(it) }.sortedBy { it.away() }
        // Water and clouds lie still: nothing but the map itself may move on the screen while driving (Android Auto's rules).
        val time = 0f

        val g = common(prog.ground); g.i("uMap", 0); g.f("uTime", time)
        for (t in near + far) {
            tile(g, t); g.f("uSize", t.d.size.toFloat()); g.f("uFar", if (t.near) 0f else 1f); g.f("uPhoto", if (t.photo) 1f else 0f); gl.bindTexture(Gl.TEX2D, t.map)
            if (t.near) t.ground.draw()
            else {
                // Only the blocks no near tile covers.
                val each = t.body / 64; var from = -1
                for (b in 0..64) {
                    val open = b < 64 && Key(TileBuild.NEAR, t.x * 8 + b % 8, t.y * 8 + b / 8) !in tiles
                    if (open && from < 0) from = b
                    if (!open && from >= 0) { t.ground.draw(from * each, (b - from) * each); from = -1 }
                }
                t.ground.draw(t.body, t.ground.count - t.body)
            }
        }

        gl.enable(Gl.BLEND); gl.blendFunc(Gl.SRC_ALPHA, Gl.ONE_MINUS_SRC_ALPHA)
        val rp = common(prog.road); rp.f("uDot", dot)
        if (look.yellow) rp.f("uCentre", .78f, .52f, .06f) else rp.f("uCentre", .72f, .72f, .72f)
        for (bridge in 0..1) {
            gl.depthMask(bridge == 1)
            for (pass in 0..1) {
                rp.f("uEdge", if (pass == 0) 1f else 0f); rp.f("uGrow", if (pass == 0) .60f else 0f); rp.f("uLift", if (pass == 0) .0100f else .0112f)
                for (t in near) { val s = t.roads ?: continue; tile(rp, t); rp.f("uPhoto", if (t.photo) 1f else 0f); if (bridge == 0) s.draw(0, t.d.roadSplit) else s.draw(t.d.roadSplit, s.count - t.d.roadSplit) }
            }
        }
        gl.depthMask(false)
        if (night > 0f) {
            gl.blendFunc(Gl.ONE, Gl.ONE); val q = common(prog.pool); q.f("uUp", 0f); q.f("uReach", 420f)
            for (t in near) t.pools?.let { m -> tile(q, t); gl.bindVertexArray(m.near[0]); gl.drawElementsInstanced(Gl.TRIANGLES, 6, Gl.UINT, 0, m.n) }
            gl.blendFunc(Gl.SRC_ALPHA, Gl.ONE_MINUS_SRC_ALPHA)
        }
        // Seen as on a map, a tunnel is a way over the dimmed land.
        val map = low && flat
        if (!map) { ribbon(false); blob() }
        gl.depthMask(true); gl.disable(Gl.BLEND)

        // Around the car on the screen, what stands in front of it is seen through.
        val c = project(0.0, 0.0, 1.0)
        fun hole(p: Prog) { if (c == null || map) p.f("uHole", -9999f, -9999f, 1f, 0f) else p.f("uHole", (c[0] * .5f + .5f) * w, (c[1] * .5f + .5f) * h, h * .17f, c[2] - 3f) }
        gl.enable(Gl.CULL); gl.cullFace(Gl.BACK)
        val b = common(prog.solid); hole(b)
        for (t in near) { val s = t.solid ?: continue; tile(b, t); b.f("uRise", rise(t, now), houseReach); s.draw() }
        run {
            val p = common(prog.tree); hole(p); p.f("uEye0", 0f, 0f, 0f)
            for (t in near) for (m in listOf(t.conifers, t.leafy)) {
                if (m == null) continue
                tile(p, t); p.f("uRise", rise(t, now))
                val at = m.at ?: continue; val share = treeShare; val reach = treeReach; val close = if (lite) 110.0 else 190.0
                val plots = (0 until TileData.PLOTS * TileData.PLOTS).filter { at[it + 1] > at[it] && t.plotAway(it) < reach && t.plotSeen(it) }
                // Whole trees close by, simple ones further off.
                p.f("uReach", 0f, close.toFloat()); for (q in plots) if (t.plotAway(q) < close) m.some(true, at[q], ((at[q + 1] - at[q]) * share).toInt())
                p.f("uReach", (close * .8).toFloat(), reach.toFloat()); for (q in plots) { val d = t.plotAway(q); m.some(false, at[q], ((at[q + 1] - at[q]) * share * (if (d > 700) 0.6 else 1.0)).toInt()) }
            }
        }
        val lp = common(prog.lamp); hole(lp); val lampReach = if (lite) 160f else 330f; lp.f("uReach", lampReach)
        for (t in near) if (t.away() < lampReach) t.posts?.let { m -> tile(lp, t); gl.bindVertexArray(m.near[0]); gl.drawElementsInstanced(Gl.TRIANGLES, m.nearCount, Gl.UINT, 0, m.n) }
        gl.disable(Gl.CULL)

        gl.depthFunc(Gl.LEQUAL); val s = common(prog.sky); val f = tan(Math.toRadians(FOV) / 2); val a = w.toDouble() / h
        s.f("uTime", time)
        s.f("uF", *FloatArray(3) { (cam.fwd[it] - cam.right[it] * lensX * f * a - cam.up[it] * lensY * f).toFloat() }.let { floatArrayOf(it[0], it[1], it[2]) }); s.f("uR", *vec(cam.right, f * a)); s.f("uU", *vec(cam.up, f))
        square.draw()

        gl.enable(Gl.BLEND); gl.blendFunc(Gl.SRC_ALPHA, Gl.ONE_MINUS_SRC_ALPHA); gl.depthMask(false)
        // Behind houses and hills the route shows faintly through.
        if (!map) { gl.depthFunc(Gl.GREATER); ribbon(true); gl.depthFunc(Gl.LEQUAL) }
        if (flat && deep > 0.01) { gl.disable(Gl.DEPTH_TEST); prog.veil.use().f("uCol", .015f, .02f, .035f, (deep * (if (look.dark) .42 else .50)).toFloat()); square.draw(); gl.enable(Gl.DEPTH_TEST) }
        if (map) { gl.depthMask(true); gl.clear(Gl.DEPTH_BIT); gl.depthMask(false); if (below) tubes(); ribbon(false); blob() }
        gl.depthMask(true); gl.disable(Gl.BLEND); car(); gl.enable(Gl.BLEND); gl.depthMask(false)
        arrow()
        gl.blendFunc(Gl.ONE, Gl.ONE_MINUS_SRC_ALPHA); beams()
        if (night > 0f) {
            gl.blendFunc(Gl.ONE, Gl.ONE); val q = common(prog.pool); q.f("uUp", 1f); q.f("uReach", 900f); q.f("uDot", dot); q.f("uRight", *vec(cam.right, 1.0)); q.f("uTop", *vec(cam.up, 1.0))
            for (t in near) t.pools?.let { m -> tile(q, t); gl.bindVertexArray(m.near[0]); gl.drawElementsInstanced(Gl.TRIANGLES, 6, Gl.UINT, 0, m.n) }
        }
        gl.blendFunc(Gl.SRC_ALPHA, Gl.ONE_MINUS_SRC_ALPHA); signs()
        gl.depthMask(true); gl.disable(Gl.BLEND)
    }

    private fun vec(v: DoubleArray, k: Double) = floatArrayOf((v[0] * k).toFloat(), (v[1] * k).toFloat(), (v[2] * k).toFloat())
    private fun Prog.f(n: String, vararg v: Float) = f(n, v[0], v[1], v[2])
    private fun rise(t: Tile, now: Double): Float { val k = if (hasten) 1.0 else ((now - t.born) / 0.9).coerceIn(0.0, 1.0); return (1 - (1 - k).pow(3)).toFloat() }

    /** Whether any of a tile can be in the picture. */
    private fun seen(t: Tile) = seen(t.offX(), t.offY(), t.span * metres)
    private fun seen(x0: Double, y1: Double, s: Double): Boolean {
        var left = 0; var right = 0; var behind = 0
        val hx = (tan(Math.toRadians(FOV) / 2) * w / h) * (1 + abs(lensX)) + 0.1
        for (i in 0..3) {
            val dx = x0 + (if (i and 1 == 0) 0.0 else s) - cam.eye[0]; val dy = y1 - (if (i and 2 == 0) 0.0 else s) - cam.eye[1]
            val q = hypot(cam.fwd[0], cam.fwd[1]).coerceAtLeast(1e-6); val f = (dx * cam.fwd[0] + dy * cam.fwd[1]) / q; val r = dx * cam.right[0] + dy * cam.right[1]
            // The ground close under the eye reaches a little behind it.
            val g = f + cam.eye[2] * 1.2 + 30
            if (g < 0) behind++
            if (r < -hx * max(g, 0.0) - 40) left++; if (r > hx * max(g, 0.0) + 40) right++
        }
        return behind < 4 && left < 4 && right < 4
    }

    // ---------------- shadows ----------------

    private class Shadow(val m: FloatArray, val x: Double, val y: Double, val z: Double, val cx: Double, val cy: Double)
    private var shadowAt: Shadow? = null
    private var blank = 0

    private fun shadowMap(): Int {
        if (shadowTex != 0) return shadowTex
        if (blank == 0) { blank = gl.genTexture(); gl.bindTexture(Gl.TEX2D, blank); gl.texImage2D(Gl.TEX2D, 0, Gl.DEPTH24, 1, 1, Gl.DEPTH, Gl.UINT, null); compare() }
        return blank
    }
    private fun compare() { gl.texParameteri(Gl.TEX2D, Gl.MIN, Gl.LINEAR); gl.texParameteri(Gl.TEX2D, Gl.MAG, Gl.LINEAR); gl.texParameteri(Gl.TEX2D, Gl.WRAP_S, Gl.CLAMP); gl.texParameteri(Gl.TEX2D, Gl.WRAP_T, Gl.CLAMP); gl.texParameteri(Gl.TEX2D, Gl.COMPARE_MODE, Gl.COMPARE_REF); gl.texParameteri(Gl.TEX2D, Gl.COMPARE_FUNC, Gl.LEQUAL) }

    private fun dropShadow() { shadowAt = null; if (shadowTex != 0) { gl.deleteTexture(shadowTex); gl.deleteFramebuffer(shadowFbo); shadowTex = 0; shadowFbo = 0 } }

    private fun shadows() {
        val side = if (level > 2) 2048 else 1024; val half = ((if (level > 2) 150.0 else 110.0) + dist).coerceAtMost(330.0); val ahead = half * 0.62
        val cx = carX + sin(camHead) * ahead / metres; val cy = carY - cos(camHead) * ahead / metres
        shadowAt?.let { if (hypot(it.cx - cx, it.cy - cy) * metres < half * 0.09) return }
        if (shadowTex == 0) {
            shadowTex = gl.genTexture(); gl.activeTexture(Gl.TEXTURE0 + 2); gl.bindTexture(Gl.TEX2D, shadowTex); gl.texImage2D(Gl.TEX2D, 0, Gl.DEPTH24, side, side, Gl.DEPTH, Gl.UINT, null); compare()
            shadowFbo = gl.genFramebuffer(); gl.bindFramebuffer(Gl.FRAMEBUFFER, shadowFbo); gl.framebufferTexture2D(Gl.FRAMEBUFFER, Gl.DEPTH_ATTACHMENT, Gl.TEX2D, shadowTex, 0); gl.drawBuffersNone()
            if (!gl.framebufferOk()) { log("no shadows on this phone"); gl.bindFramebuffer(Gl.FRAMEBUFFER, screen); level = 1; return }
        }
        val mx = (cx - carX) * metres; val my = -(cy - carY) * metres
        val v = Mat.look(doubleArrayOf(mx + sun[0] * 500, my + sun[1] * 500, sun[2] * 500), doubleArrayOf(mx, my, 0.0), doubleArrayOf(0.0, 1.0, 0.01))
        val m = Mat.mul(Mat.box(half, half, 10.0, 1100.0), v.matrix())
        gl.bindFramebuffer(Gl.FRAMEBUFFER, shadowFbo); gl.viewport(0, 0, side, side); gl.depthMask(true); gl.clear(Gl.DEPTH_BIT); gl.enable(Gl.DEPTH_TEST); gl.depthFunc(Gl.LEQUAL); gl.disable(Gl.BLEND); gl.disable(Gl.CULL)
        gl.enable(Gl.OFFSET_FILL); gl.polygonOffset(1.6f, 3f)
        for (t in tiles.values) {
            if (!t.near || max(abs(t.offX() + t.span * metres / 2 - mx), abs(t.offY() - t.span * metres / 2 - my)) > t.span * metres / 2 + half * 1.3) continue
            t.solid?.let { val q = prog.darkSolid.use(); q.m("uVP", m); tile(q, t); it.draw() }
            val dt = prog.darkTree.use(); dt.m("uVP", m); tile(dt, t)
            for (q in listOf(t.conifers, t.leafy)) { val at = q?.at ?: continue; for (k in 0 until TileData.PLOTS * TileData.PLOTS) if (at[k + 1] > at[k] && t.plotAway(k) < half * 1.7) q.some(t.plotAway(k) < 90, at[k], at[k + 1] - at[k]) }
        }
        gl.disable(Gl.OFFSET_FILL)
        shadowAt = Shadow(m, carX, carY, carZ, cx, cy)
    }

    // ---------------- the car, the route and what stands by it ----------------

    private fun model(): FloatArray {
        // Never too small to be seen; tilted as the road is.
        val k = max(1.12, if (flat) dist / 55.0 else if (inside) 1.0 else dist / 25.0)
        val a = road(sin(carHead) * 3, cos(carHead) * 3, carZ)?.get(0); val b = road(-sin(carHead) * 3, -cos(carHead) * 3, carZ)?.get(0)
        val m = Mat.place(0.0, 0.0, 0.06, carHead, k)
        if (a != null && b != null && !(low && flat) && !inside) { val s = ((a - b) / 6).coerceIn(-0.25, 0.25); m[6] = (s * k).toFloat() }
        return m
    }

    private fun car() {
        val c = carShape ?: shape(Models.car(Raster.rgb(look.paint), look.kind), 38.0).also { carShape = it }
        val p = common(prog.car); p.m("uModel", model()); p.f("uBrake", brake.toFloat()); gl.disable(Gl.CULL); c.draw()
    }

    private fun blob() { val p = common(prog.blob); p.m("uModel", model()); p.f("uDark", if (look.dark) .55f else .62f); square.draw() }

    private var ribbon: Shape? = null; private var ribbonFrom = -1e9; private var ribbonX = 0.0; private var ribbonY = 0.0; private var ribbonChanges = -1; private var ribbonAt = 0.0
    /** The tunnel the car is in: from and to, in metres along the route ([Double.MAX_VALUE]: the end isn't known yet). */
    private var under: Pair<Double, Double>? = null
    private var holes: List<Pair<Double, Double>> = emptyList()

    private class Laid(val shape: ByteBuffer, val idx: ByteBuffer, val holes: List<Pair<Double, Double>>, val route: Line, val x: Double, val y: Double, val lanes: Pair<DoubleArray, DoubleArray>, val several: BooleanArray)
    @Volatile private var laid: Laid? = null
    @Volatile private var laying = false

    /** The route as a band on the road, from a little behind the car to some kilometres ahead. Worked out beside the drawing. */
    private fun layRoute(now: Double) {
        laid?.let { l ->
            laid = null
            if (l.route === route) {
                ribbon?.free(); ribbonX = l.x; ribbonY = l.y; holes = l.holes; lanes = l.lanes; several = l.several; tunnels = l.route to l.holes; arrowFor = -1.0
                ribbon = Shape(gl, l.shape, l.idx, 32, listOf(Attr(0, 3, Gl.FLOAT, false, 0), Attr(1, 2, Gl.FLOAT, false, 12), Attr(2, 3, Gl.FLOAT, false, 20)), true)
            }
        }
        val r = route; val from = simAlong
        if (r == null || r.m.size < 2 || from == null || laying) return
        if (abs(from - ribbonFrom) < 200 && (ribbonChanges == changes || ribbon != null && now - ribbonAt < 0.7 && !hasten)) return
        ribbonFrom = from; ribbonChanges = changes; ribbonAt = now; laying = true; val left = look.left
        val lay = Lay(lands, carX, carY, metres); val reach = if (lite) 3000.0 else 6000.0
        try { router.execute { try { laid = lay(r, from, lay, reach, left) } catch (e: Throwable) { log("route: ${e.javaClass.simpleName} ${e.message}") } finally { laying = false } } } catch (_: Exception) { laying = false }
    }

    private fun lay(r: Line, from: Double, on: Lay, reach: Double, left: Boolean): Laid? {
        val metres = on.metres
        val end = min(r.end, from + reach); var m = max(0.0, from - 160)
        val x = ArrayList<Double>(); val y = ArrayList<Double>(); val z = ArrayList<DoubleArray>(); val at = ArrayList<Double>()
        var prev: Double? = null
        while (true) {
            val q = r.soft(m); val px = (q[0] - on.x) * metres; val py = -(q[1] - on.y) * metres
            val g = on.road(px, py, prev) ?: if (x.size > 4) break else doubleArrayOf(0.0, 0.0, 0.0)
            if (x.isEmpty() || hypot(px - x.last(), py - y.last()) > 0.05) { x += px; y += py; z += g; at += m }
            prev = g[0]
            if (m >= end) break
            m = min(end, m + if (m - from < 500) 5.0 else if (m - from < 1500) 11.0 else 40.0)
        }
        val n = x.size
        if (n < 2) return null
        // Which parts go through tunnels.
        val dark = BooleanArray(n)
        for ((k0, d) in on.lands) if (k0.z == TileBuild.NEAR && d.tunnels.isNotEmpty()) {
            val side = metres / (1 shl TileBuild.NEAR); val ox = (k0.x.toDouble() / (1 shl TileBuild.NEAR) - on.x) * metres; val oy = -(k0.y.toDouble() / (1 shl TileBuild.NEAR) - on.y) * metres; val sc = side / d.size
            for (k in 0 until n) {
                val lx = (x[k] - ox) / sc; val ly = (y[k] - oy) / sc
                if (dark[k] || lx < -30 || ly > 30 || lx > d.size + 30 || ly < -d.size - 30) continue
                val hx = if (k < n - 1) x[k + 1] - x[k] else x[k] - x[k - 1]; val hy = if (k < n - 1) y[k + 1] - y[k] else y[k] - y[k - 1]
                search@ for (u in d.tunnels) for (j in 0 until u.x.size - 1) {
                    val vx = (u.x[j + 1] - u.x[j]).toDouble(); val vy = (u.y[j + 1] - u.y[j]).toDouble(); val l2 = vx * vx + vy * vy; if (l2 < 1e-6) continue
                    val f = ((lx - u.x[j]) * vx + (ly - u.y[j]) * vy) / l2; if (f < 0 || f > 1) continue
                    if (hypot(lx - u.x[j] - vx * f, ly - u.y[j] - vy * f) < 5 && abs(vx * hx + vy * hy) > 0.8 * sqrt(l2) * hypot(hx, hy)) { dark[k] = true; break@search }
                }
            }
        }
        val found = ArrayList<Pair<Double, Double>>(); var k = 0
        while (k < n) {
            if (!dark[k]) { k++; continue }
            val a = k; while (k < n && dark[k]) k++
            val b = k - 1; val open = b == n - 1
            if (at[b] - at[a] > 25) found += at[a] to (if (open) Double.MAX_VALUE else at[b]) else for (j in a..b) dark[j] = false
        }
        // In the lane one drives in: as each road along the way has it, going over softly from one to the next.
        val own = DoubleArray(n); var last = Double.NaN; val several = BooleanArray(n)
        for (j in 0 until n) {
            val a = max(0, j - 1); val b = min(n - 1, j + 1); val h = atan2(x[b] - x[a], y[b] - y[a])
            if (!dark[j]) on.roads(on.x + x[j] / metres, on.y - y[j] / metres, 7.0).filter { it.off(h) < 0.6 }.minByOrNull { it.d + it.off(h) * 4 }?.let { last = if (left) -it.lane else it.lane; several[j] = it.wide }
            own[j] = last
        }
        val first = own.firstOrNull { !it.isNaN() } ?: 0.0; for (j in 0 until n) if (own[j].isNaN()) own[j] = first else break
        val lane = DoubleArray(n) { j -> var s = 0.0; var w = 0.0; var i = j; while (i >= 0 && at[j] - at[i] < 16) { val k = 1 - (at[j] - at[i]) / 16; s += own[i] * k; w += k; i-- }; i = j + 1; while (i < n && at[i] - at[j] < 16) { val k = 1 - (at[i] - at[j]) / 16; s += own[i] * k; w += k; i++ }; s / w }
        val v = Verts(n * 2 * 8); val ix = Idx(n * 6)
        for (j in 0 until n) {
            val a = max(0, j - 1); val b = min(n - 1, j + 1); val q = hypot(x[b] - x[a], y[b] - y[a]).coerceAtLeast(1e-6); val nx = -(y[b] - y[a]) / q; val ny = (x[b] - x[a]) / q
            for (side in SIDES) v.f(x[j] - nx * lane[j]).f(y[j] - ny * lane[j]).f(z[j][0] + (z[j][1] * nx + z[j][2] * ny) * (side * 3.0 - lane[j])).f(nx * side).f(ny * side).f(side).f(at[j]).f(if (dark[j]) 1f else 0f)
            if (j > 0) { val o = j * 2; ix.tri(o - 2, o - 1, o); ix.tri(o, o - 1, o + 1) }
        }
        return Laid(v.buffer(), numbers(ix.a, ix.n), found, r, on.x, on.y, at.toDoubleArray() to lane, several)
    }

    private fun col(c: Int, k: Double): FloatArray { fun l(s: Int): Double { return (((c shr s) and 255) / 255.0).pow(2.2) * k }; return floatArrayOf(l(16).toFloat(), l(8).toFloat(), l(0).toFloat()) }

    private fun ribbon(ghost: Boolean) {
        val b = ribbon ?: return
        val p = common(prog.route); p.f("uTile", ((ribbonX - carX) * metres).toFloat(), (-(ribbonY - carY) * metres).toFloat(), (-carZ).toFloat()); p.f("uScale", 1f)
        p.f("uDot", dot); p.f("uHalf", 2.05f); p.f("uLift", if (ghost) 0f else .0135f); p.v3("uCol", col(look.accent, if (look.dark) 0.95 else 0.80)); p.f("uBack", .16f, .17f, .19f); p.f("uClear", if (look.dark) .84f else .80f)
        p.f("uAlong", (simAlong ?: 0.0).toFloat()); p.f("uGhost", if (ghost) 1f else 0f); p.f("uDeep", deep.toFloat()); p.f("uEnd", 5500f)
        b.draw()
    }

    private var arrowShape: Shape? = null; private var arrowFor = -1.0; private var arrowBig = 0; private var arrowX = 0.0; private var arrowY = 0.0

    /** A big arrow standing over the road where the next turn is. */
    private fun arrow() {
        val r = route ?: return; val s = simAlong ?: return; val t = turnAt ?: return
        val left = t - s; if (left > 520 || left < -30) return
        // Bigger the further off it is, so it can be seen from afar.
        val big = Math.round((if (flat) dist / 150 else max(dist / 34, (left + dist) / 74)).coerceIn(1.0, 5.0) * 2).toInt()
        if (arrowFor != t || arrowBig != big) {
            arrowFor = t; arrowBig = big; arrowX = carX; arrowY = carY; arrowShape?.free(); arrowShape = null
            val k = big / 2.0; val a = max(0.0, t - 19 * k); val b = min(r.end, t + 15 * k); val n = 40
            val px = DoubleArray(n); val py = DoubleArray(n); val pz = DoubleArray(n); var prev: Double? = null
            for (i in 0 until n) {
                val m = a + (b - a) * i / (n - 1); var x = 0.0; var y = 0.0
                // Rounded, so it reads as one arrow.
                val q = r.soft(m, 8 * k); x = (q[0] - carX) * metres; y = -(q[1] - carY) * metres
                r.way(m - 7, m + 7)?.let { h -> val o = laneAt(m); x += cos(h) * o; y -= sin(h) * o }
                px[i] = x; py[i] = y; val g = road(x, y, prev)?.get(0) ?: carZ; prev = g; pz[i] = g
            }
            // Level across its length, over the highest part of the road under it.
            for (pass in 0..5) for (i in 1 until n - 1) pz[i] = max(pz[i], (pz[i - 1] + pz[i + 1]) / 2)
            val mesh = Models.arrow(px, py, pz, 1.05 * k, 0.5 * k)
            if (mesh.faces.isNotEmpty()) arrowShape = shape(mesh, 25.0)
        }
        val a = arrowShape ?: return
        val p = common(prog.arrow); p.f("uTile", ((arrowX - carX) * metres).toFloat(), (-(arrowY - carY) * metres).toFloat(), (-carZ).toFloat()); p.f("uScale", 1f); p.f("uUp", 1.9f * big / 2)
        val show = (min((520 - left) / 90, (left + 30) / 22)).coerceIn(0.0, 1.0).toFloat(); p.f("uShow", show)
        gl.depthMask(true); p.f("uGhost", 0f); a.draw(); gl.depthMask(false)
        gl.depthFunc(Gl.GREATER); p.f("uGhost", 1f); a.draw(); gl.depthFunc(Gl.LEQUAL)
    }

    private fun beams() {
        val p = common(prog.tube); gl.disable(Gl.CULL)
        for (s in stops) {
            val x = (Merc.x(s.lon) - carX) * metres; val y = -(Merc.y(s.lat) - carY) * metres; val d = hypot(x, y); if (d > 6000) continue
            val g = land(x, y) ?: continue
            p.f("uAt", x.toFloat(), y.toFloat(), (g - carZ).toFloat()); p.f("uR", max(2.4, d * 0.007).toFloat()); p.f("uH", max(60.0, d * 0.22).toFloat()); p.v3("uCol", if (s.kind == WAY) floatArrayOf(1f, .45f, .12f) else if (s.kind == GOAL) floatArrayOf(1f, 1f, 1f) else col(look.accent, 1.0)); p.f("uShow", 1f)
            tube.draw()
        }
    }

    private class Sign(val tex: Int, val w: Int, val h: Int)
    private val names = object : LinkedHashMap<String, Sign?>(64, 0.75f, true) {}
    private fun forgetNames() { names.values.forEach { it?.let { s -> gl.deleteTexture(s.tex) } }; names.clear() }
    private fun sign(key: String, make: () -> Art.Pic?): Sign? {
        if (names.containsKey(key)) return names[key]
        while (names.size > 60) { val e = names.entries.iterator().next(); e.value?.let { gl.deleteTexture(it.tex) }; names.remove(e.key) }
        return make()?.let { Sign(texture(it.w, it.h, it.px, true), it.w, it.h) }.also { names[key] = it }
    }

    private fun signs() {
        val a = art ?: return
        val taken = ArrayList<FloatArray>()
        val p = common(prog.sign); p.i("uPic", 0); gl.activeTexture(Gl.TEXTURE0)
        fun put(s: Sign, x: Double, y: Double, z: Double, k: Float, up: Float, depth: Boolean, show: Float): Boolean {
            val q = project(x, y, z) ?: return false; val bw = s.w * k / w; val bh = s.h * k / h; val cy = q[1] + bh * up
            if (abs(q[0]) > 1 - bw || abs(cy) > 1 - bh) return false
            if (taken.any { abs(it[0] - q[0]) < it[2] + bw && abs(it[1] - cy) < it[3] + bh }) return false
            taken += floatArrayOf(q[0], cy, bw, bh)
            if (depth) gl.enable(Gl.DEPTH_TEST) else gl.disable(Gl.DEPTH_TEST)
            gl.bindTexture(Gl.TEX2D, s.tex); p.f("uAt", x.toFloat(), y.toFloat(), z.toFloat()); p.f("uBox", bw, bh); p.f("uMove", 0f, bh * up); p.f("uShow", show); square.draw()
            return true
        }
        val u = h / 720f
        for (s in stops) {
            val x = (Merc.x(s.lon) - carX) * metres; val y = -(Merc.y(s.lat) - carY) * metres; val d = hypot(x, y); if (d > 6000) continue
            val g = land(x, y) ?: continue; val q = sign("#${s.kind}") { a.sign(s.kind, look.dark) } ?: continue
            put(q, x, y, g - carZ + 9 + d * 0.03, 0.62f * u, 1f, false, 1f)
        }
        // The car itself is kept clear.
        project(0.0, 0.0, 1.0)?.let { taken += floatArrayOf(it[0], it[1], 0.10f, 0.20f) }
        if (last - pick > 0.5 || pick < 0) { pick = last; choose() }
        for (c in chosen) sign(c.text) { a.name(c.text, c.rank, look.dark) }?.let { put(it, (c.mx - carX) * metres, -(c.my - carY) * metres, c.z - carZ, 0.5f * u, 1f, false, 1f) }
        gl.enable(Gl.DEPTH_TEST)
    }

    private class Named(val text: String, val rank: Int, val mx: Double, val my: Double, val z: Double, val d: Double)
    private var chosen: List<Named> = emptyList(); private var pick = -1.0

    /**
     * Which names to show: of the streets the route meets, and of big roads. The road being driven needs none
     * (Android Auto shows it).
     */
    private fun choose() {
        val r = route; val s = simAlong; val way = ArrayList<DoubleArray>()
        if (r != null && s != null) { var m = s; while (m < s + 700) { val q = r.soft(min(m, r.end)); way += doubleArrayOf((q[0] - carX) * metres, -(q[1] - carY) * metres); m += 14 } }
        val list = ArrayList<Named>(); val q = hypot(cam.fwd[0], cam.fwd[1]).coerceAtLeast(1e-6); val fx = cam.fwd[0] / q; val fy = cam.fwd[1] / q
        for (t in tiles.values) if (t.near) for (l in t.d.labels) {
            val x = l.x * t.scale() + t.offX(); val y = l.y * t.scale() + t.offY(); val d = hypot(x, y)
            if (d > 260.0 + l.rank * 130 + dist * 4 || x * fx + y * fy < 25) continue
            if (way.isNotEmpty()) { var off = 1e9; for (w in way) off = min(off, hypot(w[0] - x, w[1] - y)); if (off < 9 || (off > 75 && l.rank < 4)) continue }
            list += Named(l.text, l.rank, carX + x / metres, carY - y / metres, l.z + 3.0 + d * 0.014, d - l.rank * 40)
        }
        list.sortBy { it.d }
        val said = HashSet<String>(); chosen = list.filter { said.add(it.text) }.take(if (level == 0) 2 else if (lite) 3 else 5)
    }

    // ---------------- tunnels ----------------

    /** How far the change to the tunnel's look has come (0–1). */
    private var deep = 0.0
    /** In a tunnel without a route to tell so. */
    private var below = false
    /** The car is in a tunnel. */
    val low: Boolean get() = under != null || below

    /** The picture is from inside the tunnel now. */
    private val inside get() = deep >= 0.5 && !flat
    private var indoors = false

    /** What is built of the tunnel around the car: where its metres are counted from, its middle ([hx], [hy], metres from there), and how far along each of them is. */
    private var hall: Shape? = null; private var hallX = 0.0; private var hallY = 0.0; private var hx = DoubleArray(0); private var hy = DoubleArray(0); private var hs = DoubleArray(0)
    private var hallFor: Line? = null; private var hallChanges = -1; private var dugAt = 0.0; private var hallEnd = NONE; private var hallHalf = 4.0; private var hallKind = 0

    /** The middle of the built tunnel [s] metres along, in metres from the car, and which way right is there. */
    private fun hallAt(s: Double): DoubleArray {
        val i = hs.binarySearch(s).let { if (it >= 0) it else -it - 2 }.coerceIn(0, hs.size - 2); val vx = hx[i + 1] - hx[i]; val vy = hy[i + 1] - hy[i]; val l = hypot(vx, vy).coerceAtLeast(1e-6); val f = (s - hs[i]) / l
        return doubleArrayOf(hx[i] + vx * f - (carX - hallX) * metres, hy[i] + vy * f + (carY - hallY) * metres, vy / l, -vx / l)
    }

    /** How far along the built tunnel the car is, and how far to the right of its middle. */
    private fun inHall(): DoubleArray? {
        val px = (carX - hallX) * metres; val py = -(carY - hallY) * metres; var best = 1e9; var at: DoubleArray? = null
        for (i in 0 until hx.size - 1) {
            val vx = hx[i + 1] - hx[i]; val vy = hy[i + 1] - hy[i]; val l2 = vx * vx + vy * vy; if (l2 < 1e-9) continue
            val f = (((px - hx[i]) * vx + (py - hy[i]) * vy) / l2).coerceIn(0.0, 1.0); val ox = px - hx[i] - vx * f; val oy = py - hy[i] - vy * f; val d = hypot(ox, oy)
            if (d < best) { best = d; at = doubleArrayOf(hs[i] + (hs[i + 1] - hs[i]) * f, (ox * vy - oy * vx) / sqrt(l2)) }
        }
        return at
    }

    /** Builds the tunnel from a little behind the car to some hundred metres ahead: along the route, or along the road the car is on. Level, as the map doesn't know how it goes up and down in there. */
    private fun dig(now: Double) {
        val r = route.takeIf { simAlong != null }; val at = inHall()
        if (hall != null && r === hallFor && at != null && abs(at[1]) < hallHalf + 2 && at[0] - dugAt in -20.0..60.0 && (hallChanges == changes || now - hallTime < 1)) return
        val road = if (r != null) here.roads(carX, carY, 14.0, true).filter { it.under && it.off(carHead) < 0.6 }.minByOrNull { it.d + it.off(carHead) * 9 } else bore ?: return
        val back = ArrayList<DoubleArray>(); val on = ArrayList<DoubleArray>(); var end = NONE; val s0: Double
        if (r != null) {
            s0 = simAlong!!; val stop = (under?.second ?: r.end).let { if (it == Double.MAX_VALUE) r.end else it }
            fun put(l: ArrayList<DoubleArray>, m: Double) { val q = r.soft(m); l += doubleArrayOf((q[0] - carX) * metres, -(q[1] - carY) * metres) }
            var m = s0; while (m > max(0.0, s0 - 45)) { m -= 5; put(back, max(m, 0.0)) }
            m = s0; while (true) { put(on, m); if (m >= stop) { end = stop; break }; if (m > s0 + REACH) break; m = min(stop, m + 5) }
        } else {
            s0 = if (hallFor == null && at != null) at[0] else 700.0
            fun put(l: ArrayList<DoubleArray>, q: Road) { l += doubleArrayOf((q.x - carX) * metres, -(q.y - carY) * metres) }
            val h0 = atan2(road!!.dx, road.dy).let { if (road.way(carHead) < 0) wrap(it + PI) else it }
            var q: Road = road; var h = h0; var m = 0.0
            while (m < 45) { val g = street.along(q, h, 5.0, metres, true); if (g.left > 0.01 || !g.road.under) break; q = g.road; h = g.head; m += 5; put(back, q) }
            q = road; h = h0; m = 0.0; put(on, q)
            while (m < REACH) { val g = street.along(q, h, 5.0, metres); if (g.left > 0.01) { if (g.open) end = s0 + m + 5 - g.left; break }; if (!g.road.under) { end = s0 + m + 5; break }; q = g.road; h = g.head; m += 5; put(on, q) }
        }
        // No further than it can be seen: a road that winds round and round would cross itself.
        fun wind(l: ArrayList<DoubleArray>, most: Double): Boolean {
            var sum = 0.0
            for (i in 2 until l.size) { sum += wrap(atan2(l[i][0] - l[i - 1][0], l[i][1] - l[i - 1][1]) - atan2(l[i - 1][0] - l[i - 2][0], l[i - 1][1] - l[i - 2][1])); if (abs(sum) > most) { while (l.size > i + 1) l.removeAt(l.size - 1); return true } }
            return false
        }
        if (wind(on, 2.4)) end = NONE
        wind(back, 1.9)
        if (on.size < 2 && back.isEmpty()) return
        val p = ArrayList<DoubleArray>(); p += back.asReversed(); p += on
        // Straight on at both ends, so neither the eye behind the car nor the car on its way out is in the open.
        fun more(a: DoubleArray, b: DoubleArray, m: Double): DoubleArray { val l = hypot(a[0] - b[0], a[1] - b[1]).coerceAtLeast(1e-6); return doubleArrayOf(a[0] + (a[0] - b[0]) / l * m, a[1] + (a[1] - b[1]) / l * m) }
        p.add(0, more(p[0], p[1], max(1.0, 30.0 - back.size * 5))); p += more(p[p.size - 1], p[p.size - 2], if (end == NONE) 1.0 else 16.0)
        val n = p.size; hx = DoubleArray(n) { p[it][0] }; hy = DoubleArray(n) { p[it][1] }; hs = DoubleArray(n); hallX = carX; hallY = carY
        // The metres along are the same as the last time, so the lamps stay where they are.
        val mid = back.size + 1; hs[mid] = s0; for (i in mid + 1 until n) hs[i] = hs[i - 1] + hypot(hx[i] - hx[i - 1], hy[i] - hy[i - 1]); for (i in mid - 1 downTo 0) hs[i] = hs[i + 1] - hypot(hx[i + 1] - hx[i], hy[i + 1] - hy[i])
        hallFor = r; dugAt = s0; hallChanges = changes; hallTime = now; hallEnd = if (end == NONE) NONE else hs[n - 2]
        hallHalf = (road?.half ?: hallHalf).coerceIn(2.6, 9.0); hallKind = if (road == null) hallKind else if (road.one == 0) 1 else if (road.wide) 2 else 0
        // Everything along the tunnel comes again after 8400 metres: counted from there, the numbers are small enough for the graphics chip.
        hallBase = floor(s0 / 8400) * 8400
        val wide = hallHalf + 1.1; val top = roof(); val v = Verts(n * 26 * 7); val ix = Idx(n * 120)
        // Across: the road, then up the one wall, over and down the other.
        val cross = ArrayList<DoubleArray>(); cross += doubleArrayOf(-wide, 0.0); cross += doubleArrayOf(wide, 0.0); cross += doubleArrayOf(wide, 0.0); cross += doubleArrayOf(wide, WALL)
        for (k in 1..15) { val a = PI * k / 16; cross += doubleArrayOf(wide * cos(a), WALL + (top - WALL) * sin(a)) }
        cross += doubleArrayOf(-wide, WALL); cross += doubleArrayOf(-wide, 0.0); val c = cross.size
        for (i in 0 until n) {
            val a = max(0, i - 1); val b = min(n - 1, i + 1); val l = hypot(hx[b] - hx[a], hy[b] - hy[a]).coerceAtLeast(1e-6); val rx = (hy[b] - hy[a]) / l; val ry = -(hx[b] - hx[a]) / l
            for ((k, q) in cross.withIndex()) v.f(hx[i] + rx * q[0]).f(hy[i] + ry * q[0]).f(q[1]).f(q[0]).f(q[1]).f(hs[i] - hallBase).f(if (k < 2) 0f else 1f)
            if (i > 0) for (k in 0 until c - 1) { if (k == 1) continue; val o = i * c + k; val u = o - c; ix.tri(u, u + 1, o); ix.tri(o, u + 1, o + 1) }
        }
        // The open end.
        val e = (n - 1) * c; val f = v.n / 7
        for (k in 0 until c) { val o = (e + k) * 7; for (j in 0..5) v.f(v.a[o + j].let { Float.fromBits(it) }); v.f(2f) }
        for (k in 1 until c - 1) ix.tri(f, f + k, f + k + 1)
        hall?.free(); hall = Shape(gl, v.buffer(), numbers(ix.a, ix.n), 28, listOf(Attr(0, 3, Gl.FLOAT, false, 0), Attr(1, 4, Gl.FLOAT, false, 12)), true)
    }
    private var hallTime = -1e9; private var hallBase = 0.0
    private fun roof() = 5.4 + 0.22 * hallHalf

    /** The picture from inside the tunnel: nothing but the tunnel itself, the way and the car. */
    private fun hall() {
        gl.clearColor(.03f, .03f, .03f, 1f); gl.clear(Gl.COLOR_BIT or Gl.DEPTH_BIT)
        gl.activeTexture(Gl.TEXTURE0 + 1); gl.bindTexture(Gl.TEX2D, noise); gl.activeTexture(Gl.TEXTURE0 + 2); gl.bindTexture(Gl.TEX2D, shadowMap()); gl.activeTexture(Gl.TEXTURE0)
        gl.disable(Gl.CULL)
        hall?.let { b ->
            val p = common(prog.hall); p.f("uTile", ((hallX - carX) * metres).toFloat(), (-(hallY - carY) * metres).toFloat(), 0f)
            p.f("uSize", hallHalf.toFloat(), (hallHalf + 1.1).toFloat(), WALL.toFloat(), roof().toFloat())
            if (hallKind == 0) p.f("uCentre", 0f, 0f, 0f) else if (hallKind == 1 && look.yellow) p.f("uCentre", .78f, .52f, .06f) else p.f("uCentre", .72f, .72f, .72f)
            p.f("uExit", if (hallEnd == NONE) 1e9f else (hallEnd - hallBase).toFloat()); if (look.dark) p.f("uDay", .035f, .045f, .075f) else p.f("uDay", 1.9f, 2.15f, 2.4f)
            val s = simAlong; p.v3("uCol", col(look.accent, if (look.dark) 0.95 else 0.85)); p.f("uBand", if (s != null) 1f else 0f, side.toFloat(), ((s ?: 0.0) - hallBase).toFloat())
            b.draw()
        }
        gl.enable(Gl.BLEND); gl.blendFunc(Gl.SRC_ALPHA, Gl.ONE_MINUS_SRC_ALPHA); gl.depthMask(false); blob(); gl.depthMask(true); gl.disable(Gl.BLEND)
        car()
    }

    private var pipes: Shape? = null; private var pipesFor = -1; private var pipesX = 0.0; private var pipesY = 0.0

    /** The tunnels around the car, as grey roads over the dimmed land. */
    private fun tubes() {
        if (pipesFor != changes) {
            pipesFor = changes; pipes?.free(); pipes = null; pipesX = carX; pipesY = carY
            val v = Verts(4096); val ix = Idx(4096); val n = (1 shl TileBuild.NEAR).toDouble(); val span = metres / n
            for ((k, d) in lands) if (k.z == TileBuild.NEAR) for (t in d.tubes) {
                val ox = (k.x / n - carX) * metres; val oy = -(k.y / n - carY) * metres; val sc = span / d.size; val c = t.x.size; var m = 0.0
                for (j in 0 until c) {
                    val a = max(0, j - 1); val b = min(c - 1, j + 1); val q = hypot(t.x[b] - t.x[a], t.y[b] - t.y[a]).toDouble().coerceAtLeast(1e-6); val nx = -(t.y[b] - t.y[a]) / q; val ny = (t.x[b] - t.x[a]) / q
                    if (j > 0) m += hypot(t.x[j] - t.x[j - 1], t.y[j] - t.y[j - 1])
                    val k0 = t.half / PIPE; val i = v.n / 8
                    for (s in SIDES) v.f(ox + t.x[j] * sc).f(oy + t.y[j] * sc).f(t.z[j].toDouble()).f(nx * s * k0).f(ny * s * k0).f(s).f(m).f(1f)
                    if (j > 0) { ix.tri(i - 2, i - 1, i); ix.tri(i, i - 1, i + 1) }
                }
            }
            if (ix.n > 0) pipes = Shape(gl, v.buffer(), numbers(ix.a, ix.n), 32, listOf(Attr(0, 3, Gl.FLOAT, false, 0), Attr(1, 2, Gl.FLOAT, false, 12), Attr(2, 3, Gl.FLOAT, false, 20)), true)
        }
        val b = pipes ?: return; val p = common(prog.route)
        p.f("uTile", ((pipesX - carX) * metres).toFloat(), (-(pipesY - carY) * metres).toFloat(), (-carZ).toFloat()); p.f("uScale", 1f)
        p.f("uDot", dot); p.f("uHalf", PIPE.toFloat()); p.f("uLift", .0125f); p.v3("uCol", col(0xE4E8EE, 1.0)); if (look.dark) p.f("uBack", .11f, .12f, .14f) else p.f("uBack", .19f, .205f, .23f); p.f("uClear", 1f)
        // All of it as a stretch that is driven already: grey, and without arrows.
        p.f("uAlong", 1e7f); p.f("uGhost", 0f); p.f("uDeep", deep.toFloat()); p.f("uEnd", 5500f)
        // Twice, as one layer lets too much of the land through.
        b.draw(); b.draw()
    }

    private fun tunnel(dt: Double) {
        val s = simAlong; val was = under
        under = if (s == null) null else holes.firstOrNull { s > it.first && s < it.second } ?: was?.takeIf { it.second == Double.MAX_VALUE && holes.isEmpty() && s - ribbonFrom < 100 }
        below = s == null && bore?.short == false
        deep = if (low) min(1.0, deep + dt / 0.8) else max(0.0, deep - dt / 0.8)
    }

    /** The tunnels ahead on the route [first], as far as the land has been read: from and to, in metres along it ([Double.MAX_VALUE]: the end isn't known yet). */
    @Volatile var tunnels: Pair<Line, List<Pair<Double, Double>>>? = null; private set

    /** Where the car is drawn now, on the flat map (0–1). */
    fun place() = doubleArrayOf(carX, carY)

    /** Something is still on its way. */
    val waiting: Boolean get() = asked.values.any { it < 0 } || laying || laid != null || coming != null || made.isNotEmpty() || shots.isNotEmpty() || look.satellite && tiles.values.any { it.photoAt == Double.MAX_VALUE && !it.photo }
    /** The car stands still and nothing new has come: the same picture will do for a while. */
    val still: Boolean get() = simV < 0.3 && hypot(fixVe, fixVn) < 0.03 && abs(wrap(camHead - carHead)) < 0.02 && (deep <= 0.0 || deep >= 1.0)

    fun close() {
        if (closed) return
        closed = true; round++
        workers.shutdownNow(); fetcher.shutdownNow(); net.shutdownNow(); router.shutdownNow()
        // The rest goes with the drawing thread's own context.
        tiles.clear(); names.clear()
    }
}
