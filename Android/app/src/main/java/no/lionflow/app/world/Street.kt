package no.lionflow.app.world

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * A place on the middle of a road. [x] and [y] are on the flat map (0–1), [dx] and [dy] the way it runs there (east and
 * north, one metre long).
 */
class Road(val id: Long, val x: Double, val y: Double, val dx: Double, val dy: Double, /** Metres to it from the place asked about. */ val d: Double,
    /** 1 when it is only driven that way, −1 only the other way, 0 both ways. */ val one: Int, /** From the middle to where one drives, in metres. */ val lane: Double, /** Two lanes or more the same way. */ val wide: Boolean,
    /** A drive or a car park, where there most likely is a real road too. */ val small: Boolean, /** Metres past the end of it. */ val past: Double,
    /** In a tunnel: metres to where it comes out into the open ([FAR]: not known). */ val mouth: Double = FAR, /** In a tunnel that is no more than a passage under something. */ val short: Boolean = false, /** In a tunnel: half the width of the road. */ val half: Double = 0.0) {
    /** It is a tunnel. */
    val under: Boolean get() = under(id)
    /** How far the way [head] is from the way one may drive here (0 to π). */
    fun off(head: Double): Double { var a = sin(head) * dx + cos(head) * dy; if (one != 0) a *= one else a = abs(a); return acos(a.coerceIn(-1.0, 1.0)) }
    /** Which way along it [head] goes: 1 or −1. */
    fun way(head: Double) = if (one != 0) one else if (sin(head) * dx + cos(head) * dy >= 0) 1 else -1

    companion object {
        const val FAR = 1e9
        /** Set in the number of a road that is a tunnel. */
        const val UNDER = 1L shl 19
        fun under(id: Long) = id != Street.NONE && id and UNDER != 0L
    }
}

/**
 * Which road the car is on, when there is no route to tell. The phone's position is easily ten metres wrong, so the
 * nearest road is often not the right one: every road close by is weighed by how far off it is, whether it runs the way
 * the car drives, and whether the car could have come there from the road it was on. Into a tunnel and out of it one only
 * comes through its mouth, so a street over a tunnel is not taken for the tunnel, nor the other way round.
 */
class Street(private val near: (x: Double, y: Double, r: Double) -> List<Road>, private val on: (id: Long, x: Double, y: Double, head: Double?) -> Road?) {
    private class Guess(val id: Long, val x: Double, val y: Double, var cost: Double)
    private var all: List<Guess> = emptyList(); private var at = 0.0
    /** The road the car is on now, or [NONE]. */
    var id = NONE; private set

    fun forget() { all = emptyList(); id = NONE }

    /** A new position: [head] is the way the car drives when that is known, [wrong] how many metres wrong the position may be, [metres] the width of the map. */
    fun fix(x: Double, y: Double, head: Double?, speed: Double, wrong: Double, now: Double, metres: Double) {
        if (now - at > 6 || now < at - 3) all = emptyList()
        at = now
        val s = (wrong * 0.8).coerceIn(5.0, 14.0); val turn = Math.toRadians(if (speed > 8) 20.0 else if (speed > 3) 28.0 else 45.0)
        val got = ArrayList<Guess>()
        fun from(cost: (Guess) -> Double) = if (all.isEmpty()) 0.0 else all.minOf { it.cost + cost(it) }
        for (r in near(x, y, 40.0)) {
            var e = r.d * r.d / (2 * s * s) + (if (r.small) 0.8 else 0.0)
            if (head != null) { val a = r.off(head); e += min(a * a / (2 * turn * turn), if (r.one != 0) 14.0 else 9.0) }
            if (all.isEmpty() && r.under) e += 3.0
            got += Guess(r.id, r.x, r.y, e + from { g ->
                val wall = if (r.under && !Road.under(g.id)) !gate(r.id, g.x, g.y) else if (!r.under && Road.under(g.id)) !gate(g.id, g.x, g.y) && !gate(g.id, x, y) else false
                (if (g.id == r.id) 0.0 else if (g.id == NONE) 1.5 else 1.0 + 0.35 * min(20.0, on(r.id, g.x, g.y, null)?.d ?: 20.0)) + (if (wall) WALL else 0.0)
            })
        }
        // Or on none of them: a car park or a yard that isn't on the map.
        got += Guess(NONE, x, y, (if (speed > 3) 5.0 else 3.2) + from { g -> if (g.id == NONE) 0.0 else if (Road.under(g.id) && !gate(g.id, g.x, g.y) && !gate(g.id, x, y)) 1.5 + WALL else 1.5 })
        val least = got.minOf { it.cost }; got.forEach { it.cost -= least }
        all = got.sortedBy { it.cost }.take(12)
        if ((all.firstOrNull { it.id == id }?.cost ?: 9.0) > 0.4) id = all[0].id
    }

    /** Where on its road the car is when the position says [x], [y]; or null when it is on none. */
    fun place(x: Double, y: Double, head: Double?): Road? {
        if (id == NONE) return null
        val r = on(id, x, y, head) ?: return null
        if (r.past < 1.0 || head == null) return r
        // Past the end of this piece of road: on along the one that goes on from it.
        return next(r, x, y, head) ?: r
    }

    /** Close enough to where the tunnel [id] comes out to go in or out there. */
    private fun gate(id: Long, x: Double, y: Double) = (on(id, x, y, null)?.mouth ?: Road.FAR) < 60

    /** The road that goes on where [r] ends. */
    private fun next(r: Road, x: Double, y: Double, head: Double) =
        near(x, y, 16.0).filter { it.id != r.id && it.past < 1.0 && it.off(head) < 0.6 && (it.under == r.under || (if (it.under) it.mouth else r.mouth) < 25) }.minByOrNull { it.d + it.off(head) * 9 }

