package no.lionflow.app.model

import no.lionflow.app.world.Dem
import no.lionflow.app.world.Earcut
import no.lionflow.app.world.Gl
import no.lionflow.app.world.Lanes
import no.lionflow.app.world.Merc
import no.lionflow.app.world.Mvt
import no.lionflow.app.world.Source
import no.lionflow.app.world.TileBuild
import no.lionflow.app.world.World
import no.lionflow.app.world.leftHand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * The 3D world without a graphics chip: that the map data is read right, that roads and houses come out of it, and
 * above all that the car glides: no jumps when a new position comes in, on any of the four levels.
 */
class WorldTest {
    // ---------------- a small map, written as the real ones are ----------------

    private class Out { val o = ByteArrayOutputStream()
        fun num(v: Long): Out { var x = v; while (x and 0x7f.inv() != 0L) { o.write(((x and 0x7f) or 0x80).toInt()); x = x ushr 7 }; o.write(x.toInt()); return this }
        fun tag(f: Int, w: Int) = num(((f shl 3) or w).toLong())
        fun bytes(f: Int, b: ByteArray): Out { tag(f, 2); num(b.size.toLong()); o.write(b); return this }
        fun text(f: Int, s: String) = bytes(f, s.toByteArray())
        fun done(): ByteArray = o.toByteArray() }

    private fun ints(v: List<Int>): ByteArray { val o = Out(); v.forEach { o.num(it.toLong()) }; return o.done() }
    private fun zig(v: Int) = (v shl 1) xor (v shr 31)

    /** [shapes]: type (2 line, 3 area), the points, and what is said of it. */
    private fun layer(name: String, shapes: List<Triple<Int, List<Pair<Int, Int>>, Map<String, Any>>>): ByteArray {
        val keys = ArrayList<String>(); val values = ArrayList<Any>(); val l = Out().text(1, name)
        for ((type, pts, tags) in shapes) {
            val t = tags.flatMap { (k, v) -> if (k !in keys) keys += k; if (v !in values) values += v; listOf(keys.indexOf(k), values.indexOf(v)) }
            val g = ArrayList<Int>(); var x = 0; var y = 0
            pts.forEachIndexed { i, p -> if (i == 0) g += (1 shl 3) or 1 else if (i == 1) g += ((pts.size - 1) shl 3) or 2; g += zig(p.first - x); g += zig(p.second - y); x = p.first; y = p.second }
            if (type == 3) g += (1 shl 3) or 7
            l.bytes(2, Out().bytes(2, ints(t)).tag(3, 0).num(type.toLong()).bytes(4, ints(g)).done())
        }
        keys.forEach { l.text(3, it) }
        values.forEach { v -> l.bytes(4, if (v is String) Out().text(1, v).done() else Out().tag(5, 0).num((v as Int).toLong()).done()) }
        return l.tag(5, 0).num(4096).tag(15, 0).num(2).done()
    }

    /** A straight main road from west to east through every tile, a side road, a house beside them, and a wood. */
    private val map = Out()
        .bytes(3, layer("transportation", listOf(Triple(2, listOf(-64 to 2000, 2048 to 2000, 4160 to 2000), mapOf("class" to "primary")), Triple(2, listOf(2048 to 2000, 2048 to 3500), mapOf("class" to "minor", "brunnel" to "bridge")))))
        .bytes(3, layer("building", listOf(Triple(3, listOf(2200 to 1850, 2240 to 1850, 2240 to 1880, 2200 to 1880), mapOf("render_height" to 12, "render_min_height" to 0)))))
        .bytes(3, layer("landcover", listOf(Triple(3, listOf(0 to 0, 4096 to 0, 4096 to 1500, 0 to 1500), mapOf("class" to "wood")))))
        .bytes(3, layer("poi", listOf(Triple(2, listOf(0 to 0, 1 to 1), mapOf("class" to "shop")))))
        .done()

    private val source = object : Source {
        override fun map(z: Int, x: Int, y: Int) = map
        /** 100 m above the sea everywhere. */
        override fun heights(z: Int, x: Int, y: Int) = IntArray(65_536) { ((32_868 shr 8) shl 16) or ((32_868 and 255) shl 8) }
        override fun photo(z: Int, x: Int, y: Int, n: Int): IntArray? = null
    }

