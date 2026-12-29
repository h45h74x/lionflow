import XCTest
@testable import LionFlowCore

/// The app's state machine, run the way the screens run it: start, demo mode, commands, trips, settings. No phone
/// and no network: the weather, chargers and addresses are stand-ins.
final class AppModelTests: XCTestCase {
    private var suite = ""
    private var realSession: URLSession?
    private var services: AppServices?
    private var dir = URL(fileURLWithPath: NSTemporaryDirectory())

    override func setUp() {
        super.setUp()
        suite = "lionflow-tests-" + UUID().uuidString
        dir = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent(suite)
        try? FileManager.default.createDirectory(at: dir.appendingPathComponent("cache"), withIntermediateDirectories: true)
        try? FileManager.default.createDirectory(at: dir.appendingPathComponent("files"), withIntermediateDirectories: true)
        Demo.clock = { nowMillis() }
        ChargeLog.clock = { nowMillis() }
        ChargePower.clock = { nowMillis() }
        L10n.setPreference("en")
        let configs = ParityTestCase.assets.appendingPathComponent("stellantis_configs.json")
        if let text = try? String(contentsOf: configs, encoding: .utf8) { try? StellantisConfig.setText(text) }
    }

    override func tearDown() {
        // The sample car is one for the whole app, and remembers what was done to it: put it back as it was, so the
        // tests that compare it with Android's start from a fresh one.
        Demo.choose(MemoryStore(), "electric")
        Demo.reset()
        Demo.apply("", [
            Program(slot: 1, days: ["Mon", "Tue", "Wed", "Thu", "Fri"], hour: 7, minute: 15, enabled: true),
            Program(slot: 2, days: ["Sat"], hour: 9, minute: 0, enabled: false),
            Program(slot: 3, days: [], hour: 0, minute: 0, enabled: false),
            Program(slot: 4, days: [], hour: 0, minute: 0, enabled: false),
        ])
        if let real = realSession { Http.session = real; realSession = nil; FakeServer.reset() }
        ChargeLog.exitDemo()
        ChargeLog.onChange = nil
        ChargeLog.addressLookup = nil
        ChargeLog.savedChargers = { nil }
        UserDefaults().removePersistentDomain(forName: suite)
        try? FileManager.default.removeItem(at: dir)
        Brands.current = .peugeot
        super.tearDown()
    }

    private final class Counter: @unchecked Sendable {
        private let lock = NSLock()
        private var n = 0
        func add() { lock.lock(); n += 1; lock.unlock() }
        var value: Int { lock.lock(); defer { lock.unlock() }; return n }
    }

    @MainActor private func makeServices() -> AppServices {
        let s = AppServices(defaults: UserDefaults(suiteName: suite)!, secrets: MemorySecrets(), log: MemoryStore(), demo: MemoryStore(),
                            demoLog: MemoryStore(), cacheDir: dir.appendingPathComponent("cache"), filesDir: dir.appendingPathComponent("files"))
        s.weather = { _, _ in throw AppError("offline") }
        s.chargersNear = { _, _ in [] }
        s.address = { _, _ in nil }
        return s
    }

    @MainActor private func makeModel(_ services: AppServices? = nil) -> AppModel {
        let m = AppModel(services ?? makeServices())
        m.demoCommandNanos = 0
        return m
    }