    // ---------------- without satellites ----------------

    /** Where one comes to, the way one drives there, and the metres that were left when there was no more road ([open]: as it came out of the tunnel, and not only because the map isn't there yet). */
    class Gone(val road: Road, val head: Double, val left: Double, val open: Boolean)

    /** [m] metres on along the road from [from]. Out of a tunnel only when there is another one soon after. [metres]: the width of the map. [back]: the other way, with the car still facing [head]. */
    fun along(from: Road, head: Double, m: Double, metres: Double, back: Boolean = false): Gone {
        var r = from; var h = head; var left = m
        while (left > 1e-3) {
            val d = min(left, 6.0); val s = if (back) -r.way(h) else r.way(h); val x = r.x + r.dx * s * d / metres; val y = r.y - r.dy * s * d / metres
            var q = on(r.id, x, y, h) ?: return Gone(r, h, left, false)
            if (q.past > 0.3) {
                val n = next(q, x, y, h)
                if (n == null) return Gone(r, h, left, !r.under || q.mouth < 25)
                if (r.under && !n.under && !leads(n, h, 250.0, metres)) return Gone(r, h, left, true)
                q = n
            }
            r = q; val w = r.way(h); h = atan2(r.dx * w, r.dy * w); left -= d
        }
        return Gone(r, h, 0.0, false)
    }

    /** Whether the road from [from] goes into a tunnel within [m] metres. */
    fun leads(from: Road, head: Double, m: Double, metres: Double): Boolean {
        var r = from; var h = head; var gone = 0.0
        while (gone < m) { if (r.under) return true; val g = along(r, h, 6.0, metres); if (g.left > 0) return false; r = g.road; h = g.head; gone += 6 }
        return r.under
    }

    /** The car is most likely at [r] now, as worked out without satellites. */
    fun guessed(r: Road, now: Double) { id = r.id; all = listOf(Guess(r.id, r.x, r.y, 0.0)); at = now }

    companion object { const val NONE = -1L
        /** How unlikely it is to go through the wall of a tunnel. */
        private const val WALL = 9.0 }
}

/**
 * Which lane, where there is more than one the same way. The position is more metres wrong than a lane is wide, but it is
 * wrong by about the same from one second to the next: a car that moves over to the next lane is seen as a step to the
 * side. So the slow lane (at the kerb) is taken to be the right one until the car is seen to move over.
 */
class Lanes {
    /** One explanation of what is seen: the car is in this place, and the position is [b] metres wrong sideways (give or take the root of [p]). */
    private class Way(var cost: Double, var b: Double, var p: Double)
    /** In the slow lane, on its way between them, and in the fast one. */
    private var all = emptyList<Way>(); private var at = -1e9
    /** Out in the overtaking lane. */
    var out = false; private set

    fun forget() { at = -1e9; out = false }

    /** [off]: metres from the middle of the road towards the slow lane, as the position says. */
    fun fix(off: Double, speed: Double, wrong: Double, now: Double) {
        if (wrong > 6.5 || speed < 8) return
        if (now - at > 8 || now < at) { val v = max(9.0, wrong * wrong); all = listOf(Way(0.0, 0.0, v), Way(3.0, 0.0, v), Way(2.0, 0.0, v)); out = false }
        val dt = (now - at).coerceIn(0.2, 3.0); at = now
        all = listOf(0, 1, 2).map { i ->
            var from = 0; var cost = 1e9
            for (k in 0..2) { val c = all[k].cost + (if (k == i) (if (i == 1) 0.7 else if (i == 2) 0.04 else 0.0) * dt else if (k == 1) 0.4 else if (i == 1) LEAVE else 9.0); if (c < cost) { cost = c; from = k } }
            val w = Way(cost, all[from].b, all[from].p + DRIFT * dt); val d = off - (1 - i) * HALF - w.b; val s = w.p + NOISE
            w.cost += min(d * d / (2 * s), 12.0) + ln(s) / 2; val k = w.p / s; w.b += k * d; w.p *= 1 - k; w
        }
        val least = all.minOf { it.cost }; all.forEach { it.cost = min(it.cost - least, 9.0) }
        if (out && all[0].cost < all[2].cost - 0.5) out = false else if (!out && all[2].cost < all[0].cost - 2.0) out = true
    }

    private companion object { const val HALF = 1.8; const val LEAVE = 4.0; const val DRIFT = 0.10; const val NOISE = 0.35 }
}

/** Whether one drives on the left at a place. In Europe the place itself says it, also right after a ferry or the Channel Tunnel; elsewhere the [country] does. */
fun leftHand(lat: Double, lon: Double, country: String?): Boolean {
    if (lat in 34.4..72.0 && lon in -25.0..32.0) {
        // Great Britain and Ireland, with the Channel between them and France; the Channel Islands; Malta.
        val shore = if (lon < -1.0) 49.8 else if (lon < 0.6) 49.8 + (lon + 1.0) * 0.375 else 50.4 + (lon - 0.6) * 0.706
        return lat in shore..61.0 && lon in -11.0..2.0 || lat in 49.1..49.8 && lon in -2.75..-1.95 || lat in 35.7..36.2 && lon in 14.1..14.7
    }
    return country in LEFT
}
private val LEFT = setOf("GB", "IE", "CY", "AU", "NZ", "JP", "IN", "PK", "LK", "BD", "NP", "TH", "MY", "SG", "HK", "ID", "ZA", "KE", "TZ", "UG", "NA", "BW", "ZW", "ZM", "MZ", "MW", "MU", "JM", "TT", "BB")