    @Test fun readsTheMap() {
        val m = Mvt.read(map, setOf("transportation", "building"))
        assertEquals("only what is asked for", setOf("transportation", "building"), m.layers.keys)
        val t = m.layers.getValue("transportation")
        assertEquals(2, t.features.size); assertEquals("primary", t.text(t.features[0], "class")); assertEquals(listOf(-64, 2000, 2048, 2000, 4160, 2000), t.features[0].parts[0].toList())
        val b = m.layers.getValue("building"); assertEquals(12.0, b.num(b.features[0], "render_height")!!, 0.0)
    }

    @Test fun cutsAreasIntoTriangles() {
        fun size(xy: DoubleArray, t: IntArray): Double { var a = 0.0; for (i in t.indices step 3) { val (p, q, r) = listOf(t[i], t[i + 1], t[i + 2]); a += abs((xy[2 * q] - xy[2 * p]) * (xy[2 * r + 1] - xy[2 * p + 1]) - (xy[2 * r] - xy[2 * p]) * (xy[2 * q + 1] - xy[2 * p + 1])) / 2 }; return a }
        // An L, and a square with a square hole.
        val l = doubleArrayOf(0.0, 0.0, 4.0, 0.0, 4.0, 2.0, 2.0, 2.0, 2.0, 4.0, 0.0, 4.0); assertEquals(12.0, size(l, Earcut.cut(l, IntArray(0))), 1e-9)
        val h = doubleArrayOf(0.0, 0.0, 10.0, 0.0, 10.0, 10.0, 0.0, 10.0, 3.0, 3.0, 3.0, 7.0, 7.0, 7.0, 7.0, 3.0); assertEquals(84.0, size(h, Earcut.cut(h, intArrayOf(4))), 1e-9)
    }

    private val lat = 63.8; private val lon = 11.5
    private val tx = (Merc.x(lon) * 16_384).toInt(); private val ty = (Merc.y(lat) * 16_384).toInt()

    @Test fun buildsTheTile() {
        for (dots in listOf(256, 1024)) {
            val t = TileBuild(source, Dem(source), false, dots, if (dots == 256) doubleArrayOf(0.5, 0.5) else null).near(tx, ty)!!
            assertEquals(100.0, t.land(t.size / 2, -t.size / 2), 0.5)
            val y = -2000.0 / 4096 * t.size
            val road = t.net.at(300.0, y, null); assertNotNull("the main road", road); assertEquals(100.0, road!![0], 0.5)
            assertTrue("on the bridge it is over the land", t.net.at(2048.0 / 4096 * t.size, -2700.0 / 4096 * t.size, null)!![0] > 100.2)
            val r = t.ready!!; assertTrue(r.roads!!.capacity() > 0 && r.solid!!.capacity() > 0); assertTrue("trees in the wood", t.conifers.n + t.leafy.n > 500)
            assertTrue("none on the road", (0 until t.conifers.n / 5).none { val v = Float.fromBits(t.conifers.a[it * 5 + 1]); abs(v - y) < 4 })
        }
    }

    // ---------------- driving ----------------

    /** Says yes to everything and draws nothing. */
    private val nothing: Gl = java.lang.reflect.Proxy.newProxyInstance(Gl::class.java.classLoader, arrayOf(Gl::class.java)) { _, m, _ ->
        when (m.returnType) { java.lang.Integer.TYPE -> 1; java.lang.Boolean.TYPE -> true; String::class.java -> ""; else -> null }
    } as Gl

