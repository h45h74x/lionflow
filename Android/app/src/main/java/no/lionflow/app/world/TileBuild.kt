package no.lionflow.app.world

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** A list of corner numbers that grows. */
class Idx(start: Int = 4096) {
    var a = IntArray(start); private set
    var n = 0; private set
    fun tri(i: Int, j: Int, k: Int) { if (n + 3 > a.size) a = a.copyOf(a.size * 2); a[n] = i; a[n + 1] = j; a[n + 2] = k; n += 3 }
}

class Label(val text: String, val x: Float, val y: Float, val z: Float, val rank: Int)

/** A way under the ground, in the tile's metres. */
class Way(val x: FloatArray, val y: FloatArray)

/**
 * A tunnel for cars inside the tile: its middle with the land over it, half its width, and where it comes out into the
 * open ([mouths]: x, y after each other). [short]: no more than a passage under something.
 */
class Tube(val x: FloatArray, val y: FloatArray, val z: FloatArray, val half: Double, val mouths: DoubleArray, val short: Boolean) {
    fun mouth(px: Double, py: Double): Double { var d = Road.FAR; for (i in mouths.indices step 2) d = min(d, hypot(px - mouths[i], py - mouths[i + 1])); return d }
}

/** The roads of a tile as they lie, to find how high the one under the car is. In squares, so only the nearest are looked at. */
class RoadNet(size: Double) {
    /** For each piece: from and to (x, y), the height at both ends, how much it leans to the left there (per metre), and half the width. */
    private var v = FloatArray(4096 * 9); var n = 0; private set
    /** For each piece, which road it is a part of; for each road, how it is driven ([Road.one]), how far from the middle, and whether it is a small one or one with several lanes the same way. */
    private var part = IntArray(4096); private var roads = 0; private var one = ByteArray(512); private var lane = FloatArray(512); private var small = BooleanArray(512); private var wide = BooleanArray(512)
    private val cell = 40.0; private val side = (size / cell).toInt() + 3
    private val boxes = arrayOfNulls<IntArray>(side * side); private val fill = IntArray(side * side)
    private fun box(a: Double) = (a / cell).toInt().coerceIn(-1, side - 2) + 1

    /** The pieces added from here on are one road. */
    fun road(one: Int, lane: Double, small: Boolean, wide: Boolean) {
        if (roads == this.one.size) { this.one = this.one.copyOf(roads * 2); this.lane = this.lane.copyOf(roads * 2); this.small = this.small.copyOf(roads * 2); this.wide = this.wide.copyOf(roads * 2) }
        this.one[roads] = one.toByte(); this.lane[roads] = lane.toFloat(); this.small[roads] = small; this.wide[roads] = wide; roads++
    }

    fun add(ax: Double, ay: Double, bx: Double, by: Double, za: Double, zb: Double, la: Double, lb: Double, half: Double) {
        if ((n + 1) * 9 > v.size) { v = v.copyOf(v.size * 2); part = part.copyOf(part.size * 2) }
        part[n] = roads - 1
        val o = n * 9; v[o] = ax.toFloat(); v[o + 1] = ay.toFloat(); v[o + 2] = bx.toFloat(); v[o + 3] = by.toFloat(); v[o + 4] = za.toFloat(); v[o + 5] = zb.toFloat(); v[o + 6] = la.toFloat(); v[o + 7] = lb.toFloat(); v[o + 8] = half.toFloat()
        for (j in box(min(-ay, -by) - half)..box(max(-ay, -by) + half)) for (i in box(min(ax, bx) - half)..box(max(ax, bx) + half)) {
            val k = j * side + i; val b = boxes[k] ?: IntArray(8).also { boxes[k] = it }
            if (fill[k] == b.size) boxes[k] = b.copyOf(b.size * 2)
            boxes[k]!![fill[k]++] = n
        }
        n++
    }

    /**
     * The road at a place: how high it is there and how much it leans to the left (seen north from it: [lean] is per metre
     * to the west and to the south … kept as a slope in x and y). Null when there is none. Of several over each other, the
     * one closest to [near].
     */
    fun at(x: Double, y: Double, near: Double?): DoubleArray? {
        val k = box(-y) * side + box(x); val b = boxes[k] ?: return null
        var best: DoubleArray? = null; var cost = Double.MAX_VALUE
        for (q in 0 until fill[k]) {
            val o = b[q] * 9; val vx = (v[o + 2] - v[o]).toDouble(); val vy = (v[o + 3] - v[o + 1]).toDouble(); val l2 = vx * vx + vy * vy; if (l2 < 1e-6) continue
            val f = (((x - v[o]) * vx + (y - v[o + 1]) * vy) / l2).coerceIn(0.0, 1.0); val px = x - v[o] - vx * f; val py = y - v[o + 1] - vy * f; val d = hypot(px, py)
            if (d > v[o + 8] + 0.8) continue
            val l = sqrt(l2); val nx = -vy / l; val ny = vx / l; val lean = v[o + 6] + (v[o + 7] - v[o + 6]) * f; val off = px * nx + py * ny
            val z = v[o + 4] + (v[o + 5] - v[o + 4]) * f + lean * off
            val c = d * 0.12 + (if (near == null) 0.0 else abs(z - near))
            if (c < cost) { cost = c; best = doubleArrayOf(z, lean * nx, lean * ny) }
        }
        return best
    }

    /** The way piece [q] runs [f] (0–1) along it: at its ends as the mean with the piece beside it, so it turns evenly in a bend. */
    private fun way(q: Int, f: Double): DoubleArray {
        fun one(k: Int): DoubleArray { val o = k * 9; val x = (v[o + 2] - v[o]).toDouble(); val y = (v[o + 3] - v[o + 1]).toDouble(); val l = hypot(x, y).coerceAtLeast(1e-6); return doubleArrayOf(x / l, y / l) }
        val a = one(q); val k = if (f < 0.5) q - 1 else q + 1
        if (k !in 0 until n || part[k] != part[q]) return a
        val b = one(k); val w = abs(f - 0.5); if (a[0] * b[0] + a[1] * b[1] < 0.2) return a
        val x = a[0] * (1 - w) + b[0] * w; val y = a[1] * (1 - w) + b[1] * w; val l = hypot(x, y); return doubleArrayOf(x / l, y / l)
    }

    /** Piece [q] seen from a place: x, y on it, the way it runs there, metres to it, and metres past the end of its road. */
    private fun from(q: Int, x: Double, y: Double): DoubleArray? {
        val o = q * 9; val vx = (v[o + 2] - v[o]).toDouble(); val vy = (v[o + 3] - v[o + 1]).toDouble(); val l2 = vx * vx + vy * vy; if (l2 < 1e-6) return null
        val g = ((x - v[o]) * vx + (y - v[o + 1]) * vy) / l2; val f = g.coerceIn(0.0, 1.0); val px = v[o] + vx * f; val py = v[o + 1] + vy * f; val w = way(q, f)
        val past = if (g < 0 && (q == 0 || part[q - 1] != part[q])) -g * sqrt(l2) else if (g > 1 && (q == n - 1 || part[q + 1] != part[q])) (g - 1) * sqrt(l2) else 0.0
        return doubleArrayOf(px, py, w[0], w[1], hypot(x - px, y - py), past)
    }

    /** What is found of a road: its number here, and what [from] says. */
    class Found(val road: Int, val at: DoubleArray, val one: Int, val lane: Double, val small: Boolean, val wide: Boolean)
    private fun found(q: Int, a: DoubleArray) = Found(part[q], a, one[part[q]].toInt(), lane[part[q]].toDouble(), small[part[q]], wide[part[q]])

    /** Every road within [r] metres (at most one square's width), each where it is closest. */
    fun near(x: Double, y: Double, r: Double, out: (Found) -> Unit) {
        val best = HashMap<Int, Pair<Int, DoubleArray>>()
        for (j in box(-y - r)..box(-y + r)) for (i in box(x - r)..box(x + r)) { val k = j * side + i; val b = boxes[k] ?: continue
            for (c in 0 until fill[k]) { val q = b[c]; val a = from(q, x, y) ?: continue; if (a[4] <= r && a[4] < (best[part[q]]?.second?.get(4) ?: 1e9)) best[part[q]] = q to a } }
        for ((q, a) in best.values) out(found(q, a))
    }

    /** The road with this number where it is closest; where it comes by twice (a hairpin), where it runs the way ([hx], [hy]). */
    fun on(road: Int, x: Double, y: Double, hx: Double, hy: Double): Found? {
        var best: Found? = null; var cost = 1e9; val r = 45.0
        for (j in box(-y - r)..box(-y + r)) for (i in box(x - r)..box(x + r)) { val k = j * side + i; val b = boxes[k] ?: continue
            for (c in 0 until fill[k]) { val q = b[c]; if (part[q] != road) continue; val a = from(q, x, y) ?: continue
                val e = a[4] + (if (hx == 0.0 && hy == 0.0) 0.0 else (1 - abs(a[2] * hx + a[3] * hy)) * 14); if (e < cost) { cost = e; best = found(q, a) } } }
        return best
    }
}

/**
 * All there is to draw of one map tile, worked out on a working thread: the land with its colours, roads, houses,
 * trees and street lamps. Metres from the tile's north-west corner: x to the east, y to the north (so y is negative).
 */
class TileData(val z: Int, val x: Int, val y: Int, val size: Double, val cells: Int, val heights: FloatArray) {
    var ground = IntArray(0); var groundN = 0
    /** For a satellite picture that comes later: where the water is, and how dark the shadows on the ground are (255: none). */
    var water: ByteArray? = null; var dim: ByteArray? = null
    /** The satellite picture [p] with this tile's water and shadows, ready for the graphics chip. */
    fun lay(p: IntArray): java.nio.ByteBuffer? {
        val a = water ?: return null; if (p.size != a.size) return null
        val k = dim
        for (i in p.indices) {
            var c = p[i]
            if (k != null) { val s = k[i].toInt() and 255; if (s < 255) c = ((c and 255) * s / 255) or (((c ushr 8) and 255) * s / 255 shl 8) or (((c ushr 16) and 255) * s / 255 shl 16) }
            p[i] = (c and 0xffffff) or ((a[i].toInt() and 255) shl 24)
        }
        return numbers(p)
    }
    var roads = Verts(1 shl 14); private set
    var roadIdx = Idx(); private set
    var roadSplit = 0
    var solid = Verts(1 shl 14); private set
    var solidIdx = Idx(); private set
    /** Trees lie square by square ([PLOTS] × [PLOTS] over the tile), so only those that can be seen are drawn; where each square starts is in the lists beside them. */
    val conifers = Verts(1024); val leafy = Verts(1024); val coniferAt = IntArray(PLOTS * PLOTS + 1); val leafyAt = IntArray(PLOTS * PLOTS + 1)
    val lamps = Verts(256)
    /** Ready for the graphics chip: made here, on the working thread, so sending it takes as little as possible. */
    class Ready(val ground: java.nio.ByteBuffer, val groundN: Int, val land: java.nio.ByteBuffer, val landIdx: java.nio.ByteBuffer, val body: Int, val roads: java.nio.ByteBuffer?, val roadIdx: java.nio.ByteBuffer?, val solid: java.nio.ByteBuffer?, val solidIdx: java.nio.ByteBuffer?)
    var ready: Ready? = null

