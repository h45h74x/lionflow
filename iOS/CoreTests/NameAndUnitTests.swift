import XCTest
@testable import LionFlowCore

/// The car's default name follows the account's brand, and speeds follow the distance unit.
final class NameAndUnitTests: XCTestCase {
    func testTheUntouchedDefaultNameFollowsTheBrand() throws {
        let suite = "lionflow-name-test-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite); Brands.current = .peugeot }
        let store = SettingsStore(defaults)
        XCTAssertEqual(store.value.carName, "My Peugeot")
        store.update { $0.brand = "vauxhall" }
        XCTAssertEqual(store.value.carName, "My Vauxhall")
        // A name the user typed stays, whatever the brand.
        store.update { $0.carName = "Family car" }
        store.update { $0.brand = "opel" }
        XCTAssertEqual(store.value.carName, "Family car")
        // A name saved for a car before this fix is read in the brand of the account now in use.
        store.setNameFor("VIN1", "My Peugeot")
        XCTAssertEqual(store.nameFor("VIN1"), "My Opel")
        // Read in the car's own brand, a Peugeot on the account list keeps its own name while a Vauxhall account is open.
        XCTAssertEqual(store.nameFor("VIN1", .peugeot), "My Peugeot")
        // A name saved for one car is not taken over by another car.
        store.setNameFor("VIN2", "Lion")
        XCTAssertTrue(store.nameOfOtherCar("VIN3", "Lion"))
        XCTAssertFalse(store.nameOfOtherCar("VIN2", "Lion"))
        XCTAssertFalse(store.nameOfOtherCar("VIN3", "Frontera"))
        // Settings saved with the old default on a Vauxhall account are put right when the app starts.
        store.update { $0.brand = "vauxhall" }
        defaults.set(defaults.string(forKey: "settings")?.replacingOccurrences(of: "Family car", with: "My Peugeot"), forKey: "settings")
        XCTAssertEqual(SettingsStore(defaults).value.carName, "My Vauxhall")
        // On a Peugeot account nothing changes.
        XCTAssertEqual(SettingsStore.brandName("My Peugeot", .peugeot), "My Peugeot")
    }

    func testFuelEconomyPreferenceAndConversion() {
        var s = AppSettings()
        XCTAssertEqual(s.fuelEconomyUnit, "l100")
        XCTAssertEqual(FuelEconomy.format(10, s.fuelEconomyUnit), "10.0 l/100 km")
        s.fuelEconomyUnit = "mpg"
        XCTAssertEqual(AppSettings(s.toJSON()).fuelEconomyUnit, "mpg")
        XCTAssertEqual(FuelEconomy.format(10, s.fuelEconomyUnit), "28.2 MPG")
        XCTAssertEqual(FuelEconomy.format(5, s.fuelEconomyUnit), "56.5 MPG")
        XCTAssertNil(FuelEconomy.value(0, "mpg"))
        XCTAssertNil(FuelEconomy.value(-1, "mpg"))
        XCTAssertNil(FuelEconomy.value(.infinity, "mpg"))
        XCTAssertEqual(FuelEconomy.format(10, "unknown"), "10.0 l/100 km")
    }

    func testElectricConsumptionUnits() {
        var s = AppSettings()
        XCTAssertEqual(s.energyEconomyUnit, "per100")
        XCTAssertEqual(EnergyEconomy.format(16, s.energyUnit), "16.0 kWh/100 km")
        s.energyEconomyUnit = "perkwh"
        XCTAssertEqual(AppSettings(s.toJSON()).energyEconomyUnit, "perkwh")
        XCTAssertEqual(s.energyUnit, "kmkwh")
        XCTAssertEqual(EnergyEconomy.format(15, s.energyUnit), "6.7 km/kWh")
        XCTAssertEqual(EnergyEconomy.short(15, s.energyUnit), "6.7 km/kWh")
        XCTAssertEqual(EnergyEconomy.short(16, "km"), "16.0 kWh/100")
        s.distanceUnit = "mi"
        XCTAssertEqual(s.energyUnit, "mi")
        XCTAssertEqual(EnergyEconomy.format(15, s.energyUnit), "4.1 mi/kWh")
        XCTAssertNil(EnergyEconomy.value(0, "kmkwh"))
    }

    func testSpeedsFollowTheDistanceUnit() {
        var s = AppSettings()
        s.distanceUnit = "km"
        XCTAssertEqual(fmtSpeed(80, s), "80 km/h")
        s.distanceUnit = "mi"
        XCTAssertEqual(fmtSpeed(80, s), "50 mph")
        XCTAssertEqual(fmtSpeed(112.7, s), "70 mph")
    }
}