    private fun drive(level: Int, onRoute: Boolean) {
        val n = 400; val y0 = (ty + 2000.0 / 4096) / 16_384; val x0 = (tx + 0.1) / 16_384; val span = Merc.span(y0)
        val m = DoubleArray(n) { it * 10.0 }
        val line = World.Line(DoubleArray(n) { Merc.lat(y0) }, DoubleArray(n) { Merc.lon(x0 + m[it] / span) }, m)
        val said = ArrayList<String>()
        val w = World(nothing, source, null, { synchronized(said) { said += it } }, hasten = true)
        w.level = level; w.size(1280, 720, 0f, 0f, 1280f, 720f); w.clock = 1_750_000_000_000L
        if (onRoute) { w.route = line; w.turnAt = 900.0; w.stops = listOf(World.Stop(Merc.lat(y0), Merc.lon(x0 + 2000 / span), World.CHARGER)) }
        val noise = java.util.Random(3); val steps = ArrayList<Double>()
        fun pose(t: Double) { val a = 50 + 20 * t + noise.nextGaussian() * 2; w.moved(World.Pose(Merc.lat(y0), Merc.lon(x0 + a / span), 90.0, 20 + noise.nextGaussian() * 0.4, if (onRoute) a else null, t)) }
        pose(0.0)
        for (i in 0 until 400) { w.frame(0.001 * (i + 1)); if (w.ready && !w.waiting) break; Thread.sleep(15) }
        assertTrue("the land is there: $said", w.ready)
        var last = w.place()[0]
        for (i in 15..900) {
            val t = i / 30.0
            if (i % 30 == 0) pose(t)
            w.frame(t); val x = w.place()[0]; steps += (x - last) * span * 30; last = x
        }
        w.close()
        val even = steps.drop(60)
        assertTrue("never still or backwards, never a leap: ${even.min()}–${even.max()} m/s", even.min() > 10 && even.max() < 32)
        assertTrue("and never a jerk: ${even.zipWithNext { a, b -> abs(b - a) }.max()} m/s from one picture to the next", even.zipWithNext { a, b -> abs(b - a) }.max() < 1.2)
        assertEquals(emptyList<String>(), said)
    }

    @Test fun glidesAlongTheRoute() { for (l in 0..World.MOST) drive(l, true) }
    @Test fun glidesWithoutARoute() = drive(1, false)

    /** Metres to the right of the middle of the main road, driving east along it with a position that is [wrong] metres too far north. */
    private fun beside(wrong: Double, left: Boolean, onRoute: Boolean): Double {
        val y0 = (ty + 2000.0 / 4096) / 16_384; val x0 = (tx + 0.1) / 16_384; val span = Merc.span(y0); val m = DoubleArray(400) { it * 10.0 }
        val w = World(nothing, source, null, { }, hasten = true); w.level = 1; w.size(1280, 720, 0f, 0f, 1280f, 720f); w.clock = 1_750_000_000_000L
        w.look = World.Look(true, false, true, 0xC8F560, 0xffffff, "suv", left = left)
        if (onRoute) w.route = World.Line(DoubleArray(400) { Merc.lat(y0) }, DoubleArray(400) { Merc.lon(x0 + m[it] / span) }, m)
        fun pose(t: Double) { val a = 50 + 15 * t; w.moved(World.Pose(Merc.lat(y0 - wrong / span), Merc.lon(x0 + a / span), 90.0, 15.0, if (onRoute) a else null, t, 5.0)) }
        pose(0.0)
        for (i in 0 until 400) { w.frame(0.001 * (i + 1)); if (w.ready && !w.waiting) break; Thread.sleep(15) }
        for (i in 1..240) { val t = i / 30.0; if (i % 30 == 0) pose(t); w.frame(t) }
        return ((w.place()[1] - y0) * span).also { w.close() }
    }

    // ---------------- tunnels, without a route ----------------

    /** The main road goes through a tunnel in the middle of every tile (from 0.25 to 0.75 of it), with a street over it a few metres to the side. */
    private val hill = Out().bytes(3, layer("transportation", listOf(
        Triple(2, listOf(-64 to 2000, 1024 to 2000), mapOf("class" to "primary")), Triple(2, listOf(3072 to 2000, 4160 to 2000), mapOf("class" to "primary")),
        Triple(2, listOf(1024 to 2000, 3072 to 2000), mapOf("class" to "primary", "brunnel" to "tunnel")),
        Triple(2, listOf(1300 to 1980, 2000 to 1980), mapOf("class" to "minor")), Triple(2, listOf(2000 to 1980, 2800 to 1980), mapOf("class" to "minor")), Triple(2, listOf(2000 to 1500, 2000 to 2500), mapOf("class" to "minor"))))).done()