    fun pack(near: Boolean) {
        val (v, ix, body) = mesh(near)
        ready = Ready(numbers(ground), groundN, v.buffer(), numbers(ix.a, ix.n), body,
            if (roadIdx.n > 0) roads.buffer() else null, if (roadIdx.n > 0) numbers(roadIdx.a, roadIdx.n) else null, if (solidIdx.n > 0) solid.buffer() else null, if (solidIdx.n > 0) numbers(solidIdx.a, solidIdx.n) else null)
        ground = IntArray(0); roads = Verts(1); roadIdx = Idx(1); solid = Verts(1); solidIdx = Idx(1)
    }

    /**
     * The land: squares block by block (a far tile leaves out the blocks where near ones lie), and a skirt around it that
     * hides the cracks between tiles. Corners: place, direction (16 bytes). The last number: how much of it isn't skirt.
     */
    private fun mesh(near: Boolean): Triple<Verts, Idx, Int> {
        val c = cells; val row = c + 1; val s = size / c
        val v = Verts((row * row + 8 * row) * 4); val ix = Idx((c * c + 4 * c) * 6)
        fun hAt(i: Int, j: Int) = heights[j.coerceIn(0, c) * row + i.coerceIn(0, c)]
        fun put(i: Int, j: Int, down: Double) {
            val dx = (hAt(i + 1, j) - hAt(i - 1, j)) / ((min(c, i + 1) - max(0, i - 1)) * s); val dy = (hAt(i, j - 1) - hAt(i, j + 1)) / ((min(c, j + 1) - max(0, j - 1)) * s)
            val q = sqrt(dx * dx + dy * dy + 1); v.f(i * s).f(-j * s).f(hAt(i, j) - down).i(Verts.dir(-dx / q, -dy / q, 1 / q, 0))
        }
        for (j in 0..c) for (i in 0..c) put(i, j, 0.0)
        val blocks = if (near) 1 else 8; val b = c / blocks
        for (bj in 0 until blocks) for (bi in 0 until blocks) for (j in bj * b until (bj + 1) * b) for (i in bi * b until (bi + 1) * b) { val p = j * row + i; ix.tri(p, p + row, p + 1); ix.tri(p + 1, p + row, p + row + 1) }
        val body = ix.n; val deep = if (near) 40.0 else 250.0
        for (side in 0..3) {
            val first = row * row + side * row
            for (q in 0..c) when (side) { 0 -> put(q, 0, deep); 1 -> put(c, q, deep); 2 -> put(c - q, c, deep); else -> put(0, c - q, deep) }
            for (q in 0 until c) {
                fun e(k: Int) = when (side) { 0 -> k; 1 -> k * row + c; 2 -> c * row + c - k; else -> (c - k) * row }
                ix.tri(e(q), e(q + 1), first + q); ix.tri(e(q + 1), first + q + 1, first + q)
            }
        }
        return Triple(v, ix, body)
    }
    companion object { const val PLOTS = 6 }
    var labels: List<Label> = emptyList()
    val net = RoadNet(size); val tunnels = ArrayList<Way>()
    /** The tunnels as one drives in them; road number so and so in [below] is the tube with that number. Null when there are none. */
    val tubes = ArrayList<Tube>(); var below: RoadNet? = null

    /** The height of the ground as it is drawn: on the very triangles of the mesh. */
    fun land(px: Double, py: Double): Double {
        val s = cells / size
        val u = (px * s).coerceIn(0.0, cells - 1e-6); val v = (-py * s).coerceIn(0.0, cells - 1e-6)
        val i = u.toInt(); val j = v.toInt(); val fx = u - i; val fy = v - j; val w = cells + 1
        val a = heights[j * w + i]; val b = heights[j * w + i + 1]; val c = heights[(j + 1) * w + i]; val d = heights[(j + 1) * w + i + 1]
        // Cut from the north-east to the south-west corner, as the triangles are.
        return if (fx + fy <= 1) a + (b - a) * fx + (c - a) * fy else d + (c - d) * (1 - fx) + (b - d) * (1 - fy)
    }

}

/** Turns the map data of a tile into shapes. */
/**
 * [dots]: how many dots the ground's picture has each way. [bake]: which way the shadows fall (east, north: metres for each
 * metre of height), to paint them on the ground for phones that can't work them out in every picture. [plain]: houses as
 * grey blocks, without colours, windows and pitched roofs.
 */
class TileBuild(private val src: Source, private val dem: Dem, private val satellite: Boolean, private val dots: Int = 1024, private val bake: DoubleArray? = null, private val plain: Boolean = false) {
    private class Kind(val wide: Double, val rank: Int, val style: Int, val marks: Int, val lanes: Int, /** 1: only driven the way it is drawn, −1: only the other way. */ val one: Int = 0) {
        /** From the middle to where one drives: the lane at the side, on roads wide enough for two. */
        val lane get() = if (marks == 2 || marks == 3) (wide / 2 - 0.5) / 2 else if (one != 0 || wide < 4.5) 0.0 else wide / 4
        fun driven(o: Int) = Kind(wide, rank, style, marks, lanes, o)
    }

    companion object {
        const val NEAR = 14; const val FAR = 11
        const val NEAR_CELLS = 64; const val FAR_CELLS = 96
        /** What a wall or roof is made of (the fourth number of its direction). */
        const val WALL = 0; const val ROOF = 1; const val STONE = 2; const val DARK = 3; const val LIT = 4; const val PLAIN = 5
        private val WANT_NEAR = setOf("transportation", "transportation_name", "building", "landcover", "landuse", "park", "water", "waterway", "aeroway", "place")
        private val WANT_FAR = setOf("transportation", "landcover", "landuse", "park", "water", "waterway", "aeroway")

        private fun c(hex: Int) = Raster.rgb(hex)
        private val LAND = c(0x71824D); private val WOOD = c(0x3E5932); private val GRASS = c(0x66823F); private val FARM = c(0xAFA366)
        private val ROCK = c(0x98948C); private val SAND = c(0xDCCB9A); private val ICE = c(0xEEF4F8); private val WET = c(0x78946A)
        private val LIVE = c(0x687C46); private val WORK = c(0xA9A79E); private val PAVED = c(0xB9B5AB); private val WATER = c(0x2F6C88); private val TOWN = c(0xA09B90)
        private val PARK = c(0x67904A); private val PITCH = c(0x5E9E57); private val RUNWAY = c(0x7C7E82)
        private val WALLS = intArrayOf(c(0xE9E4D8), c(0xDCD3C0), c(0xF1EDE6), c(0xC9B79C), c(0xB9A58C), c(0xD8C8B4), c(0xCFCAC2), c(0xE3D6BF))
        /** Wooden houses: white most of all, then red, ochre, grey and blue. */
        private val WOODEN = intArrayOf(c(0xF2EFE8), c(0xF2EFE8), c(0xEDE8DC), c(0x9C3B30), c(0x8E3A2E), c(0xD9B45F), c(0xC9A24E), c(0x8A9299), c(0x6E8296), c(0x5E6B5A), c(0x4A4B4D))
        private val ROOFS = intArrayOf(c(0x55565A), c(0x4A4C50), c(0x6A5148), c(0x8D4F3C), c(0x626468))
        private val FLAT = intArrayOf(c(0x9A9994), c(0x8B8C8C), c(0xA8A49B), c(0x7F8287))
        private val TILED = intArrayOf(c(0xB0694A), c(0xA85F42), c(0xB97A58))

        private fun hash(a: Long, b: Long): Int { var h = a * 0x9E3779B1L xor (b * 0x85EBCA77L); h = h xor (h ushr 15); h *= 0x2545F491L; return ((h xor (h ushr 13)) and 0x7fffffff).toInt() }
        private fun shade(c: Int, k: Double): Int { fun s(x: Int): Int { return (((c ushr x) and 255) * k).toInt().coerceIn(0, 255) shl x }; return s(0) or s(8) or s(16) }
    }

    private fun kind(l: Mvt.Layer, f: Mvt.Feature): Kind? {
        val oneway = (l.num(f, "oneway") ?: 0.0) != 0.0; val ramp = (l.num(f, "ramp") ?: 0.0) != 0.0
        val loose = l.text(f, "surface") == "unpaved"
        return when (l.text(f, "class")) {
            "motorway" -> if (ramp) Kind(5.4, 8, 0, 4, 1) else if (oneway) Kind(10.6, 10, 0, 3, 2) else Kind(11.0, 10, 0, 2, 2)
            "trunk" -> if (ramp) Kind(5.4, 7, 0, 4, 1) else if (oneway) Kind(9.0, 9, 0, 3, 2) else Kind(10.0, 9, 0, 2, 2)
            "primary" -> if (ramp) Kind(5.0, 6, 0, 4, 1) else if (oneway) Kind(6.8, 8, 0, 3, 2) else Kind(8.6, 8, 0, 2, 2)
            "secondary" -> if (oneway) Kind(6.4, 7, 0, 3, 2) else Kind(7.8, 7, 0, 2, 2)
            "tertiary" -> Kind(if (oneway) 5.4 else 7.0, 6, if (loose) 1 else 0, if (oneway || loose) 0 else 2, 2)
            "minor" -> Kind(if (oneway) 4.6 else 5.8, 5, if (loose) 1 else 0, 0, 1)
            "busway", "bus_guideway" -> Kind(5.0, 4, 0, 0, 1)
            "raceway" -> Kind(10.0, 5, 0, 0, 1)
            "service" -> Kind(if (l.text(f, "service") in setOf("driveway", "parking_aisle")) 3.0 else 3.8, 3, if (loose) 1 else 0, 0, 1)
            "track" -> Kind(2.8, 2, 1, 0, 1)
            "path", "pier" -> if (l.text(f, "subclass") in setOf("steps", "corridor", "platform")) null else Kind(if (l.text(f, "subclass") in setOf("cycleway", "pedestrian")) 2.8 else 1.6, 1, 2, 0, 1)
            "rail", "transit" -> Kind(3.0, 4, 3, 0, 1)
            else -> null
        }
    }

