import XCTest
@testable import LionFlowCore

final class BackupTests: XCTestCase {
    private var suites: [String] = []
    private var dirs: [URL] = []

    override func tearDown() {
        for s in suites { UserDefaults().removePersistentDomain(forName: s) }
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        suites = []
        dirs = []
        Brands.current = .peugeot
        super.tearDown()
    }

    private func freshDefaults() -> UserDefaults {
        let name = "lionflow-backup-test-" + UUID().uuidString
        suites.append(name)
        let d = UserDefaults(suiteName: name)!
        d.removePersistentDomain(forName: name)
        return d
    }

    private func freshDir() -> URL {
        let d = FileManager.default.temporaryDirectory.appendingPathComponent("lionflow-backup-" + UUID().uuidString, isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        dirs.append(d)
        return d
    }

    func testEverythingComesBackOnAnotherPhone() throws {
        let d = freshDefaults()
        let files = freshDir()
        let store = SettingsStore(d)
        store.update { $0.theme = "light"; $0.chargeLimitPct = 85; $0.carName = "Lion" }
        store.serviceHistoryJson = "[{\"title\":\"Oil\",\"note\":\"\",\"date\":1}]"
        store.tripTagsJson = "{\"tags\":[{\"id\":\"t1\",\"n\":\"Work\",\"c\":2}]}"
        store.tripEditsJson = "{\"x\":1}"
        store.setNameFor("VIN1", "Blue car")
        store.setPlugInSeen("VIN1")
        store.setMildHybridOverride("VIN1", false)
        store.setPhotoFor("VIN1", "car_photo_VIN1.jpg")
        d.set("[{\"id\":1}]", forKey: "log.sessions_VIN1")
        d.set("{\"currency\":\"kr\"}", forKey: "log.places")
        // Left out: the demo, the notification state and when the car was last read.
        d.set("x", forKey: "demo.kind")
        store.notifySnapshot = "{\"low\":true}"
        store.lastRefresh = 123
        try FileManager.default.createDirectory(at: files.appendingPathComponent("trip-history"), withIntermediateDirectories: true)
        try "[{\"id\":\"a\"}]".write(to: files.appendingPathComponent("trip-history/VIN1.json"), atomically: true, encoding: .utf8)
        try Data([1, 2, 3, 255]).write(to: files.appendingPathComponent("car_photo_VIN1.jpg"))

        let text = Backup.export(d, filesDir: files, cars: ["VIN1"], now: 42)
        let back = try Backup.read(Data(text.utf8))
        XCTAssertEqual(back.made, 42)
        XCTAssertEqual(back.cars, ["VIN1"])
        XCTAssertNil(back.values["demo.kind"])
        XCTAssertNil(back.values["notifySnapshot"])
        XCTAssertNil(back.values["lastRefresh"])
        XCTAssertNil(back.values["settings"])

        // A fresh install: nothing there yet.
        let d2 = freshDefaults()
        let files2 = freshDir()
        Backup.write(back, d2, filesDir: files2, keepAccounts: false)
        let store2 = SettingsStore(d2)
        XCTAssertEqual(store2.value.theme, "light")
        XCTAssertEqual(store2.value.chargeLimitPct, 85)
        XCTAssertEqual(store2.value.carName, "Lion")
        XCTAssertEqual(store2.serviceHistoryJson, store.serviceHistoryJson)
        XCTAssertEqual(store2.tripTagsJson, store.tripTagsJson)
        XCTAssertEqual(store2.tripEditsJson, "{\"x\":1}")
        XCTAssertEqual(store2.nameFor("VIN1"), "Blue car")
        XCTAssertTrue(store2.plugInSeen("VIN1"))
        XCTAssertEqual(store2.mildHybridOverride("VIN1"), false)
        XCTAssertEqual(store2.photoFor("VIN1"), "car_photo_VIN1.jpg")
        XCTAssertEqual(d2.string(forKey: "log.sessions_VIN1"), "[{\"id\":1}]")
        XCTAssertEqual(d2.string(forKey: "log.places"), "{\"currency\":\"kr\"}")
        XCTAssertNil(d2.object(forKey: "demo.kind"))
        XCTAssertEqual(store2.notifySnapshot, "{}")
        XCTAssertEqual(try String(contentsOf: files2.appendingPathComponent("trip-history/VIN1.json"), encoding: .utf8), "[{\"id\":\"a\"}]")
        XCTAssertEqual(try Data(contentsOf: files2.appendingPathComponent("car_photo_VIN1.jpg")), Data([1, 2, 3, 255]))
    }

    func testRestoreReplacesTheDataButKeepsTheSignedInAccount() throws {
        let old = freshDefaults()
        let oldStore = SettingsStore(old)
        oldStore.update { $0.brand = "opel"; $0.country = "DE"; $0.theme = "light" }
        oldStore.saveAccounts([SettingsStore.Account(id: "", brand: "opel", country: "DE")])
        let backup = try Backup.read(Data(Backup.export(old, filesDir: freshDir(), cars: []).utf8))

        let d = freshDefaults()
        let files = freshDir()
        let store = SettingsStore(d)
        store.update { $0.brand = "citroen"; $0.country = "FR" }
        store.saveAccounts([SettingsStore.Account(id: "", brand: "citroen", country: "FR")])
        store.setNameFor("OTHER", "Gone after restore")
        try FileManager.default.createDirectory(at: files.appendingPathComponent("trip-history"), withIntermediateDirectories: true)
        try "[]".write(to: files.appendingPathComponent("trip-history/OTHER.json"), atomically: true, encoding: .utf8)

        Backup.write(backup, d, filesDir: files, keepAccounts: true)
        store.reload()
        XCTAssertEqual(store.value.theme, "light")
        XCTAssertEqual(store.value.brand, "citroen")
        XCTAssertEqual(store.value.country, "FR")
        XCTAssertEqual(store.accounts(), [SettingsStore.Account(id: "", brand: "citroen", country: "FR")])
        XCTAssertNil(store.nameFor("OTHER"))
        XCTAssertFalse(FileManager.default.fileExists(atPath: files.appendingPathComponent("trip-history/OTHER.json").path))
    }

    func testForeignOrDamagedFilesAreTurnedDownAndChangeNothing() {
        func problem(_ text: String) -> Backup.Problem? {
            do { _ = try Backup.read(Data(text.utf8)); return nil } catch { return error as? Backup.Problem }
        }
        let good = "{\"mark\":\"LionFlow backup\",\"version\":1,\"settings\":{},\"values\":{},\"files\":{}}"
        XCTAssertNil(problem(good))
        XCTAssertEqual(problem("id,start,end\n1,2,3"), .notBackup)
        XCTAssertEqual(problem("{\"settings\":{},\"values\":{},\"files\":{}}"), .notBackup)
        XCTAssertEqual(problem("{\"mark\":\"Something else\",\"version\":1,\"settings\":{},\"values\":{},\"files\":{}}"), .notBackup)
        XCTAssertEqual(problem("{\"mark\":\"LionFlow backup\",\"version\":99,\"settings\":{},\"values\":{},\"files\":{}}"), .newer)
        XCTAssertEqual(problem("{\"mark\":\"LionFlow backup\",\"version\":1,\"values\":{},\"files\":{}}"), .notBackup)
        XCTAssertEqual(problem("{\"mark\":\"LionFlow backup\",\"version\":1,\"settings\":{},\"values\":{\"tripTags\":[1]},\"files\":{}}"), .notBackup)
        XCTAssertEqual(problem("{\"mark\":\"LionFlow backup\",\"version\":1,\"settings\":{},\"values\":{},\"files\":{\"../evil\":\"AAAA\"}}"), .notBackup)
        XCTAssertEqual(problem("{\"mark\":\"LionFlow backup\",\"version\":1,\"settings\":{},\"values\":{},\"files\":{\"trip-history/a.json\":\"not base64!\"}}"), .notBackup)
        XCTAssertEqual(problem("{\"mark\":\"LionFlow backup\",\"version\":1,\"settings\":{},\"va"), .notBackup)
        XCTAssertEqual(problem(String(decoding: [0xFF, 0xFE, 0x00], as: UTF8.self)), .notBackup)

        // Values that aren't the app's own are never written.
        let foreign = "{\"mark\":\"LionFlow backup\",\"version\":1,\"settings\":{},\"values\":{\"AppleLanguages\":\"xx\",\"tripTags\":\"{}\"},\"files\":{}}"
        let c = try? Backup.read(Data(foreign.utf8))
        XCTAssertNil(c?.values["AppleLanguages"])
        XCTAssertEqual(c?.values["tripTags"], .string("{}"))
    }

    func testOnlyTheAppsOwnFilesAreAllowed() {
        XCTAssertTrue(Backup.safePath("trip-history/VIN1.json"))
        XCTAssertTrue(Backup.safePath("car_photo_VIN1.jpg"))
        XCTAssertFalse(Backup.safePath("trip-history/../x.json"))
        XCTAssertFalse(Backup.safePath("../car_photo_x.jpg"))
        XCTAssertFalse(Backup.safePath("/etc/passwd"))
        XCTAssertFalse(Backup.safePath("last_status_VIN1.json"))
        XCTAssertFalse(Backup.safePath("trip-history/a/b.json"))
    }
}