    @MainActor private func until(_ what: String, _ done: () -> Bool) async {
        for _ in 0..<500 {
            if done() { return }
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTFail("Timed out waiting for: \(what)")
    }

    // MARK: Switching cars

    private let carA = Vehicle(id: "id-a", vin: "VR3TESTCAR000000A", motorization: "Thermal", brand: "Opel", pictureUrl: nil, maintenanceHref: nil)
    private let carB = Vehicle(id: "id-b", vin: "VR3TESTCAR000000B", motorization: "Thermal", brand: "Opel", pictureUrl: nil, maintenanceHref: nil)
    private let statusA = "/vehicles/id-a/status", statusB = "/vehicles/id-b/status"
    private let tripsA = "/vehicles/id-a/trips", tripsB = "/vehicles/id-b/trips"

    private func answerStatus(_ path: String, km: Int, code: Int = 200) {
        FakeServer.answer(path, "{\"odometer\": {\"mileage\": \(km)}, \"energies\": [{\"type\": \"Fuel\", \"level\": 50}], \"lastPosition\": {\"geometry\": {\"coordinates\": [1, 2]}}}", code: code)
    }

    private func answerTrips(_ path: String, _ id: String, code: Int = 200) {
        FakeServer.answer(path, "{\"_embedded\": {\"trips\": [{\"id\": \"\(id)\", \"startedAt\": \"2026-01-01T10:00:00Z\", \"distance\": 5}]}}", code: code)
    }

    /// Time for replies that were let go to reach the screen, before checking that they changed nothing.
    private func settle() async { try? await Task.sleep(nanoseconds: 300_000_000) }

    /// Signed in with two cars, the first one's status and trips on screen. The security code keeps the app from
    /// reading on its own.
    @MainActor private func onCarA() async -> AppModel {
        FakeServer.reset()
        realSession = Http.session
        Http.session = FakeServer.session()
        answerStatus(statusA, km: 111)
        answerStatus(statusB, km: 222)
        answerTrips(tripsA, "trip-a")
        answerTrips(tripsB, "trip-b")
        let s = makeServices()
        s.secure.put(StellantisApi.kRefresh, "refresh-token")
        s.secure.put(StellantisApi.kAccess, "access-token")
        s.secure.put(StellantisApi.kExpires, String(nowMillis() + 3_600_000))
        s.secure.put(StellantisApi.kVehicles, JSONArray([carA, carB].map { $0.toJson() }).toString())
        s.secure.put(RemoteControl.kPin, "1234")
        s.secure.put(RemoteControl.kOtp, "{}") // remote control is set up; the tests answer for the car
        services = s
        let m = makeModel(s)
        m.refreshSoonMillis = []
        m.refresh()
        let kept = dir.appendingPathComponent("files/last_status_\(carA.vin).json").path
        await until("car A") {
            m.ui.status?.odometerKm == 111 && m.ui.trips.map { $0.id } == ["trip-a"] && !m.ui.tripsLoading
                && FileManager.default.fileExists(atPath: kept)
        }
        return m
    }

    @MainActor func testTheOtherCarsTripsLeaveTheScreenAtOnce() async {
        let m = await onCarA()
        m.selectVehicle(carB)
        XCTAssertTrue(m.ui.trips.isEmpty)
        await until("B's trips") { m.ui.trips.map { $0.id } == ["trip-b"] }
    }

    @MainActor func testTheNewCarDoesNotInheritNoTripsFound() async {
        let m = await onCarA()
        FakeServer.answer(tripsA, "{}", code: 404)
        m.loadTrips()
        await until("no trips found for A") { m.tripsNone }
        m.selectVehicle(carB)
        XCTAssertFalse(m.tripsNone)
    }

    @MainActor func testTripsStillLoadingForTheOtherCarAreNotShown() async {
        let m = await onCarA()
        FakeServer.hold(tripsA)
        m.loadTrips()
        await until("A's trips asked") { FakeServer.waiting(tripsA) > 0 }
        FakeServer.hold(tripsB)
        m.selectVehicle(carB)
        await until("B's trips asked") { FakeServer.waiting(tripsB) > 0 }
        FakeServer.release(tripsA)
        await settle()
        XCTAssertTrue(m.ui.trips.isEmpty)
        XCTAssertTrue(m.ui.tripsLoading, "B's trips are still being read")
        FakeServer.release(tripsB)
        await until("B's trips") { m.ui.trips.map { $0.id } == ["trip-b"] && !m.ui.tripsLoading }
    }

    @MainActor func testAFailureForTheOtherCarsTripsSaysNothing() async {
        let m = await onCarA()
        answerTrips(tripsA, "trip-a", code: 500)
        FakeServer.hold(tripsA)
        m.loadTrips()
        await until("A's trips asked") { FakeServer.waiting(tripsA) > 0 }
        m.selectVehicle(carB)
        await until("B's trips") { m.ui.trips.map { $0.id } == ["trip-b"] }
        FakeServer.release(tripsA)
        await settle()
        XCTAssertNil(m.ui.message)
        XCTAssertEqual(m.ui.trips.map { $0.id }, ["trip-b"])
    }

    @MainActor func testLoadingEndsWhenReloadingTheCarsDropsTheOneBeingRead() async {
        let m = await onCarA()
        answerTrips(tripsA, "late")
        FakeServer.hold(tripsA)
        m.loadTrips()
        await until("A's trips asked") { FakeServer.waiting(tripsA) > 0 }
        FakeServer.answer("/user/vehicles?", "{\"_embedded\": {\"vehicles\": [{\"id\": \"id-b\", \"vin\": \"\(carB.vin)\", \"motorization\": \"Thermal\", \"brand\": \"Opel\"}]}}")
        m.reloadVehicles()
        await until("car B") { m.ui.vehicle?.vin == carB.vin }
        FakeServer.release(tripsA)
        await until("loading ends") { !m.ui.tripsLoading }
        XCTAssertFalse(m.ui.trips.contains { $0.id == "late" })
    }

    @MainActor func testTheNewCarIsReadWhileTheOtherCarsRefreshRuns() async {
        let m = await onCarA()
        FakeServer.hold(statusA)
        m.refresh()
        await until("A's status asked") { FakeServer.waiting(statusA) > 0 }
        m.selectVehicle(carB)
        await until("B's status") { m.ui.status?.odometerKm == 222 }
        FakeServer.release(statusA)
        await settle()
        XCTAssertEqual(m.ui.status?.odometerKm, 222)
    }

    /// The other car's refresh ends while the new car's still runs: it must not end that one or report its own error.
    @MainActor func testTheOtherCarsFailedRefreshLeavesTheNewOneAlone() async {
        let m = await onCarA()
        answerStatus(statusA, km: 111, code: 500)
        FakeServer.hold(statusA)
        m.refresh()
        await until("A's status asked") { FakeServer.waiting(statusA) > 0 }
        FakeServer.hold(statusB)
        m.selectVehicle(carB)
        await until("B's status asked") { FakeServer.waiting(statusB) > 0 }
        FakeServer.release(statusA)
        await settle()
        XCTAssertNil(m.ui.message)
        XCTAssertTrue(m.ui.refreshing, "B is still being read")
        FakeServer.release(statusB)
        await until("B's status") { m.ui.status?.odometerKm == 222 }
    }

    /// "No car" for the first car makes the app show its last data: not on the new car's screen.
    @MainActor func testTheOtherCarsLastStatusIsNotShownForTheNewCar() async {
        let m = await onCarA()
        FakeServer.answer(statusA, "{}", code: 404)
        FakeServer.hold(statusA)
        m.refresh()
        await until("A's status asked") { FakeServer.waiting(statusA) > 0 }
        m.selectVehicle(carB)
        await until("B's status") { m.ui.status?.odometerKm == 222 }
        FakeServer.release(statusA)
        await settle()
        XCTAssertEqual(m.ui.status?.odometerKm, 222)
        XCTAssertFalse(m.ui.carUnreachable)
    }

    @MainActor func testAnExpiredSignInSeenByTheOtherCarsRefreshIsLeftToTheNewOne() async {
        let m = await onCarA()
        answerStatus(statusA, km: 111, code: 401)
        FakeServer.answer("grant_type=refresh_token", "{\"error\": \"invalid_grant\", \"error_description\": \"invalid_grant\"}", code: 400)
        FakeServer.hold(statusA)
        m.refresh()
        await until("A's status asked") { FakeServer.waiting(statusA) > 0 }
        m.selectVehicle(carB)
        await until("B's status") { m.ui.status?.odometerKm == 222 }
        FakeServer.release(statusA)
        await until("the sign-in renewal") { FakeServer.asked.contains { $0.contains("grant_type=refresh_token") } }
        await settle()
        XCTAssertEqual(m.ui.phase, .locked)
        XCTAssertEqual(m.ui.vehicle?.vin, carB.vin)
    }

    /// Back to the first car while its first reads still hang: the newer answers stay.
    @MainActor func testOlderReadsOfTheSameCarChangeNothing() async {
        let m = await onCarA()
        FakeServer.hold(statusA, first: 1)
        FakeServer.hold(tripsA, first: 1)
        m.refresh()
        m.loadTrips()
        await until("A's reads asked") { FakeServer.waiting(statusA) > 0 && FakeServer.waiting(tripsA) > 0 }
        m.selectVehicle(carB)
        await until("B's status") { m.ui.status?.odometerKm == 222 }
        answerStatus(statusA, km: 333)
        answerTrips(tripsA, "trip-new")
        m.selectVehicle(carA)
        await until("A again") { m.ui.status?.odometerKm == 333 && m.ui.trips.map { $0.id } == ["trip-new"] }
        FakeServer.release(statusA)
        FakeServer.release(tripsA)
        await settle()
        XCTAssertEqual(m.ui.status?.odometerKm, 333)
        XCTAssertEqual(m.ui.trips.map { $0.id }, ["trip-new"])
    }

    // MARK: "Just locked" and "just pre-heated" belong to one car

    /// A report from before any command: unlocked, not pre-heating. `km` tells the cars apart.
    private func answerReport(_ path: String, km: Int) {
        FakeServer.answer(path, "{\"updatedAt\": \"2020-01-01T00:00:00Z\", \"odometer\": {\"mileage\": \(km)}, \"doorsState\": {\"lockedStates\": [\"Unlocked\"]}, \"preconditioning\": {\"airConditioning\": {\"status\": \"Disabled\"}}, \"energies\": [{\"type\": \"Electric\", \"level\": 50}], \"lastPosition\": {\"geometry\": {\"coordinates\": [1, 2]}}}")
    }

    @MainActor private func onParkedCarA() async -> AppModel {
        let m = await onCarA()
        answerReport(statusA, km: 111)
        answerReport(statusB, km: 222)
        await readAgain(m)
        return m
    }

    @MainActor private func readAgain(_ m: AppModel) async {
        m.refresh()
        await until("read again") { !m.ui.refreshing }
    }

    @MainActor private func send(_ m: AppModel) async {
        m.sendLock = { _, _ in .success }
        m.lockCar(true)
        await until("lock answered") { m.ui.commandInProgress == nil }
    }

    /// "Already running" shows pre-heating as on, without the minutes of checking that follow a success.
    @MainActor private func heatAlreadyRunning(_ m: AppModel) async {
        m.sendPreconditioning = { _, _, _ in .failed("Pre-heating is already running") }
        m.preconditioning(true)
        await until("pre-heating answered") { m.ui.commandInProgress == nil }
    }

    @MainActor private func switchToB(_ m: AppModel) async {
        m.selectVehicle(carB)
        await until("car B") { m.ui.status?.odometerKm == 222 && !m.ui.refreshing }
    }

    @MainActor func testALockedCarStaysShownAsLockedWhileItsReportLags() async {
        let m = await onParkedCarA()
        await send(m)
        await readAgain(m)
        XCTAssertEqual(m.ui.status?.locked, true)
    }

    @MainActor func testTheOtherCarIsNotShownAsLockedOrPreheating() async {
        let m = await onParkedCarA()
        await send(m)
        await heatAlreadyRunning(m)
        await switchToB(m)
        XCTAssertEqual(m.ui.status?.locked, false)
        XCTAssertEqual(m.ui.status?.preconditioningOn, false)
    }

    /// A second signed-in account with one unlocked car.
    private func addSecondAccount() -> Vehicle {
        let s = services!
        let carC = Vehicle(id: "id-c", vin: "VR3TESTCAR000000C", motorization: "Electric", brand: "Peugeot", pictureUrl: nil, maintenanceHref: nil)
        s.settings.saveAccounts([SettingsStore.Account(id: "", brand: "peugeot", country: "NO"), SettingsStore.Account(id: "a2", brand: "peugeot", country: "NO")])
        s.secure.put(StellantisApi.kRefresh, "refresh-token", "a2")
        s.secure.put(StellantisApi.kAccess, "access-token", "a2")
        s.secure.put(StellantisApi.kExpires, String(nowMillis() + 3_600_000), "a2")
        s.secure.put(StellantisApi.kVehicles, JSONArray([carC.toJson()]).toString(), "a2")
        answerReport("/vehicles/id-c/status", km: 333)
        return carC
    }

    @MainActor func testTheOtherAccountsCarIsNotShownAsLockedOrPreheating() async {
        let m = await onParkedCarA()
        let carC = addSecondAccount()
        await send(m)
        await heatAlreadyRunning(m)
        m.switchTo("a2", carC.vin)
        m.refresh()
        await until("car C") { m.ui.status?.odometerKm == 333 && !m.ui.refreshing }
        XCTAssertEqual(m.ui.status?.locked, false)
        XCTAssertEqual(m.ui.status?.preconditioningOn, false)
    }

    @MainActor func testReloadingTheCarsKeepsTheLockOfTheCarThatStays() async {
        let m = await onParkedCarA()
        await send(m)
        let cars = [carA, carB].map { "{\"id\": \"\($0.id)\", \"vin\": \"\($0.vin)\", \"motorization\": \"Thermal\", \"brand\": \"Opel\"}" }
        FakeServer.answer("/user/vehicles?", "{\"_embedded\": {\"vehicles\": [\(cars.joined(separator: ", "))]}}")
        m.reloadVehicles()
        await until("cars reloaded") { !m.ui.reloadingVehicles }
        await readAgain(m)
        XCTAssertEqual(m.ui.status?.odometerKm, 111)
        XCTAssertEqual(m.ui.status?.locked, true)
    }

    @MainActor func testTheNextAccountsCarIsNotShownAsLockedAfterSigningOut() async {
        let m = await onParkedCarA()
        _ = addSecondAccount()
        await send(m)
        m.signOut()
        m.refresh()
        await until("car C") { m.ui.status?.odometerKm == 333 && !m.ui.refreshing }
        XCTAssertEqual(m.ui.status?.locked, false)
    }

    @MainActor func testACarThatReloadingTheCarsDropsDoesNotLeaveItsLockBehind() async {
        let m = await onParkedCarA()
        await send(m)
        FakeServer.answer("/user/vehicles?", "{\"_embedded\": {\"vehicles\": [{\"id\": \"id-b\", \"vin\": \"\(carB.vin)\", \"motorization\": \"Thermal\", \"brand\": \"Opel\"}]}}")
        m.reloadVehicles()
        await until("car B") { m.ui.vehicle?.vin == carB.vin }
        await readAgain(m)
        XCTAssertEqual(m.ui.status?.odometerKm, 222)
        XCTAssertEqual(m.ui.status?.locked, false)
    }

    @MainActor func testStartsSignedOutAndDemoComesAndGoes() async {
        let m = makeModel()
        XCTAssertEqual(m.ui.phase, .signedOut)
        XCTAssertFalse(m.isDemo)
        XCTAssertFalse(m.remoteReady)
        XCTAssertFalse(m.remotePossible)
        m.update { $0.carName = "Lynet" }
        XCTAssertEqual(m.prefs.carName, "Lynet")

        m.startDemo("hybrid", "opel")
        XCTAssertEqual(m.ui.phase, .ready)
        XCTAssertTrue(m.isDemo)
        XCTAssertTrue(m.remoteReady)
        XCTAssertEqual(m.ui.vehicle?.vin, Demo.VIN)
        XCTAssertEqual(m.ui.vehicle?.brand, "Opel")
        XCTAssertEqual(m.ui.vehicles.count, 1)
        XCTAssertEqual(m.prefs.carName, "Demo car")
        XCTAssertEqual(m.prefs.brand, "opel")
        XCTAssertEqual(m.ui.status?.energyType, "Hybrid")
        XCTAssertFalse(m.ui.trips.isEmpty)
        XCTAssertEqual(ChargeLog.sessions.count, 14)
        XCTAssertEqual(ChargeLog.places.home?.name, "Home")
        XCTAssertEqual(m.vehicleKind(m.ui.vehicle!), Demo.vehicle.kind(nil))
        XCTAssertFalse(m.hasSeveralCars())

        // The demo is still there when the app is opened again.
        let again = makeModel(m.services)
        XCTAssertEqual(again.ui.phase, .ready)
        XCTAssertEqual(again.ui.status?.energyType, "Hybrid")

        m.exitDemo()
        XCTAssertEqual(m.ui.phase, .signedOut)
        XCTAssertFalse(m.isDemo)
        XCTAssertEqual(m.prefs.carName, "Lynet")
        XCTAssertEqual(m.prefs.brand, "peugeot", "the demo's brand is not kept for the account")
        XCTAssertNil(m.ui.status)
        XCTAssertTrue(m.ui.trips.isEmpty)
        XCTAssertTrue(ChargeLog.sessions.isEmpty)
    }

    /// Face ID or the security code can still be asked for one car when the watch has switched to the next one.
    @MainActor func testAConfirmedActionOnlyRunsForTheCarItWasAskedFor() {
        let services = makeServices()
        let cars = ["VIN-A", "VIN-B"].map { Vehicle(id: $0, vin: $0, motorization: "Electric", brand: "Peugeot", pictureUrl: nil, maintenanceHref: nil).toJson() }
        services.secure.put(StellantisApi.kRefresh, "refresh-token")
        services.secure.put(RemoteControl.kPin, "1234")     // locked: nothing is fetched
        let model = AppModel(services)
        var ran = 0

        // Asked before a car was read: that is no switch.
        let early = model.forShownCar { ran += 1 }
        services.secure.put(StellantisApi.kVehicles, JSONArray(cars).toString())
        model.switchToNextCar()
        XCTAssertNotNil(model.ui.vehicle)
        early()
        XCTAssertEqual(ran, 1)

        model.forShownCar { ran += 1 }()
        XCTAssertEqual(ran, 2)

        let confirmed = model.forShownCar { ran += 1 }
        let asked = model.ui.vehicle?.vin
        model.switchToNextCar()
        XCTAssertNotEqual(model.ui.vehicle?.vin, asked)
        confirmed()
        XCTAssertEqual(ran, 2)
        XCTAssertEqual(model.ui.message, "The car was switched. Tap again.")
    }

    @MainActor func testDemoCommandsChangeTheSampleCar() async {
        let m = makeModel()
        m.startDemo()
        XCTAssertEqual(m.ui.status?.locked, true)

        m.lockCar(false)
        XCTAssertEqual(m.ui.commandInProgress, "Unlock")
        XCTAssertEqual(m.ui.commandProgress, "Sending…")
        m.horn()                                    // one command at a time: this one is dropped
        XCTAssertEqual(m.ui.commandInProgress, "Unlock")
        await until("unlock") { m.ui.commandInProgress == nil }
        XCTAssertEqual(m.ui.status?.locked, false)
        XCTAssertEqual(m.ui.message, "Unlock — done (demo)")
        m.clearMessage()
        XCTAssertNil(m.ui.message)
        m.refresh()
        XCTAssertEqual(m.ui.status?.locked, false, "the sample car remembers")

        m.preconditioning(true)
        await until("pre-heating") { m.ui.commandInProgress == nil }
        XCTAssertEqual(m.ui.status?.preconditioningOn, true)
        XCTAssertEqual(m.ui.message, "Pre-heating — done (demo)")
        m.preconditioning(false)
        await until("stop pre-heating") { m.ui.commandInProgress == nil }
        XCTAssertEqual(m.ui.status?.preconditioningOn, false)

        XCTAssertEqual(m.ui.status?.isCharging, true)
        m.charging(false)
        await until("stop charging") { m.ui.commandInProgress == nil }
        XCTAssertEqual(m.ui.status?.chargingStatus, "Stopped")
        m.refresh()
        XCTAssertEqual(m.ui.status?.isCharging, false)
        m.charging(true)
        await until("charge now") { m.ui.commandInProgress == nil }
        m.refresh()
        XCTAssertEqual(m.ui.status?.isCharging, true)

        XCTAssertEqual(m.ui.status?.chargeType, "Partial")
        m.setCarChargeLimit(false)
        await until("full charge") { m.ui.commandInProgress == nil }
        XCTAssertEqual(m.ui.status?.chargeType, "Full")
        m.refresh()
        XCTAssertEqual(m.ui.status?.chargeType, "Full")

        var programs = m.userPrograms(m.ui.status)
        XCTAssertEqual(programs.count, 4)
        programs[1].enabled = true
        programs[1].hour = 6
        programs[1].minute = 40
        m.savePrograms(programs)
        await until("schedules") { m.ui.commandInProgress == nil }
        XCTAssertEqual(m.ui.status?.programs, programs)
        XCTAssertEqual(m.ui.message, "Saving schedule — done (demo)")
        m.refresh()
        XCTAssertEqual(m.ui.status?.programs, programs)

        for send in [m.lights, m.horn, m.wakeUp, m.clearScheduledStart] {
            send()
            await until("command") { m.ui.commandInProgress == nil }
        }
        XCTAssertEqual(m.ui.message, "Turn off scheduled start — done (demo)")
    }

    @MainActor func testPetrolCarHasNoChargingButKeepsTheRest() async {
        let m = makeModel()
        m.startDemo("fuel", "citroen")
        XCTAssertEqual(m.ui.status?.energyType, "Fuel")
        XCTAssertEqual(m.ui.tab, .home)
        m.setTab(.charging)
        XCTAssertEqual(m.ui.tab, .home, "a petrol car has no charging tab")
        m.setTab(.trips)
        XCTAssertEqual(m.ui.tab, .trips)
        m.setTab(.service)
        XCTAssertEqual(m.ui.tab, .service)
        m.charging(true)
        XCTAssertNil(m.ui.commandInProgress)
        m.setCarChargeLimit(true)
        XCTAssertNil(m.ui.commandInProgress)
        XCTAssertTrue(ChargeLog.sessions.isEmpty)
        m.lockCar(true)
        await until("lock") { m.ui.commandInProgress == nil }
        XCTAssertEqual(m.ui.status?.locked, true)
    }

    @MainActor func testOutsideDemoCommandsNeedRemoteControl() async {
        let m = makeModel()
        m.lockCar(true)
        XCTAssertNil(m.ui.commandInProgress)
        XCTAssertEqual(m.ui.message, "Set up remote control first (Settings › Security)")
        XCTAssertFalse(m.checkPin("1234"))
        XCTAssertFalse(m.hasPin)
    }

    @MainActor func testSignInAnswerWithoutACodeIsExplained() async {
        let m = makeModel()
        m.handleRedirect(URL(string: "mymap://oauth2redirect/no?error=access_denied&error_description=No%20thanks")!)
        XCTAssertEqual(m.ui.message, "No thanks")
        XCTAssertFalse(m.ui.signingIn)
        m.handleRedirect(URL(string: "mymap://oauth2redirect/no")!)
        XCTAssertEqual(m.ui.message, "Sign-in was cancelled")
        XCTAssertEqual(m.redirectScheme, "mymap")
        XCTAssertTrue(m.authorizeUrl().contains("redirect_uri=mymap"))
    }

    @MainActor func testParkedPlaceWeatherAndChargers() async {
        let s = makeServices()
        let asked = Counter()
        s.weather = { _, _ in Weather(tempC: 4.5, windMs: 3.0, symbol: "cloudy", hours: [], tomorrowMorningC: nil) }
        s.chargersNear = { lat, lon in
            asked.add()
            return [Charger(id: "c1", name: "Test charger", lat: lat + 0.001, lon: lon, maxKw: 150, points: 4, address: "Here 1", distanceM: nil)]
        }
        s.address = { _, _ in "Rue de Test 5" }
        let m = makeModel(s)
        m.startDemo()
        await until("weather") { m.ui.weather != nil }
        XCTAssertEqual(m.ui.weather?.tempC, 4.5)
        await until("chargers") { !m.ui.chargers.isEmpty }
        XCTAssertEqual(m.ui.chargers.first?.name, "Test charger")
        XCTAssertNil(m.ui.chargerError)
        XCTAssertEqual(asked.value, 1)
        // Asked again for the same area: the saved list is used, nothing is fetched.
        m.loadChargers()
        XCTAssertEqual(asked.value, 1)
        XCTAssertEqual(m.ui.chargers.count, 1)
        XCTAssertNotNil(ChargeLog.savedChargers())

        // The sample car stands at its home.
        let st = m.ui.status!
        m.updateParkedPlace(st.lat, st.lon)
        XCTAssertEqual(m.parkedAt, "@Home")
        m.updateParkedPlace(st.lat! + 0.03, st.lon! + 0.04)
        XCTAssertEqual(m.parkedAt, "@Work")
        m.updateParkedPlace(59.9, 10.7)
        await until("address") { m.parkedAt != nil }
        XCTAssertEqual(m.parkedAt, "Rue de Test 5")
        m.updateParkedPlace(nil, nil)
        XCTAssertNil(m.parkedAt)

        m.update { $0.chargerSource = "nobil" }
        m.loadChargers()
        XCTAssertEqual(m.ui.chargerError, "NOBIL isn't available in this build — switch to OpenStreetMap")
    }

    @MainActor func testChargerProblemsAreSaidInPlainWords() async {
        let s = makeServices()
        s.chargersNear = { _, _ in throw BusyException() }
        let m = makeModel(s)
        m.startDemo()
        await until("charger error") { m.ui.chargerError != nil }
        XCTAssertEqual(m.ui.chargerError, "Charger servers are busy — try again in a minute")
    }

    @MainActor func testServiceHistoryIsKept() async {
        let s = makeServices()
        let m = makeModel(s)
        m.addServiceEntry("Tyres", "Winter set on")
        m.addServiceEntry("Oil", "")
        XCTAssertEqual(m.ui.serviceHistory.count, 2)
        XCTAssertEqual(Set(m.ui.serviceHistory.map { $0.title }), ["Tyres", "Oil"])
        let again = makeModel(s)
        XCTAssertEqual(again.ui.serviceHistory, m.ui.serviceHistory)
        m.deleteServiceEntry(m.ui.serviceHistory.first { $0.title == "Tyres" }!)
        XCTAssertEqual(m.ui.serviceHistory.map { $0.title }, ["Oil"])
    }

    @MainActor func testTripsGoOutAsAFileAndComeBackIn() async throws {
        let m = makeModel()
        m.startDemo()
        let shown = m.ui.trips
        XCTAssertGreaterThan(shown.count, 3)
        let tag = m.tags.create("Work, \"daily\"", 2)
        m.tagTrip(shown[0], tag.id)
        XCTAssertEqual(m.tags.tagOf(shown[0].id)?.id, tag.id)

        let file = try m.exportTripsCsv()
        let text = try String(contentsOf: file, encoding: .utf8)
        let lines = text.components(separatedBy: "\n").filter { !$0.isEmpty }
        XCTAssertEqual(lines.count, shown.count + 1)
        XCTAssertEqual(lines[0], "id,start,end,distance_km,duration_min,energy_kwh,avg_kwh_per_100km,avg_speed_kmh,tag")
        XCTAssertTrue(lines[1].hasPrefix(shown[0].id + ","))
        XCTAssertTrue(lines[1].hasSuffix(",Work   daily "), lines[1])
        XCTAssertEqual(lines[1].components(separatedBy: ",").count, 9)

        // The same file read back: the trips are already there, so nothing new is added.
        await m.importTripsCsv { text }.value
        XCTAssertEqual(m.ui.message, "Imported \(shown.count) trips")
        XCTAssertEqual(m.ui.trips.count, shown.count)

        // A file from another car adds its trips, newest first, with its tag.
        let other = "id,start,end,distance_km,duration_min,energy_kwh,avg_kwh_per_100km,avg_speed_kmh,tag\n"
            + "x1,2031-01-02 08:00,2031-01-02 08:30,25.0,30,4.50,18.0,50,Holiday\n"
            + "x2,2019-05-06 10:00,2019-05-06 10:20,10.0,20,,,30,\n"
        await m.importTripsCsv { other }.value
        XCTAssertEqual(m.ui.message, "Imported 2 trips")
        XCTAssertEqual(m.ui.trips.count, shown.count + 2)
        XCTAssertEqual(m.ui.trips.first?.id, "x1")
        XCTAssertEqual(m.ui.trips.last?.id, "x2")
        XCTAssertEqual(m.ui.trips.first?.distanceKm, 25.0)
        XCTAssertEqual(m.ui.trips.first?.kwh, 4.5)
        XCTAssertEqual(m.tags.tagOf("x1")?.name, "Holiday")
        XCTAssertNil(m.tags.tagOf("x2"))

        // Nothing new, a mix, and only trips where the car was not driven.
        await m.importTripsCsv { other }.value
        XCTAssertEqual(m.ui.message, "No new trips. Already there: 2. Left out, car not driven: 0.")
        let header = "id,start,end,distance_km,duration_min,energy_kwh,avg_kwh_per_100km,avg_speed_kmh,tag\n"
        let still = "csv-still,2031-01-05 08:00,2031-01-05 08:01,0.0,1,,,,\n"
        let mix = other + "x3,2031-01-03 08:00,2031-01-03 08:30,5.0,30,,,10,\n" + still
        await m.importTripsCsv { mix }.value
        XCTAssertEqual(m.ui.message, "Imported trips: 1. Already there: 2. Left out, car not driven: 1.")
        await m.importTripsCsv { header + still }.value
        XCTAssertEqual(m.ui.message, "No new trips. Already there: 0. Left out, car not driven: 1.")

        // A trip twice in one file counts once, driven or not.
        let x4 = "x4,2031-01-04 08:00,2031-01-04 08:30,5.0,30,,,10,\n"
        await m.importTripsCsv { header + x4 + x4 + still + still }.value
        XCTAssertEqual(m.ui.message, "Imported trips: 1. Already there: 0. Left out, car not driven: 1.")

        // A second import that only adds litres stores them.
        let trip = #"{"id":1,"startDateTime":1925020800,"endDateTime":1925022600,"distance":25.0"#
        let dry = #"[{"vin":"VF3TEST0000000001","trips":["# + trip + "}]}]"
        let wet = #"[{"vin":"VF3TEST0000000001","trips":["# + trip + #","fuelConsumption":500000}]}]"#
        await m.importTripsCsv { dry }.value
        XCTAssertFalse(m.settings.importedTripsJson.contains("liters"))
        await m.importTripsCsv { wet }.value
        XCTAssertEqual(m.ui.message, "No new trips. Already there: 1. Left out, car not driven: 0.")
        XCTAssertTrue(m.settings.importedTripsJson.contains("liters"))

        await m.importTripsCsv { "nothing to see here" }.value
        XCTAssertEqual(m.ui.message, "Couldn't read any trips from that file. Send it to me on GitHub and I'll add support for it.")
    }

    @MainActor func testImportsRunOffTheMainThreadAndKeepEachOthersRows() async {
        let m = makeModel()
        m.startDemo()
        let csv = { (id: String) in "id,start,end,distance_km,duration_min,energy_kwh,avg_kwh_per_100km,avg_speed_kmh,tag\n"
            + "\(id),2031-01-02 08:00,2031-01-02 08:30,25.0,30,4.50,18.0,50,\n" }
        let a = csv("a1"), b = csv("b1")
        let first = m.importTripsCsv { XCTAssertFalse(Thread.isMainThread); return a }
        XCTAssertEqual(m.ui.message, "Loading…")
        let second = m.importTripsCsv { b }
        await first.value
        await second.value
        XCTAssertTrue(Set(m.ui.trips.map { $0.id }).isSuperset(of: ["a1", "b1"]))

        await m.importTripsCsv { "[]" }.value
        XCTAssertEqual(m.ui.message, "That file holds no trips: the official app exported an empty list.")
        await m.importTripsCsv { nil }.value
        XCTAssertEqual(m.ui.message, "Couldn't read that file")
    }

    @MainActor func testBugReportDetailsCarryNothingPersonal() async {
        let m = makeModel()
        m.startDemo()
        let text = m.techDetails()
        XCTAssertTrue(text.hasPrefix("LionFlow 0.1.0 (iOS)\n"), text)
        XCTAssertTrue(text.contains("Energy Electric · battery 64 % · capacity 73.0 kWh"), text)
        XCTAssertTrue(text.contains("Remote control set up: true"), text)
        XCTAssertFalse(text.contains(Demo.VIN))
        XCTAssertFalse(text.contains("48.8566"))

        let scrubbed = AppModel.scrub("mail ola.nordmann@example.no vin VR3UHZKXZPT123456 at 63.4305, 10.3951 and -3.70379 "
            + "Authorization: Bearer abc.def-ghi id 0123456789abcdefghijklmnopqrstuv km 12.5 at 08:15")
        XCTAssertEqual(scrubbed, "mail [e-mail] vin [VIN] at [pos], [pos] and [pos] Authorization: Bearer [token] id [id] km 12.5 at 08:15")
        XCTAssertEqual(AppModel.oneCell("a,b\r\nc\"d"), "a b  c d")
    }

    @MainActor func testFuelFiguresListTheNewestTripsWordForWord() throws {
        let trips = [
            try JSONObject(#"{"id":"a","startedAt":"2026-12-17T14:33:00Z","distance":27,"energyConsumptions":[{"type":"Fuel","consumption":6.4}]}"#),
            try JSONObject(#"{"id":"b","startedAt":"2026-12-19T13:34:00Z","distance":26.5,"energyConsumptions":[{"type":"Fuel","consumption":4.3,"avgConsumption":165}]}"#),
            try JSONObject(#"{"id":"c","startedAt":"2026-12-20T09:00:00Z","distance":12,"energyConsumptions":[{"type":"Electric","consumption":2150}]}"#),
        ]
        XCTAssertEqual(AppModel.fuelFigures(trips),
                       "2026-12-19T13:34 26.5 km consumption=4.3 avg=165 | 2026-12-17T14:33 27 km consumption=6.4 avg=null")
        XCTAssertEqual(AppModel.fuelFigures([trips[2]]), "")
    }

    @MainActor func testSettingsReachTheScreensAndStay() async {
        let s = makeServices()
        let m = makeModel(s)
        XCTAssertEqual(m.prefs, AppSettings())
        m.update {
            $0.theme = "light"
            $0.distanceUnit = "mi"
            $0.language = "nb"
            $0.timeFormat = "12"
        }
        XCTAssertEqual(m.prefs.theme, "light")
        XCTAssertEqual(L10n.lang, "nb")
        XCTAssertFalse(TimeFmt.use24)
        m.update {
            $0.language = "en"
            $0.timeFormat = "24"
        }
        XCTAssertEqual(L10n.lang, "en")
        XCTAssertTrue(TimeFmt.use24)

        // Changed behind the model's back (the car logic does this): the screens still follow.
        s.settings.update { $0.homeHidden = "fuel" }
        await until("settings") { m.prefs.homeHidden == "fuel" }

        m.openSetting("fuelPrice")
        XCTAssertEqual(m.focusSetting, "fuelPrice")
        XCTAssertEqual(m.ui.tab, .settings)

        // Opened again: the same settings.
        XCTAssertEqual(makeModel(s).prefs.distanceUnit, "mi")
        XCTAssertEqual(makeModel(s).prefs.homeHidden, "fuel")
    }

    @MainActor func testAnotherAccountCanBeStartedAndDropped() async {
        let m = makeModel()
        XCTAssertEqual(m.garage().count, 1)
        XCTAssertTrue(m.garage()[0].active)
        XCTAssertFalse(m.canCancelSignIn())
        m.addAccount()
        XCTAssertEqual(m.ui.phase, .signedOut)
        XCTAssertEqual(m.settings.activeAccount, "a2")
        XCTAssertEqual(m.settings.accounts().map { $0.id }, ["", "a2"])
        XCTAssertFalse(m.canCancelSignIn(), "the first account was never signed in")
        m.signOut()
        XCTAssertEqual(m.settings.activeAccount, "")
        XCTAssertEqual(m.settings.accounts().map { $0.id }, [""])
        XCTAssertEqual(m.ui.phase, .signedOut)
    }
}