    /** Null when the map data couldn't be had (it is tried again then). */
    fun near(tx: Int, ty: Int): TileData? {
        val raw = src.map(NEAR, tx, ty) ?: return null
        val t = land(NEAR, tx, ty, NEAR_CELLS, 13, 2.0)
        val m = if (raw.isEmpty()) null else Mvt.read(raw, WANT_NEAR)
        val lat = Merc.lat((ty + 0.5) / (1 shl NEAR))

        val wood = Mask(256); val block = Mask(512); val home = Mask(256); val green = Mask(256); val house = Mask(512)
        paintLand(t, m, dots, wood, home, green)
        if (m == null) { t.pack(true); return t }
        val tr = m.layers["transportation"]
        if (tr != null) roads(t, tr, block, home, house, m)
        m.layers["building"]?.let { houses(t, it, block, house, lat) }
        for (o in mouths) portal(t, o, block)
        mouths.clear()
        m.layers["water"]?.let { w -> for (f in w.features) if (f.type == Mvt.AREA) block.area(f.parts, block.n.toDouble() / w.extent, 1) }
        if (tr != null) lamps(t, tr, home, house)
        shadeByHouses(t, house, green)
        trees(t, wood, home, block, lat)
        t.labels = names(t, m)
        t.pack(true)
        return t
    }

    fun far(tx: Int, ty: Int): TileData? {
        val raw = src.map(FAR, tx, ty) ?: return null
        val t = land(FAR, tx, ty, FAR_CELLS, 11, 1.0)
        val m = if (raw.isEmpty()) null else Mvt.read(raw, WANT_FAR)
        paintLand(t, m, dots, null, null, null)
        m?.layers?.get("transportation")?.let { l ->
            run {
                val r = Raster(t.groundN); t.ground.copyInto(r.px)
                for (want in listOf("tertiary", "secondary", "primary", "trunk", "motorway")) for (f in l.features) {
                    if (f.type != Mvt.LINE || l.text(f, "class") != want || l.text(f, "brunnel") == "tunnel") continue
                    val big = want == "motorway" || want == "trunk"
                    for (p in f.parts) r.line(p, t.groundN.toDouble() / l.extent, if (big) 2.4 else 1.6, c(if (big) 0xCFCBC0 else 0xBDBAB0), 0.8f)
                }
                t.ground = r.px
            }
        }
        t.pack(false)
        return t
    }

    // ---------------- the land ----------------

    private fun land(z: Int, tx: Int, ty: Int, cells: Int, demZ: Int, soft: Double): TileData {
        val n = (1 shl z).toDouble()
        val read = dem.Reader(demZ)
        val h = FloatArray((cells + 1) * (cells + 1))
        for (j in 0..cells) for (i in 0..cells) h[j * (cells + 1) + i] = read.at((tx + i.toDouble() / cells) / n, (ty + j.toDouble() / cells) / n, soft)
        if (!read.any) h.fill(0f)
        return TileData(z, tx, ty, Merc.span((ty + 0.5) / n) / n, cells, h)
    }

    private fun paintLand(t: TileData, m: Mvt?, n: Int, wood: Mask?, home: Mask?, green: Mask?) {
        val r = Raster(n)
        // Nothing on the map at all: that is the open sea.
        r.clear(if (m == null) WATER or (255 shl 24) else LAND)
        if (m != null) {
            fun each(name: String, block: (Mvt.Layer, Mvt.Feature, Double) -> Unit) { m.layers[name]?.let { l -> val k = n.toDouble() / l.extent; for (f in l.features) if (f.type == Mvt.AREA) block(l, f, k) } }
            each("landuse") { l, f, k ->
                val (col, a) = when (l.text(f, "class")) {
                    "residential", "suburb", "quarter", "neighbourhood" -> LIVE to 0.9f
                    "commercial", "retail", "industrial", "railway", "garages", "military" -> WORK to 0.9f
                    "hospital", "school", "university", "kindergarten", "college", "library" -> c(0xB4AF98) to 0.8f
                    "stadium", "pitch", "track", "playground", "zoo", "theme_park" -> PITCH to 0.9f
                    "cemetery" -> GRASS to 0.8f
                    "quarry" -> ROCK to 0.9f
                    else -> return@each
                }
                r.paint(f.parts, k, col, a)
                if (col == LIVE || col == WORK) home?.area(f.parts, 256.0 / l.extent, 1) else green?.area(f.parts, 256.0 / l.extent, 1)
            }
            each("landcover") { l, f, k ->
                val cl = l.text(f, "class"); val sub = l.text(f, "subclass")
                // Every field and wood a little different from the next.
                val v = 0.93 + (hash(f.parts[0][0].toLong(), f.parts[0][1].toLong()) % 100) / 100.0 * 0.16
                val col = when (cl) {
                    "wood", "forest" -> shade(WOOD, v)
                    "farmland" -> if (hash(f.parts[0][1].toLong(), 7) % 3 == 0) shade(GRASS, v * 1.05) else shade(FARM, v)
                    "grass" -> if (sub in setOf("park", "garden", "village_green", "recreation_ground", "golf_course")) shade(PARK, v) else shade(GRASS, v)
                    "wetland" -> shade(WET, v)
                    "rock", "bare_rock", "scree" -> ROCK
                    "sand", "beach" -> SAND
                    "ice", "glacier" -> ICE
                    else -> return@each
                }
                r.paint(f.parts, k, col); green?.area(f.parts, 256.0 / l.extent, 1)
                if (cl == "wood" || cl == "forest") wood?.area(f.parts, 256.0 / l.extent, 1)
                else if (sub == "park" || sub == "garden" || sub == "scrub" || sub == "golf_course") wood?.area(f.parts, 256.0 / l.extent, 2)
            }
            each("transportation") { l, f, k -> if (l.text(f, "class") in setOf("path", "minor", "service")) r.paint(f.parts, k, PAVED, 0.9f) else if (l.text(f, "class") == "pier") r.paint(f.parts, k, c(0x9C968A), 1f, 0) }
            each("aeroway") { l, f, k -> if (l.text(f, "class") in setOf("runway", "taxiway", "apron", "helipad")) r.paint(f.parts, k, RUNWAY) }
            m.layers["waterway"]?.let { l -> for (f in l.features) if (f.type == Mvt.LINE && l.text(f, "brunnel") != "tunnel") {
                val w = when (l.text(f, "class")) { "river" -> 9.0; "canal" -> 7.0; "stream" -> 2.2; else -> 1.2 }
                // Under the smallest size that shows, thinner is drawn fainter.
                val d = w / t.size * n; for (p in f.parts) r.line(p, n.toDouble() / l.extent, max(1.2, d), WATER, min(1.0, d / 1.2).toFloat())
            } }
            each("water") { _, f, k -> r.paint(f.parts, k, WATER, 1f, 255) }
            // Piers and quays lie over the water.
            each("transportation") { l, f, k -> if (l.text(f, "class") == "pier") r.paint(f.parts, k, c(0x9C968A), 1f, 0) }
        }
        t.ground = r.px; t.groundN = n
        if (satellite) { t.water = ByteArray(r.px.size) { (r.px[it] ushr 24).toByte() }; if (bake != null) t.dim = ByteArray(r.px.size) { -1 } }
    }

    /** The ground is a little darker close to houses, as it is where less of the sky is seen. */
    private fun shadeByHouses(t: TileData, house: Mask, green: Mask) {
        if (house.b.all { it == 0.toByte() }) return
        val a = house.around(256, 1); val m = 64; val wide = house.around(m, max(1, (30.0 / t.size * m).toInt()))
        val n = t.groundN; val k1 = 1f / n
        for (y in 0 until n) for (x in 0 until n) {
            val i = y * n + x; val u = (x + 0.5f) * k1; val v = (y + 0.5f) * k1
            var p = t.ground[i]
            // Where houses stand close the ground between them is paved, unless the map says it is something green.
            val town = ((wide.between(m, u, v) - 0.20f) / 0.20f).coerceIn(0f, 1f)
            if (town > 0f && (p ushr 24) < 100 && green.b[y * green.n / n * green.n + x * green.n / n] == 0.toByte()) {
                fun mix(s: Int): Int { val x = (p ushr s) and 255; val y = (TOWN ushr s) and 255; return (x + (y - x) * town * 0.9f).toInt() shl s }
                p = mix(0) or mix(8) or mix(16) or (p and (255 shl 24))
            }
            val k = 1f - 0.40f * min(1f, a.between(256, u, v) * 1.5f)
            if (k > 0.995f) { t.ground[i] = p; continue }
            t.ground[i] = ((p and 255) * k).toInt() or ((((p ushr 8) and 255) * k).toInt() shl 8) or ((((p ushr 16) and 255) * k).toInt() shl 16) or (p and (255 shl 24))
        }
    }

    // ---------------- roads ----------------

    /** [cutA], [cutB]: the tile ends there, not the road. [meets]: where other roads join. */
    private class Line(val x: DoubleArray, val y: DoubleArray, val k: Kind, val bridge: Boolean, val meets: BooleanArray, val cutA: Boolean, val cutB: Boolean)
    private class Raw(val p: IntArray, val k: Kind, val bridge: Boolean)

    /** The parts of a line that are inside the tile, cut off exactly at its edge, so the next tile's road goes on where this one stops. */
    private fun inside(r: Raw, e: Int, s: Double, joins: (Int, Int) -> Boolean, out: (Line) -> Unit) {
        val x = ArrayList<Double>(); val y = ArrayList<Double>(); val m = ArrayList<Boolean>(); var cut = false
        fun flush(end: Boolean) { if (x.size > 1) out(Line(x.toDoubleArray(), y.toDoubleArray(), r.k, r.bridge, m.toBooleanArray(), cut, end)); x.clear(); y.clear(); m.clear() }
        fun put(px: Double, py: Double, j: Boolean) { x += px * s; y += -py * s; m += j }
        val p = r.p
        for (i in 0 until p.size / 2 - 1) {
            val ax = p[2 * i].toDouble(); val ay = p[2 * i + 1].toDouble(); val dx = p[2 * i + 2] - ax; val dy = p[2 * i + 3] - ay
            var t0 = 0.0; var t1 = 1.0; var ok = true
            for ((d, q) in listOf(-dx to ax, dx to e - ax, -dy to ay, dy to e - ay)) {
                if (d == 0.0) { if (q < 0) ok = false } else { val t = q / d; if (d < 0) { if (t > t0) t0 = t } else if (t < t1) t1 = t }
            }
            if (!ok || t0 >= t1) { flush(true); continue }
            if (x.isEmpty()) { cut = t0 > 0 || ax < 0 || ay < 0 || ax > e || ay > e; put(ax + dx * t0, ay + dy * t0, t0 == 0.0 && joins(p[2 * i], p[2 * i + 1])) }
            put(ax + dx * t1, ay + dy * t1, t1 == 1.0 && joins(p[2 * i + 2], p[2 * i + 3]))
            if (t1 < 1.0) flush(true)
        }
        flush(false)
    }

