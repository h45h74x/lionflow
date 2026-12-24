package no.lionflow.app.bluetooth

import no.lionflow.app.ui.Caps
import no.lionflow.app.ui.Tab
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class CarSourcesTest {
    private fun car(vin: String = "V1", cust: String? = "c1", f: Set<BtFeature> = setOf(BtFeature.Trips)) =
        BtCar(vin, "Golf", BtEnergy.Petrol, "AA:BB", f, cust, "p1", "peugeot", "NO")

    private val store = BtCarStore(MemoryBtStorage())
    private var signedIn = true
    private var blankFor: BtCar? = null

    @Before fun setUp() {
        CarSources.reset()
        CarSources.init(store, { "V1" }, { "c1" }, { signedIn }) { blankFor = it; JSONObject().put("blank", true) }
    }

    @After fun tearDown() = CarSources.reset()

    @Test fun selectedBluetoothCarLimitsTheApp() {
        var selected = "V1"
        CarSources.init(store, { selected }, { "c1" }, { signedIn }) { JSONObject() }
        val petrol = BtVehicles.toVehicle(car()).parseStatus(JSONObject(), null, null, false).copy(energyType = "Fuel")
        assertNull(Caps.limits())
        store.add(car()); store.add(car("V2", f = setOf(BtFeature.OdometerFuel)))
        assertFalse(Caps.climate(null)); assertFalse(Caps.lockState(null)); assertFalse(Caps.fuel(petrol))
        assertTrue(Caps.tab(Tab.Trips, null)); assertFalse(Caps.tab(Tab.Map, null))
        selected = "ONLINE"
        assertNull(Caps.limits())
        assertTrue(Caps.climate(null)); assertTrue(Caps.lockState(null)); assertTrue(Caps.fuel(petrol)); assertTrue(Caps.tab(Tab.Map, null))
        selected = "V2"
        assertFalse(Caps.climate(null)); assertTrue(Caps.fuel(petrol)); assertFalse(Caps.tab(Tab.Trips, null))
        CarSources.reset()
        assertTrue(Caps.climate(null))
    }

    @Test fun forVinNullForOnlineCar() { store.add(car()); assertNull(CarSources.forVin("ONLINE")) }
    @Test fun isBluetoothOnlyForVisibleBluetoothCar() {
        store.add(car())
        assertTrue(CarSources.isBluetooth("V1")); assertFalse(CarSources.isBluetooth("ONLINE")); assertFalse(CarSources.isBluetooth(null))
        signedIn = false; assertFalse(CarSources.isBluetooth("V1"))
    }
    @Test fun forVinNullForNullVin() { store.add(car()); assertNull(CarSources.forVin(null)) }
    @Test fun forVinNullWhenLocked() { store.add(car()); signedIn = false; assertNull(CarSources.forVin("V1")) }

    @Test fun statusJsonIsBlankBeforeFirstSync() {
        store.add(car())
        assertTrue(CarSources.selected()!!.statusJson("V1").getBoolean("blank"))
        assertEquals(car(), blankFor)
    }

    @Test fun statusJsonIsSnapshotAfterSync() {
        store.add(car()); store.saveSnapshot("V1", """{"a":1}""", null, 7)
        val s = CarSources.forVin("V1")!!
        assertEquals(1, s.statusJson("V1").getInt("a")); assertEquals(7L, s.lastSync("V1"))
    }

    @Test fun tripsParsedWhenTripsFeatureOn() {
        store.add(car()); store.saveSnapshot("V1", null, """[{"id":"t1"},{"id":"t2"}]""", 7)
        assertEquals(listOf("t1", "t2"), CarSources.forVin("V1")!!.tripsJson("V1").map { it.getString("id") })
    }

    @Test fun tripsEmptyWhenTripsFeatureOff() {
        store.add(car(f = emptySet())); store.saveSnapshot("V1", null, """[{"id":"t1"}]""", 7)
        assertTrue(CarSources.forVin("V1")!!.tripsJson("V1").isEmpty())
    }

    @Test fun lastSyncIsLatestOfSnapshotAndSeen() {
        store.add(car()); store.saveSnapshot("V1", null, null, 500)
        assertEquals(500L, CarSources.forVin("V1")!!.lastSync("V1"))
        store.markSeen("V1", 900); assertEquals(900L, CarSources.forVin("V1")!!.lastSync("V1"))
        store.markSeen("V1", 100); assertEquals(500L, CarSources.forVin("V1")!!.lastSync("V1")) // older seen time loses to the snapshot
        store.markSeen("V2", 1); assertNull(store.seenAt("V2")) // no car, nothing stored
    }

    @Test fun lastSyncNullBeforeSync() { store.add(car()); assertNull(CarSources.forVin("V1")!!.lastSync("V1")) }

    @Test fun beforeInitStoreIsEmptyAndForVinNull() {
        CarSources.reset()
        assertTrue(CarSources.store().all().isEmpty()); assertNull(CarSources.forVin("X")); assertNull(CarSources.selected())
    }
}
