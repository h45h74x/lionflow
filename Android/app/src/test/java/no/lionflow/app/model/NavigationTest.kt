package no.lionflow.app.model

import no.lionflow.app.nav.NavCoast
import no.lionflow.app.nav.NavStep
import no.lionflow.app.nav.NavGeo
import no.lionflow.app.nav.NavGuide
import no.lionflow.app.nav.NavParse
import no.lionflow.app.nav.NavPoint
import no.lionflow.app.nav.NavRoute
import no.lionflow.app.nav.NavSpeech
import no.lionflow.app.nav.NavTracker
import no.lionflow.app.nav.NavWords
import no.lionflow.app.nav.Turn
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guidance along a route: reading the route, following the car, what is said when, and noticing a wrong turn. */
class NavigationTest {
    private val lat0 = 59.9; private val lon0 = 10.7

    /** A place [e] metres east and [n] metres north of the start. */
    private fun at(e: Double, n: Double): Pair<Double, Double> = (lat0 + n / 110_570.0) to (lon0 + e / (111_320.0 * Math.cos(Math.toRadians(lat0))))

    /** The line through these corners (metres east, north), with a point every 20 metres. */
    private fun line(vararg c: Pair<Double, Double>): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        for (i in 0 until c.size - 1) {
            val (ax, ay) = c[i]; val (bx, by) = c[i + 1]
            val n = Math.ceil(Math.hypot(bx - ax, by - ay) / 20.0).toInt().coerceAtLeast(1)
            for (k in 0 until n) out += at(ax + (bx - ax) * k / n, ay + (by - ay) * k / n)
        }
        out += at(c.last().first, c.last().second)
        return out
    }

    private fun encode(pts: List<Pair<Double, Double>>): String {
        val sb = StringBuilder(); var pa = 0L; var po = 0L
        fun num(v: Long) { var x = if (v < 0) (v shl 1).inv() else v shl 1; while (x >= 0x20) { sb.append(((0x20L or (x and 0x1f)) + 63).toInt().toChar()); x = x shr 5 }; sb.append((x + 63).toInt().toChar()) }
        for ((la, lo) in pts) { val a = Math.round(la * 1e6); val o = Math.round(lo * 1e6); num(a - pa); num(o - po); pa = a; po = o }
        return sb.toString()
    }

    private fun json(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** North 1000 m, right 1500 m to a charger; then on 500 m, left into the last 800 m. */
    private fun route(): NavRoute {
        val a = line(0.0 to 0.0, 0.0 to 1000.0, 1500.0 to 1000.0)
        val b = line(1500.0 to 1000.0, 2000.0 to 1000.0, 2000.0 to 1800.0)
        val j = """{"trip":{"legs":[
          {"shape":${json(encode(a))},"maneuvers":[
            {"type":1,"instruction":"Drive north on First Street.","verbal_pre_transition_instruction":"Drive north on First Street.","time":80,"begin_shape_index":0,"end_shape_index":50,"street_names":["First Street"]},
            {"type":10,"instruction":"Turn right onto Second Street.","verbal_transition_alert_instruction":"Turn right onto Second Street.","verbal_pre_transition_instruction":"Turn right onto Second Street.","verbal_post_transition_instruction":"Continue for 1.5 kilometres.","time":100,"begin_shape_index":50,"end_shape_index":125,"street_names":["Second Street"],
             "lanes":[{"directions":2},{"directions":66,"valid":64,"active":64}]},
            {"type":4,"instruction":"You have arrived.","time":0,"begin_shape_index":125,"end_shape_index":125}]},
          {"shape":${json(encode(b))},"maneuvers":[
            {"type":1,"instruction":"Drive east.","time":40,"begin_shape_index":0,"end_shape_index":25},
            {"type":7,"instruction":"Second Street becomes E6.","time":0,"begin_shape_index":10,"end_shape_index":10},
            {"type":15,"instruction":"Turn left onto Third Street.","verbal_pre_transition_instruction":"Turn left onto Third Street.","time":60,"begin_shape_index":25,"end_shape_index":65,"sign":{"exit_toward_elements":[{"text":"Oslo"}]}},
            {"type":6,"instruction":"Your destination is on the left.","time":0,"begin_shape_index":65,"end_shape_index":65}]}]}}"""
        val c = at(1500.0, 1000.0); val d = at(2000.0, 1800.0)
        return NavParse.valhalla(JSONObject(j), listOf(NavPoint("Charger", c.first, c.second, true, 20), NavPoint("Home", d.first, d.second)))!!
    }

    private fun fix(e: Double, n: Double, speed: Double = 14.0, bearing: Double? = null, acc: Double = 5.0) = at(e, n).let { NavTracker.Fix(it.first, it.second, speed, bearing, acc) }

    @Test fun readsTheRoute() {
        val r = route()
        assertEquals(3800.0, r.totalM, 5.0)
        assertEquals(280.0, r.totalSec, 0.5)
        assertEquals("Drive north on First Street.", r.startText)
        // Setting off and a road that only changes its name need nothing from the driver.
        assertEquals(listOf(Turn.RIGHT, Turn.DESTINATION, Turn.LEFT, Turn.DESTINATION_LEFT), r.steps.map { it.turn })
        assertEquals(listOf(0, 0, 1, 1), r.steps.map { it.leg })
        assertEquals(1000.0, r.steps[0].m, 2.0)
        assertEquals("Second Street", r.steps[0].road)
        assertEquals("Oslo", r.steps[2].toward)
        assertEquals(listOf(0, 64), r.steps[0].lanes.map { it.take })
        assertEquals(0.0, NavGeo.turn(0.0, r.headingAt(500.0)), 1.0)
        assertEquals(90.0, r.headingAt(1500.0), 1.0)
        assertNull("one part for each stop", NavParse.valhalla(JSONObject("""{"trip":{"legs":[]}}"""), listOf(NavPoint("x", 1.0, 1.0))))
        assertNull(NavParse.valhalla(JSONObject("""{"error_code":442,"error":"No path could be found for input"}"""), emptyList()))
    }

    @Test fun followsTheCarToTheStopAndOnToTheEnd() {
        val t = NavTracker(route())
        var p = t.update(fix(3.0, 400.0, bearing = 0.0))
        assertEquals(400.0, p.along, 3.0); assertEquals(Turn.RIGHT, t.r.steps[p.next].turn); assertEquals(600.0, p.toStep, 4.0)
        assertEquals(2100.0, p.toPoint, 6.0); assertEquals(3400.0, p.toEnd, 6.0); assertFalse(p.offRoute)
        p = t.update(fix(200.0, 1004.0, bearing = 90.0))
        assertEquals("after the turn, the charger is next", Turn.DESTINATION, t.r.steps[p.next].turn)
        for (e in 300..1400 step 100) p = t.update(fix(e.toDouble(), 1000.0, bearing = 90.0))
        assertNull(p.reached); assertEquals(0, p.leg)
        // Into the car park beside the road, and parked: the stop is reached, and the way goes on.
        for (i in 0 until 6) { p = t.update(fix(1450.0, 1090.0, speed = 0.0)); if (p.reached != null) break }
        assertEquals("Charger", p.reached?.name); assertEquals(1, p.leg); assertFalse(p.arrived)
        for (e in 1500..1980 step 60) p = t.update(fix(e.toDouble(), 1000.0, bearing = 90.0))
        assertEquals(Turn.LEFT, t.r.steps[p.next].turn)
        for (n in 1050..1780 step 60) p = t.update(fix(2000.0, n.toDouble(), bearing = 0.0))
        assertFalse(p.arrived)
        p = t.update(fix(2000.0, 1790.0, speed = 3.0, bearing = 0.0))
        assertTrue(p.arrived)
    }

    @Test fun noticesAWrongTurn() {
        val t = NavTracker(route())
        t.update(fix(0.0, 900.0, bearing = 0.0))
        // Straight on where it should have turned right.
        var row = 0
        var off = false
        for (n in 1010..1300 step 15) { val p = t.update(fix(0.0, n.toDouble(), bearing = 0.0)); if (p.offRoute) { off = true; break }; row++ }
        assertTrue(off); assertTrue("within a few seconds, was $row", row in 3..8)
        // One stray position does nothing.
        val u = NavTracker(route())
        u.update(fix(0.0, 500.0, bearing = 0.0))
        assertFalse(u.update(fix(120.0, 510.0)).offRoute); assertFalse(u.update(fix(0.0, 530.0, bearing = 0.0)).offRoute)
        // Driving back the way it came.
        val w = NavTracker(route())
        w.update(fix(0.0, 700.0, bearing = 0.0))
        assertTrue((1..8).any { w.update(fix(0.0, 700.0 - it * 14, bearing = 180.0)).offRoute })
        // Standing in a car park before setting off isn't leaving the route.
        val s = NavTracker(route())
        repeat(20) { assertFalse(s.update(fix(-150.0, -60.0, speed = 0.0)).offRoute) }
    }

    @Test fun saysTheRightThingInTime() {
        val r = route(); val t = NavTracker(r); val v = NavSpeech(r, NavWords.of("en"), false, false)
        val said = ArrayList<Pair<Int, String>>()
        for (n in 0..990 step 14) v.say(t.update(fix(0.0, n.toDouble(), bearing = 0.0)), 14.0)?.let { said += n to it }
        assertEquals(2, said.size)
        assertEquals("In 350 metres, turn right onto Second Street.", said[0].second)
        assertEquals("Turn right onto Second Street.", said[1].second)
        assertTrue("just before the turn, at ${said[1].first}", said[1].first in 900..930)
        said.clear()
        for (e in 20..1400 step 14) v.say(t.update(fix(e.toDouble(), 1000.0, bearing = 90.0)), 14.0)?.let { said += e to it }
        assertEquals("what follows, once the turn is done", "Continue for 1.5 kilometres.", said.first().second)
        assertTrue(said.first().first < 120)
    }

    @Test fun roundabouts() {
        // North into a roundabout, a quarter of the way round against the clock, and out to the right; and the mirror image.
        fun ring(side: Int): NavRoute {
            val c = ArrayList<Pair<Double, Double>>()
            c += 0.0 to 0.0; c += 0.0 to 180.0
            val first = c.size
            for (deg in 0..90 step 15) { val a = Math.toRadians(deg.toDouble()); c += (side * 20 * Math.sin(a)) to (200 - 20 * Math.cos(a)) }
            val last = c.size - 1
            c += (side * 300.0) to 200.0
            val pts = c.map { at(it.first, it.second) }
            val j = """{"trip":{"legs":[{"shape":${json(encode(pts))},"maneuvers":[
                {"type":1,"instruction":"Go.","time":10,"begin_shape_index":0,"end_shape_index":$first},
                {"type":26,"instruction":"Take the 1st exit.","time":5,"begin_shape_index":$first,"end_shape_index":$last,"roundabout_exit_count":1},
                {"type":27,"instruction":"Exit onto Ring Road.","verbal_post_transition_instruction":"Continue for 300 metres.","time":20,"begin_shape_index":$last,"end_shape_index":${c.size - 1},"street_names":["Ring Road"]},
                {"type":4,"instruction":"There.","time":0,"begin_shape_index":${c.size - 1},"end_shape_index":${c.size - 1}}]}]}}"""
            return NavParse.valhalla(JSONObject(j), listOf(NavPoint("x", pts.last().first, pts.last().second)))!!
        }
        val s = ring(1).steps
        assertEquals("leaving it is part of the same step", listOf(Turn.ROUNDABOUT, Turn.DESTINATION), s.map { it.turn })
        assertEquals("Ring Road", s[0].road); assertEquals(1, s[0].roundaboutExit); assertEquals("Continue for 300 metres.", s[0].after)
        assertEquals(90.0, s[0].exitAngle.toDouble(), 6.0); assertFalse(s[0].clockwise)
        val l = ring(-1).steps[0]
        assertEquals(270.0, l.exitAngle.toDouble(), 6.0); assertTrue(l.clockwise)
    }

    @Test fun readsTheOtherRouteService() {
        val a = line(0.0 to 0.0, 0.0 to 1000.0); val b = line(0.0 to 1000.0, 1500.0 to 1000.0); val end = b.last()
        val j = """{"routes":[{"legs":[{"steps":[
            {"geometry":${json(encode(a))},"duration":70,"name":"Storgata","mode":"driving","maneuver":{"type":"depart","modifier":"right","bearing_before":0,"bearing_after":0}},
            {"geometry":${json(encode(b))},"duration":90,"name":"Havnegata","ref":"","mode":"driving","maneuver":{"type":"turn","modifier":"right","bearing_before":0,"bearing_after":90}},
            {"geometry":${json(encode(listOf(end, end)))},"duration":0,"name":"","mode":"driving","maneuver":{"type":"arrive","modifier":"left","bearing_before":90,"bearing_after":0}}]}]}]}"""
        val r = NavParse.osrm(JSONObject(j), listOf(NavPoint("x", end.first, end.second)), NavWords.of("nb"))
        assertNotNull(r); r!!
        assertEquals(2500.0, r.totalM, 4.0); assertEquals(160.0, r.totalSec, 0.5)
        assertEquals("Kjør inn på Storgata.", r.startText)
        assertEquals(listOf("Sving til høyre inn på Havnegata.", "Du er fremme. Det er på venstre side."), r.steps.map { it.text })
        assertEquals(1000.0, r.steps[0].m, 2.0)
    }

    @Test fun spokenDistances() {
        val nb = NavWords.of("nb"); val en = NavWords.of("en"); val pl = NavWords.of("pl")
        assertEquals("400 meter", nb.distance(412.0, false)); assertEquals("1,5 kilometer", nb.distance(1480.0, false)); assertEquals("2 kilometer", nb.distance(2010.0, false))
        assertEquals("1 kilometre", en.distance(1010.0, false)); assertEquals("500 feet", en.distance(150.0, true)); assertEquals("0.5 miles", en.distance(805.0, true)); assertEquals("1 mile", en.distance(1609.0, true))
        assertEquals("1 kilometr", pl.distance(1000.0, false)); assertEquals("3 kilometry", pl.distance(3000.0, false)); assertEquals("5 kilometrów", pl.distance(5000.0, false)); assertEquals("1,5 kilometra", pl.distance(1500.0, false))
        assertEquals("Om 400 meter, sving til høyre.", nb.within(400.0, "Sving til høyre.", false))
        // Every language of the app has its words, and nothing is left unfilled.
        for (l in NavWords.TAGS.keys) {
            val w = NavWords.of(l)
            assertEquals(l, w.lang)
            for (turn in Turn.entries) {
                val s = w.within(400.0, w.instruction(turn, "E6", if (turn == Turn.EXIT_RIGHT) "Oslo" else "", 2), false)
                assertFalse("$l: $s", s.contains('{')); assertTrue(s.contains("400"))
            }
        }
    }

    @Test fun keepsToThePlannedRoad() {
        // The planned road goes round by the north; the route found goes straight there.
        val plan = line(0.0 to 0.0, 0.0 to 4000.0, 8000.0 to 4000.0, 8000.0 to 0.0, 12000.0 to 0.0)
        val straight = line(0.0 to 0.0, 12000.0 to 0.0)
        val end = plan.last(); val mid = at(10000.0, 0.0)
        fun nav(pts: List<Pair<Double, Double>>): NavRoute {
            val la = DoubleArray(pts.size) { pts[it].first }; val lo = DoubleArray(pts.size) { pts[it].second }; val m = DoubleArray(pts.size)
            for (i in 1 until pts.size) m[i] = m[i - 1] + NavGeo.metres(la[i - 1], lo[i - 1], la[i], lo[i])
            return NavRoute(la, lo, m, m.copyOf(), emptyList(), listOf(NavPoint("charger", mid.first, mid.second, true), NavPoint("end", end.first, end.second)), intArrayOf(pts.size / 2, pts.size - 1), "")
        }
        val g = NavGuide.Line(DoubleArray(plan.size) { plan[it].first }, DoubleArray(plan.size) { plan[it].second })
        val via = NavGuide.through(g, nav(straight))
        assertEquals(1, via.size)
        assertEquals("on the northern road", at(4000.0, 4000.0).first, via[0].lat, 0.0005)
        assertEquals("driven eastwards there", 90.0, via[0].heading, 2.0)
        assertEquals("before the charger", 0, via[0].stopsBefore)
        assertEquals("nothing to add when it is the same road", 0, NavGuide.through(g, nav(plan)).size)
    }

    private fun fix(v: Double, acc: Double) = NavTracker.Fix(0.0, 0.0, v, 0.0, acc)

    /** Through a tunnel from 1000 to 4000 m: along the route as fast as the car drove, not out of it before the satellites say so. */
    @Test fun goesOnThroughATunnel() {
        val c = NavCoast(); var t = 100_000L
        c.tunnels(listOf(1_000.0 to 2_400.0, 2_500.0 to 4_000.0), t); c.sure(960.0, 20.0, null, t)
        assertEquals("not at once", null, c.next(null, t + 1_000, 9_000.0))
        // The last place told again, and the mobile network's guess, are not believed.
        assertTrue(!c.believes(fix(0.0, 30.0), true, 5.0, t + 1_500)); assertTrue(!c.believes(fix(0.0, 900.0), false, 700.0, t + 20_000))
        var at = 0.0
        for (i in 2..61) at = c.next(null, t + i * 1_000L, 9_000.0)!!
        assertEquals(960.0 + 61 * 20, at, 1.0); assertTrue(c.guessing); assertEquals(960.0, c.since, 0.0)
        for (i in 62..400) at = c.next(null, t + i * 1_000L, 9_000.0)!!
        assertEquals("waits at the end of the tunnel", 3_994.0, at, 0.1)
        assertTrue("a good position ends it", c.believes(fix(20.0, 15.0), true, 8.0, t + 401_000)); c.sure(4_050.0, 20.0, null, t + 401_000); assertTrue(!c.guessing)
    }

    /** The car's own speed is used where it tells one, set right by what the satellites said before the tunnel. */
    @Test fun usesTheCarsOwnSpeedInATunnel() {
        val c = NavCoast(); var t = 0L; var m = 0.0
        for (i in 1..30) { t += 1_000; m += 20; c.sure(m, 20.0, 10.0, t) }
        c.tunnels(listOf(610.0 to Double.MAX_VALUE), t)
        var at = 0.0; for (i in 1..10) { t += 1_000; c.next(5.0, t, 9_000.0)?.let { at = it } }
        assertEquals("half the speed: a queue", m + 100, at, 5.0)
        val still = at; for (i in 1..10) { t += 1_000; at = c.next(0.0, t, 9_000.0)!! }
        assertEquals("stands still", still, at, 0.1)
    }

    @Test fun guessesOnlyForAMomentOutsideTunnels() {
        val c = NavCoast(); c.tunnels(listOf(5_000.0 to 6_000.0), 1_000); c.sure(500.0, 15.0, null, 1_000)
        assertTrue(c.next(null, 4_000, 9_000.0) != null); c.tunnels(listOf(5_000.0 to 6_000.0), 14_000); assertEquals(null, c.next(null, 14_500, 9_000.0))
        val slow = NavCoast(); slow.sure(500.0, 3.0, null, 1_000); assertEquals("a car park", null, slow.next(null, 5_000, 9_000.0))
        val stop = NavCoast(); stop.sure(500.0, 20.0, null, 1_000); assertEquals("not past the next stop", 600.0, stop.next(null, 60_000, 600.0)!!, 0.1)
        for (i in 0..2) stop.beside(); assertEquals("it has left the route", null, stop.next(null, 61_000, 600.0))
    }

    /** The guess was 900 m too far on: found again further back. */
    @Test fun isFoundAgainBehindTheGuess() {
        val n = 100; val la = DoubleArray(n) { 60.0 + it * 0.001 }; val lo = DoubleArray(n) { 10.0 }; val m = DoubleArray(n) { it * 111.19 }
        val r = NavRoute(la, lo, m, DoubleArray(n) { m[it] / 20 }, listOf(NavStep(Turn.DESTINATION, n - 1, m[n - 1], 0, "", "", "", "")), listOf(NavPoint("x", la[n - 1], 10.0)), intArrayOf(n - 1), "")
        val t = NavTracker(r); t.update(NavTracker.Fix(60.010, 10.0, 20.0, 0.0, 5.0)); for (i in 11..40) t.update(NavTracker.Fix(60.0 + i * 0.001, 10.0, 20.0, 0.0, 10.0))
        val x = NavTracker.Fix(60.032, 10.0, 20.0, 0.0, 10.0)
        assertTrue(t.off(x, 10 * 111.0) < 5); val p = t.update(x, 10 * 111.0)
        assertEquals(32 * 111.19, p.along, 5.0); assertTrue(!p.offRoute)
    }
}
