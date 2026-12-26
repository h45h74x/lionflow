package no.lionflow.app.nav

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Where the car is when the phone can't tell, as in a tunnel: it goes on along the route from the last sure position, as
 * fast as the car drives (or drove last), until there is a sure position again.
 */
class NavCoast {
    /** The last sure place on the route, when that was (ms), and how fast it went (m/s). */
    private var sure = 0.0; private var sureAt = 0L; private var speed = 0.0
    private var on = false
    private var along = 0.0; private var at = 0L

    /** The car's own speed against the one from the satellites: some cars tell Android Auto a speed that is far off. */
    private var ratio: Double? = null

    /** The tunnels on the route, as far as they are known: from and to, in metres along it ([Double.MAX_VALUE]: the end isn't known). */
    private var tunnels: List<Pair<Double, Double>> = emptyList(); private var toldAt = Long.MIN_VALUE / 2

    fun tunnels(list: List<Pair<Double, Double>>, now: Long) {
        toldAt = now
        // Two with a short open stretch between them count as one: the satellites are hardly found again there.
        val out = ArrayList<Pair<Double, Double>>()
        for (t in list.sortedBy { it.first }) { val l = out.lastOrNull(); if (l != null && t.first - l.second < 250) out[out.size - 1] = l.first to max(l.second, t.second) else out += t }
        tunnels = out
    }
    private fun tunnel(m: Double) = tunnels.firstOrNull { m > it.first - 100 && m < it.second + 40 }

    /** The place on the route is guessed now; [since]: the last sure one. */
    val guessing: Boolean get() = on
    val since: Double get() = sure
    /** It has come as far as it may, and waits there for the satellites. */
    var waits = false; private set

    fun forget() { on = false; waits = false; beside = 0; sureAt = 0L; tunnels = emptyList(); toldAt = Long.MIN_VALUE / 2 }

    private var beside = 0
    /** A position beside the route. After a few of them the car has left it, and there is nothing to go on along. */
    fun beside() { if (++beside >= 3) { on = false; sureAt = 0L } }

    /** A sure position on the route. [car]: the speed the car itself tells, when it does. */
    fun sure(m: Double, v: Double?, car: Double?, now: Long) {
        on = false; waits = false; beside = 0; sure = m; sureAt = now; at = now; along = m; if (v != null) speed = v
        if (v != null && car != null && v > 8 && car > 2) ratio = (v / car).coerceIn(0.4, 3.0).let { r -> ratio?.let { it + (r - it) * 0.2 } ?: r }
    }

    /**
     * Whether a position is to be believed. Without satellites phones still give some: a guess from the mobile network
     * that may be kilometres off, or the last place over and over. [off]: how far from the route it is.
     */
    fun believes(x: NavTracker.Fix, satellites: Boolean, off: Double, now: Long): Boolean {
        if (sureAt == 0L || now - sureAt > MOST_MS) return true
        val inside = tunnel(if (on) along else sure) != null
        if (!satellites) return !on && !inside
        if (x.accuracy >= 60) return false
        if (!inside) return true
        // From full speed to standing still, just when the satellites are lost: the last place, told again and again.
        if (speed > 6 && (x.speed ?: 0.0) < 2 && x.accuracy > 12) return false
        return x.accuracy < 20 || off < 40
    }

    /** Where the car most likely is now, or null when there is no reason to guess. [car]: as in [sure]. [end]: not beyond this place (the next stop). */
    fun next(car: Double?, now: Long, end: Double): Double? {
        if (sureAt == 0L || now - sureAt < WAIT_MS || now - sureAt > MOST_MS) return null
        val hole = tunnel(if (on) along else sure)
        if (!on && speed < (if (hole != null) 1.5 else 5.0)) return null
        // Where the tunnels are known and this is none, the satellites are only away for a moment.
        if (hole == null && now - toldAt < 10_000 && now - sureAt > 12_000) return null
        val v = if (car != null && ratio != null) car * ratio!! else speed
        val before = along
        along += v * (now - at) / 1000.0; at = now; on = true
        // Not out of the tunnel before the satellites say so.
        val stop = min(end, hole?.second?.takeIf { it != Double.MAX_VALUE }?.let { it - 6 } ?: Double.MAX_VALUE)
        waits = along >= stop
        if (waits) along = max(before, min(along, stop))
        return along
    }

    /** How fast it goes while guessing, for the map to glide along with. */
    fun pace(car: Double?): Double = if (car != null && ratio != null) abs(car * ratio!!) else speed

    companion object {
        const val WAIT_MS = 2_000L
        /** The longest road tunnel takes about twenty minutes. */
        const val MOST_MS = 30 * 60_000L
    }
}