    /** Drives east at [v] m/s from [from] (0–1 in the tile), [north] metres beside the main road. [fix]: what the phone says at a second and a true place in metres from the start, or null for nothing. [seen]: every picture. */
    private fun under(from: Double, sec: Int, v: Double, north: Double, fix: (Int, Double) -> World.Pose?, car: Double? = null, at: (Double, Double) -> World.Pose, seen: (Double, Double, Double, Boolean) -> Unit) {
        val y0 = (ty + 2000.0 / 4096) / 16_384; val x0 = (tx + from) / 16_384; val span = Merc.span(y0)
        val w = World(nothing, object : Source by source { override fun map(z: Int, x: Int, y: Int) = hill }, null, { }, hasten = true); w.level = 1; w.size(1280, 720, 0f, 0f, 1280f, 720f); w.clock = 1_750_000_000_000L
        var p = at(0.0, 0.0); w.moved(p)
        for (i in 0 until 400) { w.frame(0.001 * (i + 1)); if (w.ready && !w.waiting) break; Thread.sleep(15) }
        for (i in 1..sec * 30) {
            val t = i / 30.0; if (i % 30 == 0) fix(i / 30, v * t)?.let { p = it }
            w.moved(World.Pose(p.lat, p.lon, p.heading, p.speed, null, p.at, p.wrong, car)); w.frame(t)
            val q = w.place(); seen(t, (q[0] - x0) * span - v * t, (y0 - q[1]) * span, w.low)
        }
        w.close()
    }
    private fun spot(from: Double, m: Double, north: Double, t: Double, v: Double, wrong: Double = 5.0): World.Pose { val y0 = (ty + 2000.0 / 4096) / 16_384; val span = Merc.span(y0); return World.Pose(Merc.lat(y0 - north / span), Merc.lon((tx + from) / 16_384 + m / span), 90.0, v, null, t, wrong) }
    private val side get() = Merc.span((ty + 0.5) / 16_384) / 16_384

    @Test fun goesOnThroughATunnelWithoutARoute() {
        // 100 m before the tunnel; the last position is 20 m before it, and the next one 30 m after it.
        val from = 0.25 - 100 / side; val a = 100.0; val b = 100 + side / 2; val v = 20.0; val sec = ((b + 200) / v).toInt()
        for (kind in 0..2) {
            val off = ArrayList<Double>(); var x = -1e9; var worst = 0.0; val wrongly = ArrayList<Double>()
            under(from, sec, v, 0.0, { s, m ->
                if (m < a - 15 || m > b + 30) spot(from, m, 3.0, s.toDouble(), v)
                // Nothing at all; the last place over and over; or guesses far off to the side.
                else when (kind) { 0 -> null; 1 -> spot(from, a - 20, 3.0, s.toDouble(), 0.0, 40.0); else -> spot(from, m - 80, 120.0, s.toDouble(), 0.0, 50.0) }
            }, if (kind == 2) v * 1.05 else null, { m, t -> spot(from, m, 3.0, t, v) }) { t, behind, north, low ->
                val m = v * t; if (m > a + 25 && m < b - 25) { off += abs(behind); worst = maxOf(worst, abs(north)); if (!low) wrongly += m } else if ((m < a - 25 || m > b + 90) && low) wrongly += m
                val now = m + behind; if (x > -1e8 && m > 60) assertTrue("never backwards or a leap ($kind, at $m m): ${now - x}", now - x in -0.05..2.0); x = now
            }
            assertTrue("in the tunnel just when it is ($kind): ${wrongly.take(5)}", wrongly.isEmpty())
            assertTrue("where the car is, give or take ($kind): ${off.max()} m", off.max() < 25); assertTrue("on the road there: $worst m", worst < 5)
        }
    }

    /** With a route, seen from behind the car and from above; far along it, too. */
    @Test fun drivesThroughATunnelOnARoute() {
        val y0 = (ty + 2000.0 / 4096) / 16_384; val x0 = (tx + 0.1) / 16_384; val span = Merc.span(y0); val m = DoubleArray(400) { 900_000 + it * 10.0 }; val a = (0.25 - 0.1) * side; val b = (0.75 - 0.1) * side
        for (flat in listOf(false, true)) {
            val said = ArrayList<String>(); val w = World(nothing, object : Source by source { override fun map(z: Int, x: Int, y: Int) = hill }, null, { synchronized(said) { said += it } }, hasten = true)
            w.level = 1; w.flat = flat; w.size(1280, 720, 0f, 0f, 1280f, 720f); w.clock = 1_750_000_000_000L
            w.route = World.Line(DoubleArray(400) { Merc.lat(y0) }, DoubleArray(400) { Merc.lon(x0 + it * 10.0 / span) }, m)
            fun pose(t: Double) { val d = 20 * t; w.moved(World.Pose(Merc.lat(y0), Merc.lon(x0 + d / span), 90.0, 20.0, 900_000 + d, t)) }
            pose(0.0); for (i in 0 until 400) { w.frame(0.001 * (i + 1)); if (w.ready && !w.waiting) break; Thread.sleep(15) }
            for (i in 1..((b + 200) / 20 * 30).toInt()) {
                val t = i / 30.0; val d = 20 * t; if (i % 30 == 0) pose(t); w.frame(t)
                if (d > a + 15 && d < b - 15) assertTrue("in it at $d m", w.low) else if (d < a - 15 || d > b + 15) assertTrue("not in it at $d m", !w.low)
            }
            w.close(); assertEquals(emptyList<String>(), said)
        }
    }

