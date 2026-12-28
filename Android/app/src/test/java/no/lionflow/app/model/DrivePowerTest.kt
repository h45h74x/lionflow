package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin

/** The power worked out for the gauge on the driver's display (DrivePower). */
class DrivePowerTest {
    /** An E-5008 of 2.35 tonnes. */
    private fun meter() = DrivePower().apply { car("Electric", 76.0) }
    private fun hPa(h: Double) = 1013.25 * (1 - h / 44_330.0).pow(1 / 0.190295)

    /** Drives [sec] seconds from [t0]; returns the power at the end and the biggest seen in the last half. */
    private fun drive(p: DrivePower, t0: Long, sec: Int, car: Boolean = true, scale: Double = 1.0, grade: Double = 0.0, barometer: Boolean = false, v: (Double) -> Double): Double {
        var h = 50.0; var last = 0.0
        for (i in 0..sec * 10) {
            val s = i / 10.0; val t = t0 + i * 100L
            h += v(s) * grade * 0.1
            if (car && i % 2 == 0) p.carSpeed(v(s) * scale, t)
            if (barometer && i % 2 == 0) p.pressure(hPa(h + 0.1 * sin(i * 1.7)), t)
            if (i % 10 == 0) p.gps(v(s), if (barometer) null else h, t)
            last = p.kw(t) ?: Double.NaN
        }
        return last
    }

    @Test fun steadyDriving() {
        // An E-5008 at 80 km/h on the flat uses some 15 kWh for 100 km: 12 kW.
        assertEquals(12.0, drive(meter(), 0, 10) { 80 / 3.6 }, 3.0)
        assertEquals(27.0, drive(meter(), 0, 10) { 120 / 3.6 }, 6.0)
        assertEquals(0.0, drive(meter(), 0, 10) { 0.0 }, 0.0)
        // With the phone's GPS alone as well.
        assertEquals(12.0, drive(meter(), 0, 10, car = false) { 80 / 3.6 }, 3.0)
    }

    @Test fun pullingAwayAndSlowingDown() {
        val p = meter()
        assertTrue("2 m/s² at 50 km/h is a lot of power", p.place(drive(p, 0, 7) { 2.0 * it }) > 1.0)
        val q = meter()
        val kw = drive(q, 0, 6) { 20 - 1.5 * it }
        assertTrue("slowing down charges: $kw", kw < -15 && q.place(kw) in -1.0..-0.15)
        assertTrue("and with GPS alone", drive(meter(), 0, 6, car = false) { 20 - 1.5 * it } < -15)
    }

    @Test fun hills() {
        // 60 km/h with 6 % up and down, 2.35 tonnes: some 26 kW more, or most of 23 kW back.
        val flat = drive(meter(), 0, 15) { 60 / 3.6 }
        val up = drive(meter(), 0, 15, grade = 0.06, barometer = true) { 60 / 3.6 }
        val down = drive(meter(), 0, 15, grade = -0.06, barometer = true) { 60 / 3.6 }
        assertEquals(flat + 26, up, 4.0)
        assertTrue("downhill charges: $down", down < -5)
        assertEquals("without a barometer too", flat + 26, drive(meter(), 0, 25, grade = 0.06) { 60 / 3.6 }, 4.0)
    }

    @Test fun aCarThatTellsHalfItsSpeed() {
        assertEquals(12.0, drive(meter(), 0, 15, scale = 0.5) { 80 / 3.6 }, 3.0)
        val p = meter(); drive(p, 0, 15, scale = 0.5) { 80 / 3.6 }
        val kw = drive(p, 15_100, 4, scale = 0.5) { 80 / 3.6 - 2 * it }
        assertTrue("slowing down after that: $kw", kw < -30)
    }

    @Test fun nothingToGoBy() {
        val p = meter()
        assertNull(p.kw(0))
        drive(p, 0, 5) { 10.0 }
        assertNull("the car has gone quiet", p.kw(20_000))
    }

    @Test fun theGauge() {
        val p = meter()
        assertEquals(0.0, p.place(0.0), 0.0); assertEquals(-1.0, p.place(-500.0), 0.0); assertEquals(2.0, p.place(500.0), 0.0)
        assertEquals(1.0, p.place(p.top * DrivePower.ECO), 1e-9)
        var was = -2.0
        for (kw in -90..170) { val at = p.place(kw.toDouble()); assertTrue(at >= was && (was < -1.5 || abs(at - was) < 0.05)); was = at }
        val small = DrivePower().apply { car("Electric", 46.0) }
        assertTrue("a small car has a smaller scale", small.top < p.top)
    }

    @Test fun aTestDriveInAParkedCar() {
        val p = meter()
        for (i in 0..100) { val t = 10_000L + i * 50; if (i % 10 == 0) p.carSpeed(0.0, t); p.pretend(80 / 3.6, t) }
        assertEquals(12.0, p.kw(15_000)!!, 3.0)
    }
}
