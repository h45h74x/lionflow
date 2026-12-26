package no.lionflow.app.nav

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

/** Where the car is on a route: fed with positions, it says how far along the car is, what comes next, and when it has left the route. */
class NavTracker(val r: NavRoute) {
    class Fix(val lat: Double, val lon: Double, val speed: Double?, val bearing: Double?, val accuracy: Double)

    class Progress(
        /** Metres from the start of the route, and the place on the road that is. */
        val along: Double, val seg: Int, val lat: Double, val lon: Double, val heading: Double,
        /** How far the car is from the road of the route, in metres. */
        val offM: Double,
        /** The next thing to do (its place in [NavRoute.steps], −1 when none is left) and how far it is. */
        val next: Int, val toStep: Double,
        /** The part of the trip being driven, what is left to its stop, and what is left in all. */
        val leg: Int, val toPoint: Double, val secToPoint: Double, val toEnd: Double, val secToEnd: Double,
        val offRoute: Boolean,
        /** A stop was reached just now (the car is then on the next part of the trip), or the destination. */
        val reached: NavPoint?, val arrived: Boolean,
    )

    var along = 0.0
        private set
    var leg = 0
        private set
    private var seg = 0
    private var joined = false
    private var offRow = 0
    private var wrongRow = 0
    private var stillRow = 0
    private var farRow = 0
    private var arrived = false

    private class Match(val seg: Int, val f: Double, val d: Double, val turn: Double?)

    /** The nearest place on the route among the stretches [a]..[b]. Stretches that go the other way count as further off. */
    private fun match(x: Fix, a: Int, b: Int): Match? {
        val kx = 111_320.0 * cos(Math.toRadians(x.lat)); val ky = 110_570.0
        val moving = (x.speed ?: 0.0) > 3.0 && x.bearing != null
        var best: Match? = null; var bestCost = Double.MAX_VALUE
        for (i in max(a, 0)..minOf(b, r.size - 2)) {
            val ax = (r.lon[i] - x.lon) * kx; val ay = (r.lat[i] - x.lat) * ky
            val bx = (r.lon[i + 1] - x.lon) * kx; val by = (r.lat[i + 1] - x.lat) * ky
            val vx = bx - ax; val vy = by - ay
            val l2 = vx * vx + vy * vy
            val f = if (l2 <= 1e-9) 0.0 else (-(ax * vx + ay * vy) / l2).coerceIn(0.0, 1.0)
            val px = ax + vx * f; val py = ay + vy * f
            val d = sqrt(px * px + py * py)
            if (d - 1.0 > bestCost) continue
            val turn = if (moving && l2 > 1.0) abs(NavGeo.turn(NavGeo.bearing(r.lat[i], r.lon[i], r.lat[i + 1], r.lon[i + 1]), x.bearing!!)) else null
            val cost = d + (if (turn != null && turn > 100.0) 45.0 else 0.0)
            if (cost < bestCost) { bestCost = cost; best = Match(i, f, d, turn) }
        }
        return best
    }

    private fun indexAt(metres: Double) = r.at(metres).first

    /** How far a position is from the route around where the car is (or [since] a place further back). */
    fun off(x: Fix, since: Double = along): Double = match(x, indexAt(minOf(since, along) - 80.0), indexAt(along + 2_000.0))?.d ?: Double.MAX_VALUE

