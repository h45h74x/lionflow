package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FuelEconomyTest {
    @Test fun metricDefault() {
        assertEquals("10.3 l/100 km", FuelEconomy.format(10.3, "l100"))
        assertEquals("10.3 l/100 km", FuelEconomy.format(10.3, "unknown"))
    }

    @Test fun imperialMpg() {
        assertEquals("27.4 MPG", FuelEconomy.format(10.3, "mpg"))
        assertEquals("40.4 MPG", FuelEconomy.format(7.0, "mpg"))
        assertEquals(56.496, FuelEconomy.value(5.0, "mpg")!!, 0.001)
    }

    @Test fun invalidOrZeroConsumption() {
        assertNull(FuelEconomy.value(0.0, "mpg"))
        assertNull(FuelEconomy.value(Double.NaN, "mpg"))
        assertNull(FuelEconomy.value(-1.0, "l100"))
        assertEquals("0.0 l/100 km", FuelEconomy.format(0.0, "l100"))
    }
}
