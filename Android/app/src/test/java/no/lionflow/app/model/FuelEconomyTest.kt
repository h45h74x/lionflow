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

    @Test fun electricConsumptionUnits() {
        assertEquals("km", EnergyEconomy.mode("km", "per100"))
        assertEquals("kmkwh", EnergyEconomy.mode("km", "perkwh"))
        assertEquals("mi", EnergyEconomy.mode("mi", "per100"))
        assertEquals("mi", EnergyEconomy.mode("mi", "perkwh"))
        assertEquals("16.0 kWh/100 km", EnergyEconomy.format(16.0, "km"))
        assertEquals("6.7 km/kWh", EnergyEconomy.format(15.0, "kmkwh"))
        assertEquals("4.1 mi/kWh", EnergyEconomy.format(15.0, "mi"))
        assertEquals("16.0 kWh/100", EnergyEconomy.short(16.0, "km"))
        assertEquals("6.7 km/kWh", EnergyEconomy.short(15.0, "kmkwh"))
        assertNull(EnergyEconomy.value(0.0, "kmkwh"))
        assertEquals("6.7 km/kWh", EnergyEconomy.format(15.0, no.lionflow.app.data.AppSettings(energyEconomyUnit = "perkwh").energyUnit))
        assertEquals("16.0 kWh/100 km", EnergyEconomy.format(16.0, no.lionflow.app.data.AppSettings().energyUnit))
    }
}