    /** [since]: the place on the route the last sure position was at, when those after it were guessed (in a tunnel). */
    fun update(x: Fix, since: Double? = null): Progress {
        val speed = x.speed ?: 0.0
        val loose = max(45.0, minOf(x.accuracy * 1.5, 90.0))
        // First near where the car was (a little back, and as far on as it can have come), so a road passed twice isn't mixed up.
        val ahead = max(400.0, speed * 25.0)
        var m = match(x, indexAt(along - 80.0), indexAt(along + ahead))
        if (m == null || m.d > loose) {
            // Further on along the same part of the trip, or later parts: joined again after a detour.
            val g = match(x, indexAt(along), r.size - 2)
            if (g != null && g.d < 30.0 && (g.turn == null || g.turn < 60.0)) m = g
        }
        if ((m == null || m.d > loose) && since != null) {
            // The guess was too far on: somewhere between the last sure place and it.
            val g = match(x, indexAt(since - 80.0), indexAt(along))
            if (g != null && g.d < loose && (g.turn == null || g.turn < 60.0)) m = g
        }
        val hit = m ?: Match(seg, 0.0, Double.MAX_VALUE, null)
        val on = hit.d <= loose
        if (on) {
            joined = true; farRow = 0
            val now = r.m[hit.seg] + (r.m[hit.seg + 1] - r.m[hit.seg]) * hit.f
            // Standing still, a jittering position doesn't move the car back and forth.
            if (now > along || along - now > 25.0 || speed > 2.0) along = now
            seg = hit.seg
        }
        val wrong = on && hit.turn != null && hit.turn > 120.0
        wrongRow = if (wrong) wrongRow + 1 else 0
        offRow = if (!on && (speed > 1.5 || x.speed == null)) offRow + 1 else if (on) 0 else offRow
        // Before the car has come onto the route (a car park, a drive), only driving clearly away from it counts.
        if (!joined && hit.d > 200.0 && speed > 3.0) farRow++
        val offRoute = (joined && offRow >= 3) || wrongRow >= 5 || farRow >= 6

        // Stops and the destination.
        var reached: NavPoint? = null
        stillRow = if (speed < 1.0) stillRow + 1 else 0
        while (leg < r.points.size) {
            val end = r.m[r.ends[leg]]; val p = r.points[leg]
            val direct = NavGeo.metres(x.lat, x.lon, p.lat, p.lon)
            val last = leg == r.points.size - 1
            val here = (on && end - along < 25.0) || (direct < 70.0 && speed < 3.0) ||
                // Parked close to it: chargers often stand in a car park beside the road.
                (direct < 250.0 && stillRow >= 5 && end - along < 600.0)
            if (!here) break
            if (last) { arrived = true; break }
            reached = p; leg++; stillRow = 0; offRow = 0
        }

        val next = r.steps.indexOfFirst { s -> s.leg >= leg && (s.m > along + 2.0 || (s.turn.arrives && s.leg == leg)) }
        val (i, f) = r.at(along)
        val endI = r.ends[leg.coerceAtMost(r.ends.size - 1)]
        val secNow = r.sec[i] + (r.sec[i + 1] - r.sec[i]) * f
        return Progress(
            along, i, r.lat[i] + (r.lat[i + 1] - r.lat[i]) * f, r.lon[i] + (r.lon[i + 1] - r.lon[i]) * f, r.headingAt(along),
            if (hit.d == Double.MAX_VALUE) 0.0 else hit.d,
            next, if (next >= 0) (r.steps[next].m - along).coerceAtLeast(0.0) else 0.0,
            leg, (r.m[endI] - along).coerceAtLeast(0.0), (r.sec[endI] - secNow).coerceAtLeast(0.0),
            (r.totalM - along).coerceAtLeast(0.0), (r.totalSec - secNow).coerceAtLeast(0.0),
            offRoute, reached, arrived,
        )
    }
}

/** Decides what is said, and when: well before a turn, right before it, and what follows after it. */
class NavSpeech(private val r: NavRoute, private val words: NavWords, private val miles: Boolean, private val own: Boolean) {
    private var step = -1
    private var far = false; private var mid = false; private var near = false
    private var after: String? = null
    private var afterAt = 0.0

    /** Set when the last thing said was about a turn that is close: the notification then pops up. */
    var close = false
        private set

    private fun early(s: NavStep) = if (own || s.early.isEmpty()) words.instruction(s.turn, s.road, s.toward, s.roundaboutExit) else s.early
    private fun now(s: NavStep) = if (own || s.now.isEmpty()) words.instruction(s.turn, s.road, s.toward, s.roundaboutExit) else s.now

    /** What to say at this point, or null. */
    fun say(p: NavTracker.Progress, speed: Double): String? {
        close = false
        if (p.next < 0) return null
        val s = r.steps[p.next]
        val d = p.toStep
        if (p.next != step) {
            // The turn before was just passed: what follows it, when the next one is a good way off.
            if (step >= 0) { val done = r.steps[step]; after = done.after.takeIf { !own && it.isNotEmpty() && d > 1_200.0 }; afterAt = p.along + 40.0 }
            step = p.next
            // Announcements that would come right away are left out: the closest one that still fits is made.
            far = d < FAR * 0.8; mid = false; near = false
        }
        val v = speed.coerceIn(0.0, 45.0)
        val nearAt = (v * 6.0).coerceIn(35.0, 230.0)
        val midAt = (v * 24.0).coerceIn(180.0, 800.0)
        if (!near && d <= nearAt) { near = true; mid = true; far = true; after = null; close = true; return now(s) }
        if (!mid && d <= midAt) {
            mid = true; far = true; after = null
            if (d > nearAt + 70.0) { close = true; return words.within(d, early(s), miles) }
            return null
        }
        if (!far && v > 20.0 && d <= FAR) { far = true; after = null; return words.within(d, early(s), miles) }
        after?.let { a -> if (p.along >= afterAt) { after = null; return a } }
        return null
    }

    private companion object { const val FAR = 2_000.0 }
}