    @Test fun aStreetOverATunnelIsNotTheTunnel() {
        val from = 1350.0 / 4096; val north = 20.0 / 4096 * side; val r = java.util.Random(5); var n = 0; var all = 0
        under(from, 26, 12.0, north, { s, m -> spot(from, m, north + r.nextGaussian() * 3 - 2, s.toDouble(), 12.0) }, null, { m, t -> spot(from, m, north, t, 12.0) }) { _, _, _, low -> all++; if (low) n++ }
        assertEquals("of $all pictures", 0, n)
        // It stands in for no satellites only where there is a tunnel: on an ordinary road the car just waits.
        var far = 0.0; val y = (ty + 2000.0 / 4096) / 16_384; val span = Merc.span(y); val w = World(nothing, source, null, { }, hasten = true); w.level = 1; w.size(1280, 720, 0f, 0f, 1280f, 720f)
        w.moved(spot(0.1, 0.0, 0.0, 0.0, 20.0)); for (i in 0 until 400) { w.frame(0.001 * (i + 1)); if (w.ready && !w.waiting) break; Thread.sleep(15) }
        for (i in 1..300) { w.frame(i / 30.0); far = (w.place()[0] - (tx + 0.1) / 16_384) * span }
        w.close(); assertTrue("$far m", far in 30.0..50.0)
    }

    /** The position is some metres wrong; the car still drives on the road, on the side one drives on there. */
    @Test fun keepsToTheRightSideOfTheRoad() {
        for (onRoute in listOf(false, true)) for (wrong in listOf(-9.0, 0.0, 9.0)) {
            assertEquals("on the right, $onRoute $wrong", 1.9, beside(wrong, false, onRoute), 0.35); assertEquals("on the left, $onRoute $wrong", -1.9, beside(wrong, true, onRoute), 0.35)
        }
        // Far from any road (a car park that isn't on the map) it stays where it is.
        assertEquals(-70.0, beside(70.0, false, false), 3.0)
    }

    @Test fun knowsWhereOneDrivesOnTheLeft() {
        for ((n, p) in mapOf("London" to (51.5 to -0.12), "Dover" to (51.13 to 1.31), "Folkestone" to (51.09 to 1.13), "Eastbourne" to (50.77 to 0.29), "Penzance" to (50.12 to -5.54), "Dublin" to (53.35 to -6.26), "Inverness" to (57.48 to -4.22), "Jersey" to (49.19 to -2.1), "Valletta" to (35.9 to 14.51)))
            assertTrue(n, leftHand(p.first, p.second, "NO"))
        for ((n, p) in mapOf("Calais" to (50.95 to 1.85), "Boulogne" to (50.73 to 1.61), "Dieppe" to (49.92 to 1.08), "Cherbourg" to (49.64 to -1.62), "Brest" to (48.39 to -4.49), "Bergen" to (60.39 to 5.32), "Oslo" to (59.91 to 10.75), "Madrid" to (40.42 to -3.7), "Reykjavik" to (64.15 to -21.94)))
            assertTrue(n, !leftHand(p.first, p.second, "GB"))
        assertTrue(leftHand(-33.87, 151.2, "AU")); assertTrue(leftHand(35.17, 33.36, "CY")); assertTrue(!leftHand(40.7, -74.0, "US"))
    }

    /** On a road with several lanes the same way: the slow one, until the car moves over. */
    @Test fun seesTheCarMoveOverToTheNextLane() {
        val l = Lanes(); var t = 0.0; val r = java.util.Random(2)
        fun go(sec: Int, from: Double, to: Double) { for (i in 0 until sec) { t += 1.0; l.fix(3.5 + from + (to - from) * min(1.0, i / 3.0) + r.nextGaussian() * 0.4, 28.0, 4.0, t) } }
        go(40, 1.8, 1.8); assertTrue("in the slow lane, though the position is 3.5 m wrong", !l.out)
        go(14, 1.8, -1.8); assertTrue("overtakes", l.out)
        go(14, -1.8, 1.8); assertTrue("and is back", !l.out)
    }

