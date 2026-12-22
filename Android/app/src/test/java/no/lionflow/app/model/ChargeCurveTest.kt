package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The charging curve kept with each session: stored compactly, read back the same, thinned evenly. */
class ChargeCurveTest {
    private val start = 1_795_000_000_000L

    @Test fun keptWithTheSessionAndReadBack() {
        val pts = listOf(ChargePoint(start, 30.0, null), ChargePoint(start + 20 * 60_000L, 34.0, null),
            ChargePoint(start + 40 * 60_000L, 38.0, 7.2), ChargePoint(start + 220 * 60_000L, 80.0, null))
        val s = ChargeSession(start, start, start + 220 * 60_000L, 30.0, 80.0, 36.5, 7.2, "Slow", null, null, null, null, points = pts)
        assertEquals(pts, ChargeSession.fromJson(s.toJson()).points)
        // Sessions from before the curve was kept have none, and their JSON is as it was.
        val old = s.copy(points = emptyList())
        assertTrue(!old.toJson().has("pts"))
        assertEquals(emptyList<ChargePoint>(), ChargeSession.fromJson(old.toJson()).points)
    }

    @Test fun thinnedEvenlyKeepingFirstAndLast() {
        val pts = (0 until 200).map { ChargePoint(start + it * 60_000L, 20.0 + it * 0.3, 11.0) }
        val thin = ChargeLog.thinPoints(pts, 48)
        assertEquals(48, thin.size)
        assertEquals(pts.first(), thin.first())
        assertEquals(pts.last(), thin.last())
        assertTrue(thin.zipWithNext().all { (a, b) -> b.t > a.t })
        assertEquals(pts.take(10), ChargeLog.thinPoints(pts.take(10), 48))
    }
}