    private fun roads(t: TileData, l: Mvt.Layer, block: Mask, home: Mask, house: Mask, m: Mvt) {
        val s = t.size / l.extent
        val lines = ArrayList<Raw>(); val under = ArrayList<Raw>()
        val meet = HashMap<Long, Int>(); val dark = HashMap<Long, Int>()
        fun key(x: Int, y: Int) = (x.toLong() shl 32) xor (y.toLong() and 0xffffffffL)
        for (f in l.features) {
            if (f.type != Mvt.LINE) continue
            val k = kind(l, f)?.driven((l.num(f, "oneway") ?: 0.0).let { if (it > 0) 1 else if (it < 0) -1 else 0 }) ?: continue
            val br = l.text(f, "brunnel")
            for (p in f.parts) {
                val n = p.size / 2; if (n < 2) continue
                val line = Raw(p, k, br == "bridge")
                if (br == "tunnel") {
                    if (k.rank < 3 || k.style == 3) continue
                    under += line
                    for (i in listOf(0, n - 1)) dark.merge(key(p[2 * i], p[2 * i + 1]), 1, Int::plus)
                } else {
                    lines += line
                    block.line(p, block.n.toDouble() / l.extent, (k.wide + (if (k.rank >= 3) 9.0 else 4.0)) / t.size * block.n, 1)
                    if (k.rank >= 3 && k.style != 3) for (i in 0 until n) meet.merge(key(p[2 * i], p[2 * i + 1]), if (i == 0 || i == n - 1) 1 else 2, Int::plus)
                }
            }
        }
        lines.sortWith(compareBy({ it.bridge }, { it.k.rank }))
        t.roadSplit = -1
        val edge = l.extent
        for (line in lines) {
            if (line.bridge && t.roadSplit < 0) t.roadSplit = t.roadIdx.n
            inside(line, edge, s, { x, y -> (meet[key(x, y)] ?: 0) >= 3 }) { road(t, it) }
        }
        if (t.roadSplit < 0) t.roadSplit = t.roadIdx.n
        for (u in under) {
            val p = u.p; val n = p.size / 2; val ux = DoubleArray(n) { p[2 * it] * s }; val uy = DoubleArray(n) { -p[2 * it + 1] * s }
            t.tunnels += Way(FloatArray(n) { ux[it].toFloat() }, FloatArray(n) { uy[it].toFloat() })
            inside(u, edge, s, { _, _ -> false }) { l -> tube(t, l, (dark[key(p[0], p[1])] ?: 0) == 1, (dark[key(p[2 * n - 2], p[2 * n - 1])] ?: 0) == 1) }
            for (i in listOf(0, n - 1)) {
                if (p[2 * i] !in 0 until edge || p[2 * i + 1] !in 0 until edge || (dark[key(p[2 * i], p[2 * i + 1])] ?: 0) > 1) continue
                val o = if (i == 0) 1 else n - 2
                val dx = ux[i] - ux[o]; val dy = uy[i] - uy[o]; val q = hypot(dx, dy)
                if (q > 0.1) mouths += Mouth(ux[i], uy[i], dx / q, dy / q, u.k.wide / 2 + 0.9)
            }
        }
    }

    /** [openA], [openB]: the way comes out into the open where it starts and ends. */
    private fun tube(t: TileData, l: Line, openA: Boolean, openB: Boolean) {
        val xs = ArrayList<Double>(); val ys = ArrayList<Double>(); var len = 0.0
        for (i in l.x.indices) {
            if (i > 0) {
                val dx = l.x[i] - l.x[i - 1]; val dy = l.y[i] - l.y[i - 1]; val d = hypot(dx, dy); if (d < 0.05) continue
                val parts = (d / 10).toInt() + 1; for (j in 1 until parts) { xs += l.x[i - 1] + dx * j / parts; ys += l.y[i - 1] + dy * j / parts }; len += d
            }
            xs += l.x[i]; ys += l.y[i]
        }
        val n = xs.size; if (n < 2) return
        for (pass in 0..1) { var px = xs[0]; var py = ys[0]; for (i in 1 until n - 1) { val ox = xs[i]; val oy = ys[i]; xs[i] = (px + 2 * ox + xs[i + 1]) / 4; ys[i] = (py + 2 * oy + ys[i + 1]) / 4; px = ox; py = oy } }
        val mouths = ArrayList<Double>()
        if (openA && !l.cutA) { mouths += xs[0]; mouths += ys[0] }
        if (openB && !l.cutB) { mouths += xs[n - 1]; mouths += ys[n - 1] }
        val z = FloatArray(n) { t.land(xs[it], ys[it]).toFloat() }
        t.tubes += Tube(FloatArray(n) { xs[it].toFloat() }, FloatArray(n) { ys[it].toFloat() }, z, l.k.wide / 2, mouths.toDoubleArray(), len <= 25 && !l.cutA && !l.cutB)
        val net = t.below ?: RoadNet(t.size).also { t.below = it }
        net.road(l.k.one, l.k.lane, l.k.rank == 3, l.k.one != 0 && l.k.marks == 3)
        for (i in 0 until n - 1) net.add(xs[i], ys[i], xs[i + 1], ys[i + 1], z[i].toDouble(), z[i + 1].toDouble(), 0.0, 0.0, l.k.wide / 2)
    }

    private fun corner(t: TileData, x: Double, y: Double, z: Double, ox: Double, oy: Double, side: Double, along: Double, half: Double, mark: Double, k: Kind, bridge: Boolean): Int {
        val i = t.roads.n / 10
        t.roads.f(x).f(y).f(z).f(ox).f(oy).f(side).f(along).f(half).f(mark).i(Verts.pack(k.style, k.marks, k.lanes, if (bridge) 255 else 0))
        return i
    }