    /** Houses as plain blocks: there are as many, with less to draw. */
    @Test fun buildsPlainHouses() {
        val full = TileBuild(source, Dem(source), false, 256).near(tx, ty)!!; val plain = TileBuild(source, Dem(source), false, 256, null, true).near(tx, ty)!!
        val a = plain.ready!!.solidIdx!!.limit(); val b = full.ready!!.solidIdx!!.limit()
        assertTrue("$a of $b", a in 1 until b)
    }

    /** The satellite pictures take their time, and one of them never comes: the land and the way are there long before them. */
    @Test fun showsTheLandBeforeTheSatellitePictures() {
        val gate = java.util.concurrent.CountDownLatch(1); val asked = java.util.concurrent.atomic.AtomicInteger(); val near = java.util.Collections.synchronizedSet(HashSet<String>())
        val slow = object : Source by source {
            override fun photo(z: Int, x: Int, y: Int, n: Int): IntArray? { asked.incrementAndGet(); gate.await(); if (z == 11) return null; near += "$x/$y"; return IntArray(n * n) { 0x808080 } }
        }
        val laid = java.util.concurrent.atomic.AtomicInteger(); var photo = 0f
        // The number of the setting that says a satellite picture is shown.
        val gl = java.lang.reflect.Proxy.newProxyInstance(Gl::class.java.classLoader, arrayOf(Gl::class.java)) { _, m, v ->
            if (m.name == "uniform1f" && v[0] == 77) { photo = v[1] as Float; if (photo > 0.5f) laid.incrementAndGet() }
            when (m.returnType) { java.lang.Integer.TYPE -> if (m.name == "uniformAt" && v[1] == "uPhoto") 77 else 1; java.lang.Boolean.TYPE -> true; String::class.java -> ""; else -> null }
        } as Gl
        val said = ArrayList<String>(); val w = World(gl, slow, null, { synchronized(said) { said += it } })
        w.level = 1; w.look = World.Look(true, true, false, 0xC8F560, 0xffffff, "suv"); w.size(1280, 720, 0f, 0f, 1280f, 720f); w.clock = 1_750_000_000_000L
        w.moved(World.Pose(Merc.lat((ty + 0.5) / 16_384), Merc.lon((tx + 0.5) / 16_384), 90.0, 0.0, null, 0.0))
        var t = 0.0
        fun go(until: () -> Boolean) { for (i in 0 until 600) { t += 0.05; w.frame(t); if (until()) return; Thread.sleep(10) } }
        go { w.ready && asked.get() > 0 }
        assertTrue("the land is there first: $said", w.ready); assertEquals("and no satellite picture yet", 0, laid.get())
        gate.countDown()
        go { laid.get() > 0 }
        assertTrue("then they are laid over it: $near, $said", laid.get() > 0)
        val before = asked.get(); val from = t; while (t < from + 2.0) { t += 0.05; w.frame(t); Thread.sleep(2) }
        assertTrue("one that doesn't come isn't asked for again and again: ${asked.get() - before}", asked.get() - before < 12)
        w.close(); assertEquals(emptyList<String>(), said)
    }

    @Test fun findsItsWayOnTheMap() {
        assertEquals(lat, Merc.lat(Merc.y(lat)), 1e-9); assertEquals(lon, Merc.lon(Merc.x(lon)), 1e-9)
        val l = World.Line(doubleArrayOf(lat, lat, lat + 0.01), doubleArrayOf(lon, lon + 0.01, lon + 0.01), doubleArrayOf(0.0, 491.0, 1604.0))
        val a = l.soft(491.0); val s = Merc.span(Merc.y(lat)); assertTrue("round the corner in a curve", hypot(a[0] - Merc.x(lon + 0.01), a[1] - Merc.y(lat)) * s in 0.5..5.0)
        assertEquals(90.0, Math.toDegrees(l.way(100.0, 200.0)!!), 0.1); assertEquals(0.0, Math.toDegrees(l.way(800.0, 900.0)!!), 0.1)
    }
}
