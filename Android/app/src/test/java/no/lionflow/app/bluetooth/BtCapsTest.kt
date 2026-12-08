package no.lionflow.app.bluetooth

import no.lionflow.app.ui.Tab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BtCapsTest {
    private fun car(e: BtEnergy, vararg f: BtFeature) = BtCar("V", "n", e, "AA", f.toSet(), null, "p", "opel", "NO")

    @Test fun petrolCarHasNoChargingTab() {
        assertFalse(BtCaps.tabAllowed(Tab.Charging, car(BtEnergy.Petrol)))
        assertFalse(BtCaps.tabAllowed(Tab.Charging, car(BtEnergy.Diesel)))
    }
    @Test fun electricCarHasChargingTab() = assertTrue(BtCaps.tabAllowed(Tab.Charging, car(BtEnergy.Electric)))
    @Test fun hybridCarHasChargingTab() = assertTrue(BtCaps.tabAllowed(Tab.Charging, car(BtEnergy.Hybrid)))
    @Test fun climateTabOff() {
        for (e in BtEnergy.values()) assertFalse(BtCaps.tabAllowed(Tab.Climate, car(e, *BtFeature.values())))
    }
    @Test fun mapFollowsParkedPositionFeature() {
        assertFalse(BtCaps.tabAllowed(Tab.Map, car(BtEnergy.Electric)))
        assertTrue(BtCaps.tabAllowed(Tab.Map, car(BtEnergy.Petrol, BtFeature.ParkedPosition)))
    }
    @Test fun serviceFollowsServiceDue() {
        assertFalse(BtCaps.tabAllowed(Tab.Service, car(BtEnergy.Electric)))
        assertTrue(BtCaps.tabAllowed(Tab.Service, car(BtEnergy.Electric, BtFeature.ServiceDue)))
    }
    @Test fun tripsFollowsTripsFeature() {
        assertFalse(BtCaps.tabAllowed(Tab.Trips, car(BtEnergy.Electric)))
        assertTrue(BtCaps.tabAllowed(Tab.Trips, car(BtEnergy.Electric, BtFeature.Trips)))
    }
    @Test fun reportsFollowTripsFeature() {
        assertFalse(BtCaps.tabAllowed(Tab.Reports, car(BtEnergy.Electric)))
        assertTrue(BtCaps.tabAllowed(Tab.Reports, car(BtEnergy.Electric, BtFeature.Trips)))
    }
    @Test fun homeAndSettingsAlwaysOn() {
        for (t in listOf(Tab.Home, Tab.Settings)) assertTrue(BtCaps.tabAllowed(t, car(BtEnergy.Petrol)))
    }
    @Test fun fuelFollowsOdometerFuelFeature() {
        assertFalse(BtCaps.fuelAllowed(car(BtEnergy.Petrol)))
        assertTrue(BtCaps.fuelAllowed(car(BtEnergy.Petrol, BtFeature.OdometerFuel)))
    }
}