    private fun road(t: TileData, l: Line) {
        val n0 = l.x.size; val meets = l.meets
        // Points close enough for the road to follow the land, closer still where roads meet (the lines stop there).
        val xs = ArrayList<Double>(); val ys = ArrayList<Double>(); val along = ArrayList<Double>(); val real = ArrayList<Boolean>()
        var d = 0.0; val meetAt = ArrayList<Double>()
        for (i in 0 until n0) {
            if (i > 0) {
                val dx = l.x[i] - l.x[i - 1]; val dy = l.y[i] - l.y[i - 1]; val len = hypot(dx, dy)
                if (len < 0.05) continue
                val fine = meets[i] || meets[i - 1]
                val parts = max(1, (len / (if (l.k.rank >= 3) (if (fine && l.k.marks > 0) 4.0 else 9.0) else 14.0)).toInt() + if (len > 9) 1 else 0)
                for (j in 1 until parts) { val f = j.toDouble() / parts; xs += l.x[i - 1] + dx * f; ys += l.y[i - 1] + dy * f; along += d + len * f; real += false }
                d += len
            }
            xs += l.x[i]; ys += l.y[i]; along += d; real += true
            if (meets[i]) meetAt += d
        }
        if (xs.size < 2) return
        val half = l.k.wide / 2
        // Where the tile cuts the road off, it goes on a little into the next tile, so no gap shows between them.
        val more = half + 1.5
        if (l.cutB) { val i = xs.size - 1; val q = hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1]); if (q > 0.05) { xs += xs[i] + (xs[i] - xs[i - 1]) / q * more; ys += ys[i] + (ys[i] - ys[i - 1]) / q * more; along += d + more; real += false } }
        if (l.cutA) { val q = hypot(xs[1] - xs[0], ys[1] - ys[0]); if (q > 0.05) { xs.add(0, xs[0] - (xs[1] - xs[0]) / q * more); ys.add(0, ys[0] - (ys[1] - ys[0]) / q * more); along.add(0, -more); real.add(0, false) } }
        val n = xs.size
        // Bends in a curve, not corner by corner. Where roads meet and at the ends it stays put.
        if (l.k.rank >= 3) for (pass in 0..1) {
            var px = xs[0]; var py = ys[0]
            for (i in 1 until n - 1) {
                val ox = xs[i]; val oy = ys[i]; val ax = ox - px; val ay = oy - py; val bx = xs[i + 1] - ox; val by = ys[i + 1] - oy
                val still = meetAt.any { abs(it - along[i]) < 3 } || (l.cutA && along[i] < 0.5) || (l.cutB && along[i] > d - 0.5) || ax * bx + ay * by < 0.35 * hypot(ax, ay) * hypot(bx, by)
                if (!still) { xs[i] = (px + 2 * ox + xs[i + 1]) / 4; ys[i] = (py + 2 * oy + ys[i + 1]) / 4 }
                px = ox; py = oy
            }
        }
        val z = DoubleArray(n) { t.land(xs[it], ys[it]) }
        if (l.bridge) {
            // Straight from bank to bank. Where the tile cuts the bridge off, the other bank isn't known: it stays level.
            var a = z[0] + 0.4; var b = z[n - 1] + 0.4
            if (l.cutA && !l.cutB) a = max(b, a) else if (l.cutB && !l.cutA) b = max(a, b)
            for (i in 0 until n) z[i] = max(z[i] + 0.3, a + (b - a) * (along[i] / d).coerceIn(0.0, 1.0))
            deck(t, xs, ys, z, half + 0.9)
        }
        // Across the road: half way between lying level and leaning with the land, and never under it.
        val ux = DoubleArray(n); val uy = DoubleArray(n); val zl = DoubleArray(n); val zr = DoubleArray(n)
        for (i in 0 until n) {
            val a = max(0, i - 1); val b = min(n - 1, i + 1); val q = hypot(xs[b] - xs[a], ys[b] - ys[a]).coerceAtLeast(1e-6); ux[i] = -(ys[b] - ys[a]) / q; uy[i] = (xs[b] - xs[a]) / q
            if (l.bridge) { zl[i] = z[i]; zr[i] = z[i]; continue }
            val e = half + 1.6; val a1 = t.land(xs[i] + ux[i] * e, ys[i] + uy[i] * e); val b1 = t.land(xs[i] - ux[i] * e, ys[i] - uy[i] * e); val top = max(z[i], max(a1, b1))
            zl[i] = (a1 + top) / 2; zr[i] = (b1 + top) / 2
        }
        if (!l.bridge && n > 4) for (pass in 0..2) for (e in listOf(zl, zr)) { var p = e[0]; for (i in 1 until n - 1) { val o = e[i]; if (abs(along[i]) > 0.5 && abs(along[i] - d) > 0.5) e[i] = max(o - 0.12, (p + 2 * o + e[i + 1]) / 4); p = o } }
        // The bit that goes on into the next tile keeps the slope it had.
        if (!l.bridge && n > 3) for (e in listOf(zl, zr)) { if (l.cutA) { val q = along[2] - along[1]; e[0] = e[1] - (if (q > 0.5) (e[2] - e[1]) / q else 0.0) * more }; if (l.cutB) { val q = along[n - 2] - along[n - 3]; e[n - 1] = e[n - 2] + (if (q > 0.5) (e[n - 2] - e[n - 3]) / q else 0.0) * more } }
        for (i in 0 until n) z[i] = (zl[i] + zr[i]) / 2
        if (l.k.rank >= 3 && l.k.style != 3) t.net.road(l.k.one, l.k.lane, l.k.rank == 3, l.k.one != 0 && l.k.marks == 3)
        if (l.k.rank >= 3 && l.k.style != 3) for (i in 0 until n - 1) t.net.add(xs[i], ys[i], xs[i + 1], ys[i + 1], z[i], z[i + 1], (zl[i] - zr[i]) / (2 * half), (zl[i + 1] - zr[i + 1]) / (2 * half), half)
        // Posts along the bigger roads, and a rail where the ground falls away beside them.
        if (l.k.rank >= 7 && !l.bridge) {
            var since = 0.0; val steel = c(0xB9BDC0)
            for (i in 0 until n - 1) for (side in listOf(1.0, -1.0)) {
                fun at(j: Int, off: Double, up: Double) = pt(xs[j] + ux[j] * off * side, ys[j] + uy[j] * off * side, (if (side > 0) zl[j] else zr[j]) + up)
                val zi = if (side > 0) zl[i] else zr[i]
                val drop = zi - t.land(xs[i] + ux[i] * (half + 9) * side, ys[i] + uy[i] * (half + 9) * side) > 1.7
                val near = meetAt.any { abs(it - along[i]) < 16 || abs(it - along[i + 1]) < 16 }
                if (drop && !near) {
                    val a = if (side > 0) i + 1 else i; val b = if (side > 0) i else i + 1; val o = half + 1.0
                    quad(t, arrayOf(at(b, o, 0.42), at(a, o, 0.42), at(a, o, 0.78), at(b, o, 0.78)), STONE, steel, 0); quad(t, arrayOf(at(a, o + 0.06, 0.42), at(b, o + 0.06, 0.42), at(b, o + 0.06, 0.78), at(a, o + 0.06, 0.78)), STONE, steel, 0)
                    val p = at(i, o + 0.10, 0.0); box(t, p[0], p[1], -uy[i], ux[i], 0.06, 0.05, p[2] - 0.6, p[2] + 0.72, STONE, c(0x85898C))
                } else if (side > 0) { since += along[i + 1] - along[i] }
                if (!drop && !near && since > 45) { val p = at(i, half + 0.85, 0.0); box(t, p[0], p[1], -uy[i], ux[i], 0.05, 0.07, p[2] - 0.5, p[2] + 0.62, STONE, c(0xF2F2EE)); box(t, p[0], p[1], -uy[i], ux[i], 0.052, 0.072, p[2] + 0.62, p[2] + 0.80, STONE, c(0x26282B)); box(t, p[0], p[1], -uy[i], ux[i], 0.05, 0.07, p[2] + 0.80, p[2] + 0.92, STONE, c(0xF2F2EE)); if (side < 0) since = 0.0 }
            }
        }
        fun disc(i: Int) { val s = (zl[i] - zr[i]) / (2 * half); disc(t, xs[i], ys[i], z[i], s * ux[i], s * uy[i], half, l) }
        var la = 0; var lb = 0
        for (i in 0 until n) {
            var ax = 0.0; var ay = 0.0; var bx = 0.0; var by = 0.0
            if (i > 0) { val q = hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1]); ax = -(ys[i] - ys[i - 1]) / q; ay = (xs[i] - xs[i - 1]) / q }
            if (i < n - 1) { val q = hypot(xs[i + 1] - xs[i], ys[i + 1] - ys[i]); bx = -(ys[i + 1] - ys[i]) / q; by = (xs[i + 1] - xs[i]) / q }
            if (i == 0) { ax = bx; ay = by }; if (i == n - 1) { bx = ax; by = ay }
            var nx = ax + bx; var ny = ay + by; val q = hypot(nx, ny)
            if (q < 0.5) { nx = bx; ny = by } else { nx /= q; ny /= q; val c = nx * bx + ny * by; val k = min(1.6, 1 / max(c, 0.3)); nx *= k; ny *= k }
            // Sharp bends get a round corner.
            if (real[i] && i > 0 && i < n - 1 && ax * bx + ay * by < 0.8) disc(i)
            var mark = 1.0
            for (q2 in meetAt) mark = min(mark, ((abs(along[i] - q2) - 6.0) / 4.0).coerceIn(0.0, 1.0))
            val a = corner(t, xs[i], ys[i], zl[i], nx, ny, 1.0, along[i], half, mark, l.k, l.bridge)
            val b = corner(t, xs[i], ys[i], zr[i], -nx, -ny, -1.0, along[i], half, mark, l.k, l.bridge)
            if (i > 0) { t.roadIdx.tri(la, lb, a); t.roadIdx.tri(a, lb, b) }
            la = a; lb = b
        }
        if (l.k.style != 3) { if (!l.cutA) disc(0); if (!l.cutB) disc(n - 1) }
    }

    private fun disc(t: TileData, x: Double, y: Double, z: Double, sx: Double, sy: Double, half: Double, l: Line) {
        val c = corner(t, x, y, z, 0.0, 0.0, 0.0, 0.0, half, 0.0, l.k, l.bridge)
        val n = if (half > 2) 12 else 8
        var last = -1; var first = -1
        for (i in 0 until n) {
            val a = 2 * PI * i / n
            val v = corner(t, x, y, z + (sx * cos(a) + sy * sin(a)) * half, cos(a), sin(a), 1.0, 0.0, half, 0.0, l.k, l.bridge)
            if (last >= 0) t.roadIdx.tri(c, last, v) else first = v
            last = v
        }
        t.roadIdx.tri(c, last, first)
    }

    // ---------------- houses, bridges and other solid things ----------------

    private fun solid(t: TileData, x: Double, y: Double, z: Double, nx: Double, ny: Double, nz: Double, what: Int, u: Double, up: Double, col: Int, seed: Int, top: Double = 0.0): Int {
        val i = t.solid.n / 8
        t.solid.f(x).f(y).f(z).i(Verts.dir(nx, ny, nz, what)).f(u).f(up).i((col and 0xffffff) or ((seed and 255) shl 24)).f(top)
        return i
    }

    private fun quad(t: TileData, p: Array<DoubleArray>, what: Int, col: Int, seed: Int, u: DoubleArray? = null, up: DoubleArray? = null) {
        val ax = p[1][0] - p[0][0]; val ay = p[1][1] - p[0][1]; val az = p[1][2] - p[0][2]; val bx = p[3][0] - p[0][0]; val by = p[3][1] - p[0][1]; val bz = p[3][2] - p[0][2]
        var nx = ay * bz - az * by; var ny = az * bx - ax * bz; var nz = ax * by - ay * bx; val q = sqrt(nx * nx + ny * ny + nz * nz); if (q < 1e-9) return
        nx /= q; ny /= q; nz /= q
        val i = IntArray(4) { solid(t, p[it][0], p[it][1], p[it][2], nx, ny, nz, what, u?.get(it) ?: 0.0, up?.get(it) ?: 0.0, col, seed) }
        t.solidIdx.tri(i[0], i[1], i[2]); t.solidIdx.tri(i[0], i[2], i[3])
    }

    private fun pt(x: Double, y: Double, z: Double) = doubleArrayOf(x, y, z)

    /** The sides of a bridge, with railings, and pillars under it where it is high. */
    private fun deck(t: TileData, xs: List<Double>, ys: List<Double>, z: DoubleArray, half: Double) {
        val col = c(0xA9A7A1); var since = 20.0
        for (i in 0 until xs.size - 1) {
            val dx = xs[i + 1] - xs[i]; val dy = ys[i + 1] - ys[i]; val q = hypot(dx, dy); if (q < 0.05) continue
            for (side in listOf(1.0, -1.0)) {
                val nx = -dy / q * side; val ny = dx / q * side
                fun at(k: Int, off: Double, up: Double) = pt(xs[k] + nx * off, ys[k] + ny * off, z[k] + up)
                val a = if (side > 0) i + 1 else i; val b = if (side > 0) i else i + 1
                quad(t, arrayOf(at(a, half, -1.3), at(b, half, -1.3), at(b, half, 0.9), at(a, half, 0.9)), STONE, col, 0)
                quad(t, arrayOf(at(b, half - 0.3, -0.1), at(a, half - 0.3, -0.1), at(a, half - 0.3, 0.9), at(b, half - 0.3, 0.9)), STONE, col, 0)
                quad(t, arrayOf(at(a, half, 0.9), at(b, half, 0.9), at(b, half - 0.3, 0.9), at(a, half - 0.3, 0.9)), STONE, col, 0)
            }
            quad(t, arrayOf(pt(xs[i] + dy / q * half, ys[i] - dx / q * half, z[i] - 1.3), pt(xs[i] - dy / q * half, ys[i] + dx / q * half, z[i] - 1.3),
                pt(xs[i + 1] - dy / q * half, ys[i + 1] + dx / q * half, z[i + 1] - 1.3), pt(xs[i + 1] + dy / q * half, ys[i + 1] - dx / q * half, z[i + 1] - 1.3)), STONE, col, 0)
            since += q
            val g = t.land(xs[i], ys[i])
            if (since > 28 && z[i] - g > 5) { since = 0.0; box(t, xs[i], ys[i], dx / q, dy / q, 0.8, half * 0.6, g - 1, z[i] - 1.2, STONE, col) }
        }
    }

    /** A block lying along (dx, dy): [l] to each end, [w] to each side, from [z0] up to [z1]. */
    private fun box(t: TileData, x: Double, y: Double, dx: Double, dy: Double, l: Double, w: Double, z0: Double, z1: Double, what: Int, col: Int) {
        val p = arrayOf(pt(x + dx * l - dy * w, y + dy * l + dx * w, 0.0), pt(x - dx * l - dy * w, y - dy * l + dx * w, 0.0), pt(x - dx * l + dy * w, y - dy * l - dx * w, 0.0), pt(x + dx * l + dy * w, y + dy * l - dx * w, 0.0))
        for (i in 0 until 4) { val a = p[i]; val b = p[(i + 1) % 4]; quad(t, arrayOf(pt(a[0], a[1], z0), pt(b[0], b[1], z0), pt(b[0], b[1], z1), pt(a[0], a[1], z1)), what, col, 0) }
        quad(t, Array(4) { pt(p[it][0], p[it][1], z1) }, what, col, 0)
    }

    /** The mouth of a tunnel: where it is, the way out of it (one metre long), and the arch's half width. */
    private class Mouth(val x: Double, val y: Double, val dx: Double, val dy: Double, val r: Double)
    private val mouths = ArrayList<Mouth>()

    /**
     * The mouth of a tunnel: a concrete arch in a rock face, with the hill it goes into sloping away behind it. The land's
     * own heights are too coarse to show that, so the hill is made here, as large as the roads and houses around allow.
     */
    private fun portal(t: TileData, m: Mouth, block: Mask) {
        val g = t.land(m.x, m.y); val r = m.r; val rx = -m.dy; val ry = m.dx
        /** [o] metres to the right, [b] metres into the hill, [z] over the road. */
        fun at(o: Double, b: Double, z: Double) = pt(m.x + rx * o - m.dx * b, m.y + ry * o - m.dy * b, g + z)
        fun free(o: Double, b: Double): Boolean { val p = at(o, b, 0.0); return block.at(p[0] / t.size, -p[1] / t.size) == 0 }
        var long = 14.0; while (long < 44 && free(0.0, long + 3) && free(r, long + 3) && free(-r, long + 3)) long += 3
        val wide = DoubleArray(2) { i ->
            val side = if (i == 0) -1.0 else 1.0; var w = r + 3.0
            while (w < r + 17 && free(side * (w + 2), 13.0) && free(side * (w + 2), 19.0)) w += 2
            // Two tunnels beside each other share the hill between them.
            for (o in mouths) if (o !== m && o.dx * m.dx + o.dy * m.dy > 0.6) {
                val ax = ((o.x - m.x) * rx + (o.y - m.y) * ry) * side; val back = -((o.x - m.x) * m.dx + (o.y - m.y) * m.dy)
                if (ax > 1 && ax < w + o.r + 2 && abs(back) < 45) w = max(r + 1.0, min(w, ax - o.r - 0.9))
            }
            w
        }
        // No trees in front of it or on the edge over it.
        block.area(listOf(IntArray(8) { i -> val p = at(if (i / 2 == 0 || i / 2 == 3) -wide[0] * 0.8 else wide[1] * 0.8, if (i / 2 < 2) -16.0 else 9.0, 0.0); ((if (i % 2 == 0) p[0] else -p[1]) / t.size * block.n * 16).toInt() }), 1 / 16.0, 1)
        val top = 2.6 + r + 2.6
        fun ease(x: Double): Double { val k = x.coerceIn(0.0, 1.0); return k * k * (3 - 2 * k) }
        /** How high the hill is there. */
        fun hill(o: Double, b: Double): Double {
            val w = if (o < 0) wide[0] else wide[1]; val flat = r + 0.9
            val k = (if (w < r + 2.5) 1.0 else 1 - ease((abs(o) - flat) / (w - flat))) * (1 - ease((b - long * 0.35) / (long * 0.65)))
            val p = at(o, b, 0.0); val low = min(t.land(p[0], p[1]) - g, 2.0) - 0.8
            return low + (top - low) * k
        }
        val rock = c(0x7C776D); val grass = c(0x5A6A3E)
        // The hill, row by row away from the road.
        val across = ArrayList<Double>(); for (i in 0..5) across += -wide[0] + (wide[0] - r * 0.6) * i / 5; across += 0.0; for (i in 5 downTo 0) across += wide[1] - (wide[1] - r * 0.6) * i / 5
        val rows = 7
        for (j in 0 until rows) for (i in 0 until across.size - 1) {
            val b0 = long * j / rows; val b1 = long * (j + 1) / rows; val o0 = across[i]; val o1 = across[i + 1]
            val z = doubleArrayOf(hill(o0, b0), hill(o1, b0), hill(o1, b1), hill(o0, b1)); val p = arrayOf(at(o0, b0, z[0]), at(o1, b0, z[1]), at(o1, b1, z[2]), at(o0, b1, z[3]))
            val col = if (max(abs(z[0] - z[1]), abs(z[0] - z[3])) > 1.5 * min(o1 - o0, b1 - b0)) rock else shade(grass, 0.88 + 0.06 * ((i * 7 + j * 5) % 5))
            for (q in listOf(intArrayOf(0, 1, 2), intArrayOf(0, 2, 3))) face(t, p[q[0]], p[q[1]], p[q[2]], col)
        }
        for (side in listOf(-1.0, 1.0)) if (wide[if (side < 0) 0 else 1] < r + 2.5) for (j in 0 until rows) {
            // Cut off straight beside another road.
            val o = side * wide[if (side < 0) 0 else 1]; val b0 = long * j / rows; val b1 = long * (j + 1) / rows
            val p = arrayOf(at(o, b0, -1.0), at(o, b1, -1.0), at(o, b1, hill(o, b1)), at(o, b0, hill(o, b0))); if (side < 0) p.reverse()
            quad(t, p, STONE, rock, 0)
        }
        // The outline of the arch, from the right foot over the top to the left one.
        val turns = 14
        fun arch(i: Int, w: Double, b: Double): DoubleArray = if (i == 0) at(w, b, -0.4) else if (i == turns + 2) at(-w, b, -0.4) else { val a = PI * (i - 1) / turns; at(cos(a) * w, b, 2.6 + sin(a) * w) }
        // The rock face round it.
        for (i in 0 until turns + 2) {
            fun out(k: Int): DoubleArray {
                if (k == 0) return at(wide[1], 0.0, -1.0); if (k == turns + 2) return at(-wide[0], 0.0, -1.0)
                val a = cos(PI * (k - 1) / turns); val o = (if (a < 0) -wide[0] else wide[1]) * abs(a).pow(1.4); return at(o, 0.0, hill(o, 0.0))
            }
            quad(t, arrayOf(arch(i, r, 0.0), out(i), out(i + 1), arch(i + 1, r, 0.0)), STONE, shade(rock, 0.92 + 0.05 * (i * 5 % 4)), 0)
        }
        // The concrete arch, standing out a little.
        val stone = c(0xBDBAB2); val lip = r + 0.75
        for (i in 0 until turns + 2) {
            quad(t, arrayOf(arch(i, r, -1.2), arch(i, lip, -1.2), arch(i + 1, lip, -1.2), arch(i + 1, r, -1.2)), STONE, stone, 0)
            quad(t, arrayOf(arch(i, lip, -1.2), arch(i, lip, 0.4), arch(i + 1, lip, 0.4), arch(i + 1, lip, -1.2)), STONE, stone, 0)
            quad(t, arrayOf(arch(i, r, 0.0), arch(i, r, -1.2), arch(i + 1, r, -1.2), arch(i + 1, r, 0.0)), STONE, shade(stone, 0.55), 0)
        }
        // What is seen of the inside, drawn on the opening: walls that get darker and smaller towards the middle, with lamps.
        val ring = doubleArrayOf(1.0, 0.80, 0.62, 0.47, 0.35); val tone = intArrayOf(0x4A4640, 0x35322E, 0x252320, 0x181715)
        fun deep(i: Int, k: Double, f: Double): DoubleArray { val p = arch(i, r, -f); val q = at(0.0, -f, 1.9); return DoubleArray(3) { q[it] + (p[it] - q[it]) * k } }
        for (n in tone.indices) for (i in 0 until turns + 3) { val j = if (i == turns + 2) 0 else i + 1; quad(t, arrayOf(deep(i, ring[n + 1], 0.05), deep(i, ring[n], 0.05), deep(j, ring[n], 0.05), deep(j, ring[n + 1], 0.05)), STONE, c(tone[n]), 0) }
        val mid = at(0.0, -0.05, 1.9); val dark = solid(t, mid[0], mid[1], mid[2], m.dx, m.dy, 0.0, DARK, 0.0, 0.0, 0, 0)
        for (i in 0 until turns + 3) { val p = deep(i, ring.last(), 0.05); val q = deep(if (i == turns + 2) 0 else i + 1, ring.last(), 0.05); t.solidIdx.tri(dark, solid(t, p[0], p[1], p[2], m.dx, m.dy, 0.0, DARK, 0.0, 0.0, 0, 0), solid(t, q[0], q[1], q[2], m.dx, m.dy, 0.0, DARK, 0.0, 0.0, 0, 0)) }
        for (k in listOf(0.92, 0.72, 0.55, 0.42, 0.32)) { val z = 1.9 + (2.6 + r - 1.9) * k; val h = 0.16 * k; val w = 0.75 * k; quad(t, arrayOf(at(w, -0.10, z - h), at(w, -0.10, z + h), at(-w, -0.10, z + h), at(-w, -0.10, z - h)), LIT, 0, 0) }
    }

    private fun face(t: TileData, a: DoubleArray, b: DoubleArray, d: DoubleArray, col: Int) {
        val ax = b[0] - a[0]; val ay = b[1] - a[1]; val az = b[2] - a[2]; val bx = d[0] - a[0]; val by = d[1] - a[1]; val bz = d[2] - a[2]
        val nx = ay * bz - az * by; val ny = az * bx - ax * bz; val nz = ax * by - ay * bx; val q = sqrt(nx * nx + ny * ny + nz * nz); if (q < 1e-6) return
        val i = listOf(a, b, d).map { solid(t, it[0], it[1], it[2], nx / q, ny / q, nz / q, STONE, 0.0, 0.0, col, 0) }; t.solidIdx.tri(i[0], i[1], i[2])
    }

    private fun houses(t: TileData, l: Mvt.Layer, block: Mask, house: Mask, lat: Double) {
        val s = t.size / l.extent
        for (f in l.features) {
            if (f.type != Mvt.AREA || l.num(f, "hide_3d") == 1.0) continue
            val height = l.num(f, "render_height") ?: 5.0; val lift = l.num(f, "render_min_height") ?: 0.0
            val given = l.text(f, "colour").let { v -> if (v.length == 7 && v[0] == '#') v.substring(1).toIntOrNull(16)?.let { c(it) } else null }
            var i = 0
            while (i < f.parts.size) {
                // An outer ring and the holes after it (which turn the other way).
                var j = i + 1
                while (j < f.parts.size && turn(f.parts[j]) < 0) j++
                val rings = f.parts.subList(i, j); i = j
                if (rings[0].size < 6) continue
                var x0 = Int.MAX_VALUE; var x1 = Int.MIN_VALUE; var y0 = Int.MAX_VALUE; var y1 = Int.MIN_VALUE
                for (q in 0 until rings[0].size / 2) { val x = rings[0][2 * q]; val y = rings[0][2 * q + 1]; if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y }
                block.area(rings, block.n.toDouble() / l.extent, 1); if (lift < 1) house.area(rings, house.n.toDouble() / l.extent, 1)
                // On the border both tiles have it: drawn by the one its middle is in.
                val mx = (x0 + x1) / 2; val my = (y0 + y1) / 2
                if (mx < 0 || my < 0 || mx >= l.extent || my >= l.extent) continue
                one(t, rings, s, height, lift, given, lat, hash(t.x * 4096L + mx, t.y * 4096L + my))
                if (bake != null && lift < 1) fall(t, rings[0], l.extent, if (abs(height - 5) < 0.01) 6.0 else height)
            }
        }
        shade?.let { sh -> for (i in t.ground.indices) if (sh.b[i] != 0.toByte()) darken(t, i, 0.52) }
        shade = null
    }

    private fun darken(t: TileData, i: Int, k: Double) { t.ground[i] = shade(t.ground[i], k) or (t.ground[i] and (255 shl 24)); t.dim?.let { d -> d[i] = ((d[i].toInt() and 255) * k).toInt().toByte() } }

    private var shade: Mask? = null
    /** The shadow of a house on the ground: its outline moved away from the sun, and all it passes on the way. */
    private fun fall(t: TileData, p: IntArray, extent: Int, height: Double) {
        val m = shade ?: Mask(t.groundN).also { shade = it }; val b = bake ?: return; val far = min(height, 40.0)
        val dx = b[0] * far / t.size * extent; val dy = -b[1] * far / t.size * extent; val k = m.n.toDouble() / extent; val n = p.size / 2
        m.area(listOf(IntArray(p.size) { p[it] + (if (it % 2 == 0) dx else dy).toInt() }), k, 1)
        for (i in 0 until n) { val j = (i + 1) % n; m.area(listOf(intArrayOf(p[2 * i], p[2 * i + 1], p[2 * j], p[2 * j + 1], (p[2 * j] + dx).toInt(), (p[2 * j + 1] + dy).toInt(), (p[2 * i] + dx).toInt(), (p[2 * i + 1] + dy).toInt())), k, 1) }
    }

    private fun turn(p: IntArray): Double { var a = 0.0; var j = p.size / 2 - 1; for (i in 0 until p.size / 2) { a += p[2 * j].toDouble() * p[2 * i + 1] - p[2 * i].toDouble() * p[2 * j + 1]; j = i }; return a }

    private fun one(t: TileData, rings: List<IntArray>, s: Double, height: Double, lift: Double, given: Int?, lat: Double, h: Int) {
        // Corners in metres, without those that lie on a straight wall.
        val shapes = rings.map { p ->
            val n = p.size / 2; val out = ArrayList<DoubleArray>()
            for (i in 0 until n) {
                val a = (i + n - 1) % n; val b = (i + 1) % n
                val ax = (p[2 * i] - p[2 * a]) * s; val ay = (p[2 * i + 1] - p[2 * a + 1]) * s; val bx = (p[2 * b] - p[2 * i]) * s; val by = (p[2 * b + 1] - p[2 * i + 1]) * s
                val la = hypot(ax, ay); val lb = hypot(bx, by)
                if (la < 0.05) continue
                if (lb > 0.05 && abs(ax * by - ay * bx) < 0.06 * la * lb && ax * bx + ay * by > 0) continue
                out += doubleArrayOf(p[2 * i] * s, -p[2 * i + 1] * s)
            }
            out
        }.filter { it.size >= 3 }
        val outer = shapes.firstOrNull() ?: return
        var area = 0.0; var j = outer.size - 1
        for (i in outer.indices) { area += outer[j][0] * outer[i][1] - outer[i][0] * outer[j][1]; j = i }
        area = abs(area) / 2
        if (area < 5) return
        val low = outer.minOf { t.land(it[0], it[1]) }; val mid = outer.map { t.land(it[0], it[1]) }.average()
        val north = lat > 54
        // Heights that aren't known are 5 m in the map: made to fit the size of the house, each a little different.
        var tall = height - lift
        if (abs(height - 5.0) < 0.01 && lift == 0.0) tall = (if (area > 1500) 8.5 else if (area > 500) 7.0 else if (area < 45) 3.0 else 5.6) * (0.88 + (h % 25) / 100.0)
        if (tall < 1) return

        // The house's own direction and size: the box around it that is lined up with its longest wall.
        var best = 0.0; var ang = 0.0
        for (i in outer.indices) { val b = outer[(i + 1) % outer.size]; val q = hypot(b[0] - outer[i][0], b[1] - outer[i][1]); if (q > best) { best = q; ang = atan2(b[1] - outer[i][1], b[0] - outer[i][0]) } }
        val dx = cos(ang); val dy = sin(ang)
        var u0 = Double.MAX_VALUE; var u1 = -Double.MAX_VALUE; var v0 = Double.MAX_VALUE; var v1 = -Double.MAX_VALUE
        for (p in outer) { val u = p[0] * dx + p[1] * dy; val v = -p[0] * dy + p[1] * dx; u0 = min(u0, u); u1 = max(u1, u); v0 = min(v0, v); v1 = max(v1, v) }
        val fills = area / ((u1 - u0) * (v1 - v0))
        val small = area < 420 && tall < 13 && lift == 0.0 && shapes.size == 1
        val gable = !plain && small && fills > 0.78 && min(u1 - u0, v1 - v0) > 2.5
        val seed = h % 251
        val wall = if (plain) shade(c(0x84878B), 0.95 + (h % 11) / 100.0) else given ?: if (north && small) WOODEN[h % WOODEN.size] else shade(WALLS[h % WALLS.size], 0.94 + (h / 64 % 12) / 100.0)
        val roof = if (plain) shade(wall, 1.08) else if (gable) ROOFS[(h / 7) % ROOFS.size] else if (!north && tall < 22 && h % 3 != 0) TILED[(h / 5) % TILED.size] else FLAT[(h / 7) % FLAT.size]
        val eaves = if (gable) max(2.4, tall * 0.62) else tall
        val base = mid + lift
        val side = if (plain) PLAIN else WALL

        for (sh in shapes) {
            val n = sh.size
            var a2 = 0.0; var q = n - 1; for (i in 0 until n) { a2 += sh[q][0] * sh[i][1] - sh[i][0] * sh[q][1]; q = i }
            val flip = (a2 > 0) == (sh !== outer)
            var u = 0.0
            for (i in 0 until n) {
                val a = if (flip) sh[(i + 1) % n] else sh[i]; val b = if (flip) sh[i] else sh[(i + 1) % n]
                val len = hypot(b[0] - a[0], b[1] - a[1]); if (len < 0.05) continue
                val z0 = if (lift > 0) base else low - 1.0
                // Whole windows on every wall: the count starts at the corner and is spread out.
                val nx = (b[1] - a[1]) / len; val ny = -(b[0] - a[0]) / len
                val ia = solid(t, a[0], a[1], z0, nx, ny, 0.0, side, 0.0, z0 - mid, wall, seed, lift + eaves); val ib = solid(t, b[0], b[1], z0, nx, ny, 0.0, side, len, z0 - mid, wall, seed, lift + eaves)
                val ic = solid(t, b[0], b[1], base + eaves, nx, ny, 0.0, side, len, lift + eaves, wall, seed, lift + eaves); val id = solid(t, a[0], a[1], base + eaves, nx, ny, 0.0, side, 0.0, lift + eaves, wall, seed, lift + eaves)
                t.solidIdx.tri(ia, ib, ic); t.solidIdx.tri(ia, ic, id)
                u += len
            }
        }
        if (gable) roof(t, u0, u1, v0, v1, dx, dy, mid, eaves, max(eaves + 1.2, tall * 1.08), roof, wall, seed)
        else {
            val flat = ArrayList<Double>(); val holes = ArrayList<Int>()
            shapes.forEachIndexed { k, sh -> if (k > 0) holes += flat.size / 2; for (p in sh) { flat += p[0]; flat += p[1] } }
            val xy = flat.toDoubleArray(); val tri = Earcut.cut(xy, holes.toIntArray())
            val first = t.solid.n / 8
            for (k in 0 until xy.size / 2) solid(t, xy[2 * k], xy[2 * k + 1], base + tall, 0.0, 0.0, 1.0, if (plain) PLAIN else ROOF, 0.0, lift + tall, roof, seed)
            var k = 0
            while (k + 2 < tri.size) {
                val a = tri[k]; val b = tri[k + 1]; val c2 = tri[k + 2]; k += 3
                val up = (xy[2 * b] - xy[2 * a]) * (xy[2 * c2 + 1] - xy[2 * a + 1]) - (xy[2 * b + 1] - xy[2 * a + 1]) * (xy[2 * c2] - xy[2 * a]) > 0
                if (up) t.solidIdx.tri(first + a, first + b, first + c2) else t.solidIdx.tri(first + a, first + c2, first + b)
            }
            // Big roofs have something on them: lifts, fans.
            if (!plain && area > 260 && tall > 9 && lift == 0.0) {
                val r = Random(h.toLong())
                for (q in 0 until min(5, (area / 260).toInt())) {
                    val p = outer[r.nextInt(outer.size)]; val mx = (u0 + u1) / 2; val my = (v0 + v1) / 2; val cx = mx * dx - my * dy; val cy = mx * dy + my * dx
                    val f = 0.25 + r.nextDouble() * 0.45
                    box(t, cx + (p[0] - cx) * f, cy + (p[1] - cy) * f, dx, dy, 1.2 + r.nextDouble() * 1.6, 1.0 + r.nextDouble() * 1.4, base + tall - 0.1, base + tall + 1.4 + r.nextDouble() * 1.5, STONE, shade(roof, 1.06))
                }
            }
        }
    }

    /** A pitched roof over the box from [u0] to [u1] along the house and [v0] to [v1] across, with a chimney on some. */
    private fun roof(t: TileData, u0: Double, u1: Double, v0: Double, v1: Double, dx: Double, dy: Double, ground: Double, eaves: Double, top: Double, col: Int, wall: Int, seed: Int) {
        val o = 0.45
        // The ridge goes the long way.
        val turn = v1 - v0 > u1 - u0
        val a0 = (if (turn) v0 else u0); val a1 = (if (turn) v1 else u1); val b0 = (if (turn) u0 else v0); val b1 = (if (turn) u1 else v1)
        fun at(a: Double, b: Double, up: Double): DoubleArray { val u = if (turn) b else a; val v = if (turn) a else b; return pt(u * dx - v * dy, u * dy + v * dx, ground + up) }
        val m = (b0 + b1) / 2; val drop = (top - eaves) / ((b1 - b0) / 2) * o
        fun q(p: Array<DoubleArray>, what: Int, c: Int, up: DoubleArray) { if (!turn) quad(t, p, what, c, seed, null, up) else quad(t, arrayOf(p[1], p[0], p[3], p[2]), what, c, seed, null, doubleArrayOf(up[1], up[0], up[3], up[2])) }
        q(arrayOf(at(a0 - o, b0 - o, eaves - drop), at(a1 + o, b0 - o, eaves - drop), at(a1 + o, m, top), at(a0 - o, m, top)), ROOF, col, doubleArrayOf(eaves, eaves, top, top))
        q(arrayOf(at(a1 + o, b1 + o, eaves - drop), at(a0 - o, b1 + o, eaves - drop), at(a0 - o, m, top), at(a1 + o, m, top)), ROOF, col, doubleArrayOf(eaves, eaves, top, top))
        // The wall under each end of the roof.
        for (e in 0..1) {
            val a = if (e == 0) a0 else a1; val p = arrayOf(at(a, b0, eaves), at(a, b1, eaves), at(a, m, top - 0.05)); val s = if ((e == 0) == turn) 1.0 else 1.0
            val ex = at(if (e == 0) a0 - 1 else a1 + 1, m, 0.0); val ix = at(a, m, 0.0); val nx = (ex[0] - ix[0]) * s; val ny = (ex[1] - ix[1]) * s
            val i = IntArray(3) { solid(t, p[it][0], p[it][1], p[it][2], nx, ny, 0.0, STONE, 0.0, if (it == 2) top else eaves, wall, seed) }
            t.solidIdx.tri(i[0], i[1], i[2]); t.solidIdx.tri(i[0], i[2], i[1])
        }
        if (seed % 2 == 0) { val c = at(a0 + (a1 - a0) * (0.3 + seed % 5 * 0.1), m + (if (seed % 3 == 0) 0.7 else -0.7), 0.0); box(t, c[0], c[1], dx, dy, 0.4, 0.4, ground + top - 0.9, ground + top + 0.7, STONE, c(0x8A6A5C)) }
    }

    // ---------------- trees, lamps and names ----------------

    private fun trees(t: TileData, wood: Mask, home: Mask, block: Mask, lat: Double) {
        val r = Random(t.x * 31L + t.y)
        val n = if (dots >= 1024) 104 else if (dots >= 512) 76 else 46
        class Tree(val x: Double, val y: Double, val s: Double, val conifer: Boolean, val tint: Int, val o: Int)
        val list = ArrayList<Tree>()
        val north = ((lat - 50) / 12).coerceIn(0.1, 0.85)
        for (j in 0 until n) for (i in 0 until n) {
            val u = (i + 0.1 + r.nextDouble() * 0.8) / n; val v = (j + 0.1 + r.nextDouble() * 0.8) / n; val chance = r.nextDouble(); val what = r.nextDouble(); val big = r.nextDouble(); val o = r.nextInt()
            val w = wood.at(u, v)
            val p = when { w == 1 -> 0.93; w == 2 -> 0.30; home.at(u, v) == 1 -> 0.16; else -> 0.012 }
            if (chance > p || block.at(u, v) != 0) continue
            val conifer = what < if (w == 1) north else north * 0.35
            val s = if (w == 1) 9.0 + big * 8.5 else 5.0 + big * 5.0
            list += Tree(u * t.size, -v * t.size, if (conifer) s * 1.15 else s, conifer, Verts.pack(200 + r.nextInt(56), 200 + r.nextInt(56), 190 + r.nextInt(50), r.nextInt(256)), o)
        }
        // In each square in no order, so that any first part of them is spread over the whole square.
        fun plot(q: Tree) = (-q.y / t.size * TileData.PLOTS).toInt().coerceIn(0, TileData.PLOTS - 1) * TileData.PLOTS + (q.x / t.size * TileData.PLOTS).toInt().coerceIn(0, TileData.PLOTS - 1)
        list.sortWith(compareBy({ plot(it) }, { it.o }))
        for (q in list) { (if (q.conifer) t.conifers else t.leafy).f(q.x).f(q.y).f(t.land(q.x, q.y) - 0.2).f(q.s).i(q.tint); (if (q.conifer) t.coniferAt else t.leafyAt)[plot(q) + 1]++ }
        for (a in listOf(t.coniferAt, t.leafyAt)) for (i in 1 until a.size) a[i] += a[i - 1]
        // Each tree's shadow as a soft spot, for phones that don't work shadows out as they go.
        if (bake != null) for (q in list) {
            val g = t.groundN; val r = max(1.3, q.s * 0.22 / t.size * g); val cx = (q.x + bake[0] * q.s * 0.42) / t.size * g; val cy = -(q.y + bake[1] * q.s * 0.42) / t.size * g
            for (y in (cy - r).toInt()..(cy + r).toInt()) for (x in (cx - r).toInt()..(cx + r).toInt()) {
                if (x < 0 || y < 0 || x >= g || y >= g) continue
                val d = hypot(x + 0.5 - cx, y + 0.5 - cy) / r; if (d >= 1) continue
                val i = y * g + x; darken(t, i, 1 - 0.42 * (1 - d * d))
            }
        }
    }

    private fun lamps(t: TileData, l: Mvt.Layer, home: Mask, house: Mask) {
        val s = t.size / l.extent; var made = 0
        for (f in l.features) {
            if (f.type != Mvt.LINE || l.text(f, "brunnel") == "tunnel" || made > 700) continue
            val cl = l.text(f, "class"); if (cl !in setOf("primary", "secondary", "tertiary", "minor", "trunk")) continue
            val k = kind(l, f) ?: continue
            for (p in f.parts) {
                var left = 17.0
                for (i in 0 until p.size / 2 - 1) {
                    val ax = p[2 * i] * s; val ay = -p[2 * i + 1] * s; val dx = p[2 * i + 2] * s - ax; val dy = -p[2 * i + 3] * s - ay; val len = hypot(dx, dy); if (len < 0.1) continue
                    var d = left
                    while (d < len) {
                        val ox = dy / len; val oy = -dx / len; val e = k.wide / 2 + 1.3
                        val x = ax + dx * d / len + ox * e; val y = ay + dy * d / len + oy * e; val u = x / t.size; val v = -y / t.size
                        if (u in 0.0..1.0 && v in 0.0..1.0 && house.at(u, v) == 0 && (home.at(u, v) == 1 || cl != "minor" && near(house, u, v, 40.0 / t.size))) {
                            // Where it stands, and the way its arm points: over the road.
                            t.lamps.f(x).f(y).f(t.land(x, y)).f(atan2(-oy, -ox)); made++
                        }
                        d += 36.0
                    }
                    left = d - len
                }
            }
        }
    }

    private fun near(m: Mask, u: Double, v: Double, r: Double): Boolean { for (a in 0 until 8) { val c = cos(a * PI / 4); val s = sin(a * PI / 4); if (m.at(u + c * r, v + s * r) != 0 || m.at(u + c * r / 2, v + s * r / 2) != 0) return true }; return false }

    private fun names(t: TileData, m: Mvt): List<Label> {
        val out = ArrayList<Label>()
        m.layers["transportation_name"]?.let { l ->
            val s = t.size / l.extent; val seen = HashSet<String>()
            for (f in l.features) {
                if (f.type != Mvt.LINE) continue
                val cl = l.text(f, "class"); val rank = when (cl) { "motorway", "trunk" -> 5; "primary" -> 4; "secondary" -> 3; "tertiary" -> 2; "minor" -> 1; else -> 0 }
                if (rank == 0 || l.text(f, "brunnel") == "tunnel") continue
                val name = l.text(f, "name").ifEmpty { l.text(f, "ref") }; if (name.isEmpty() || name.length > 34) continue
                for (p in f.parts) {
                    val n = p.size / 2; var len = 0.0; for (i in 1 until n) len += hypot((p[2 * i] - p[2 * i - 2]).toDouble(), (p[2 * i + 1] - p[2 * i - 1]).toDouble()) * s
                    if (len < 45) continue
                    // One for each stretch of about 300 m.
                    val times = max(1, (len / 300).toInt()); var next = len / times / 2; var d = 0.0
                    for (i in 1 until n) {
                        val q = hypot((p[2 * i] - p[2 * i - 2]).toDouble(), (p[2 * i + 1] - p[2 * i - 1]).toDouble()) * s
                        while (q > 0 && d + q >= next && next < len) {
                            val g = (next - d) / q; next += len / times
                            val x = (p[2 * i - 2] + (p[2 * i] - p[2 * i - 2]) * g) * s; val y = -(p[2 * i - 1] + (p[2 * i + 1] - p[2 * i - 1]) * g) * s
                            if (x < 0 || x >= t.size || -y < 0 || -y >= t.size || !seen.add("$name:${(x / 90).toInt()}:${(y / 90).toInt()}")) continue
                            out += Label(name, x.toFloat(), y.toFloat(), t.land(x, y).toFloat(), rank)
                        }
                        d += q
                    }
                }
            }
        }
        return out
    }
}
