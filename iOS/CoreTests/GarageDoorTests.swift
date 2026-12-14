import XCTest
@testable import LionFlowCore

/** The garage door openers: the same values as the Android app's test, worked out separately in Python. */
final class GarageDoorTests: XCTestCase {
    private let user = "Admin"
    private let pw = "p\u{e4}ssword1"

    func testIsmartgateKeyAndToken() {
        XCTAssertEqual(GateApi.isgKey(user, pw), "3fbfa5e9!ab0*#15")
        XCTAssertEqual(GateApi.token(user), "f7001ecfe4d09ea0e58cb09058ba11ffe3ea36f0")
    }

    func testTheCommandIsWrittenLikePython() {
        let esc = "\\" + "u00e4"
        XCTAssertEqual(GateApi.command(user, pw, "info", "", ""), "[\"Admin\", \"p\(esc)ssword1\", \"info\", \"\", \"\"]")
        XCTAssertEqual(GateApi.command("a\"b\\c", "x"), "[\"a\\\"b\\\\c\", \"x\"]")
    }

    func testItEncryptsLikeTheOpenerWants() throws {
        let key = GateApi.isgKey(user, pw)
        XCTAssertEqual(try GateApi.encrypt(key, GateApi.command(user, pw, "info", "", ""), iv: "0123456789abcdef"),
                       "0123456789abcdefAXijxLCBNVQv+B6peOlRyoThmnf6JeiNs06HQdBXahJIj9zdCM16NHpW6Io7Kzaz")
        XCTAssertEqual(try GateApi.encrypt(GateApi.gogogateKey, GateApi.command("admin", "pw", "activate", "1", "999"), iv: "abcdefabcdefabcd"),
                       "abcdefabcdefabcdfX4NLOp0nkR3/q1V2KL7RJw3qIfUoZ/i0V5jtma4F50Gi7J4N2c0zQpc1v58S2qj")
    }

    func testItReadsTheDoorsFromTheAnswer() throws {
        let xml = try GateApi.decrypt(GateApi.isgKey(user, pw), "fedcba9876543210zQKDEzU1uxn3HOmwm1QOtAz9vlJt8eOR8A3sfxAYcQGknwmu4f9SnqrmGJBfeNcrfD9iocfYc6gHKEHFT36nGFcAGCPWg+92eJv/aaBArfiFAsRzQpo9yc/1sxr759ZKXJtRN76T/ESl7zVfUUR3lghLLkh5VslyFZ706cDjq2poe+WKKRehz1oJMCbCW4IYdxYa0TyvehYDQQ9oKoyVlteSPja7MvqgAGhdCyCN6RCqGIO/7qqdP3Z7BmXARIfl5dHe6HFsGxfJQmZ94YQrGIlAW7vPirdNqicQ/lxaJX0ZNwJFpT7sou2xVb69mAS4YlaNl4Mxe/vfAuLHjlHE3qhK4VsnPNaVW5+M13k0b2Zgee52gZCpQk4CFYzKazYY+gtbxTRdzM7xCan+WliQbEJAaqVXtN4Hg1B6yXJPYTSrWUYyO80jYSQVEPlaV49cTlT+mtgq0l0NEZJCVeisOJiD1YcKzxc8Hco8MofHI6Tbe94otL4DZorVv+KxWtQ/XdbpN56MxhfCA1h1ia+yb3XRmUJ4EH6MBON3EIUQaNKIKWtlkZeOe8xVHTqHeHAK")
        XCTAssertTrue(xml.hasPrefix("<?xml"))
        let doors = GateApi.parseDoors(xml, ismartgate: true)
        XCTAssertEqual(doors.map { $0.0.id }, ["1", "2"])   // door 3 is switched off
        XCTAssertEqual(doors[0].0.name, "Garasje")
        XCTAssertEqual(doors[0].0.state, .closed)
        XCTAssertEqual(doors[1].0.state, .open)
        XCTAssertEqual(doors[0].1, "abc123")
    }

    func testRoundTrip() throws {
        let key = GateApi.isgKey("ola", "hemmelig")
        let text = "<response><result>OK</result></response>"
        XCTAssertEqual(try GateApi.decrypt(key, try GateApi.encrypt(key, text)), text)
    }

    func testGogogateUsesTheSharedCode() {
        let xml = "<response><apicode>777</apicode><door1><name>Garage</name><status>opened</status></door1><door2><name></name><status>undefined</status></door2><door3><name></name></door3></response>"
        let doors = GateApi.parseDoors(xml, ismartgate: false)
        XCTAssertEqual(doors.count, 1)
        XCTAssertEqual(doors[0].1, "777")
        XCTAssertEqual(doors[0].0.state, .open)
    }

    func testErrorsAreReadable() {
        XCTAssertThrowsError(try GateApi.checkError("<response><error><errorcode>11</errorcode><errormsg>Code: 11 - bad</errormsg></error></response>")) { e in
            XCTAssertEqual((e as? DoorError)?.message, "Wrong username or password")
        }
        XCTAssertNoThrow(try GateApi.checkError("<response><result>OK</result></response>"))
    }

    func testShellyCloudLinks() {
        XCTAssertTrue(LinksApi.isShellyCloud("shelly-103-eu.shelly.cloud"))
        XCTAssertFalse(LinksApi.isShellyCloud("maker.ifttt.com"))
        XCTAssertFalse(LinksApi.isShellyCloud("notshelly.cloud"))
        XCTAssertEqual(LinksApi.refusal("{\"isok\":false,\"errors\":{\"device_not_found\":\"Device not found!\"}}"), "Device not found!")
        XCTAssertEqual(LinksApi.refusal("{\"isok\":false}"), "isok: false")
        XCTAssertNil(LinksApi.refusal("{\"isok\":true,\"data\":{\"device_id\":\"abc\"}}"))
        XCTAssertNil(LinksApi.refusal("Congratulations! You've fired the event"))
        XCTAssertNil(LinksApi.refusal("[]"))
    }

    func testAddresses() {
        XCTAssertEqual(GateApi.bases(" A1B2C3 ", ismartgate: true), ["https://A1B2C3.isgaccess.com", "http://A1B2C3.isgaccess.com"])
        XCTAssertEqual(GateApi.bases("192.168.1.40", ismartgate: true), ["http://192.168.1.40"])
        XCTAssertEqual(GateApi.bases("https://a1b2.isgaccess.com/index.php", ismartgate: true), ["https://a1b2.isgaccess.com"])
        XCTAssertEqual(GateApi.bases("gate.example.com", ismartgate: true), ["https://gate.example.com", "http://gate.example.com"])
        XCTAssertEqual(GateApi.bases("10.0.0.5:8080", ismartgate: false), ["http://10.0.0.5:8080"])
    }

    func testHomeAssistantCoversGarageFirst() {
        let covers = HomeAssistantApi.parseCovers([
            ["entity_id": "light.kitchen", "state": "on", "attributes": [String: Any]()],
            ["entity_id": "cover.blinds", "state": "open", "attributes": ["friendly_name": "Blinds", "device_class": "blind"]],
            ["entity_id": "cover.garage", "state": "closing", "attributes": ["friendly_name": "Garasje", "device_class": "garage"]],
        ])
        XCTAssertEqual(covers.map { $0.id }, ["cover.garage", "cover.blinds"])
        XCTAssertEqual(covers[0].state, .closing)
        XCTAssertEqual(covers[0].name, "Garasje")
    }

    @MainActor func testTheWatchGetsTheGarageDoor() {
        let watch = WatchModel()
        watch.receive(WatchWire.statusReply, #"{"error":"Open LionFlow to sign in","garage":{"state":"Door is closed","one":true}}"#)
        XCTAssertEqual(watch.garage, WatchGarage(state: "Door is closed", one: true))
        watch.receive(WatchWire.statusReply, #"{"error":"x","garage":null}"#)
        XCTAssertNil(watch.garage)
    }

    /** A second door or gate is kept next to the first, under its own keys, and leaves the first as it was. */
    func testTheSecondDoorIsKeptApartFromTheFirst() throws {
        let suite = "garage-door-test-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let secrets = MemorySecrets()
        // The first door as an earlier version of the app stored it.
        defaults.set("homeassistant", forKey: "garageDoor.kind")
        defaults.set("ha.local", forKey: "garageDoor.host")
        defaults.set("cover.garage", forKey: "garageDoor.door")
        secrets.write("garage-door@secret", "token1")

        let first = GarageDoor(number: 1), second = GarageDoor(number: 2)
        first.start(defaults, secrets) { _ in }
        second.start(defaults, secrets) { _ in }
        XCTAssertEqual(first.config?.kind, "homeassistant")
        XCTAssertEqual(first.config?.door, "cover.garage")
        XCTAssertEqual(first.config?.name, "")
        XCTAssertEqual(first.savedSecrets().secret, "token1")
        XCTAssertNil(second.config)

        second.save(GarageDoor.Config(kind: "links", name: " Outside gate "),
                    GarageDoor.Secrets(openUrl: "https://example.com/open", closeUrl: "https://example.com/close"))
        XCTAssertEqual(defaults.string(forKey: "garageDoor2.kind"), "links")
        XCTAssertEqual(defaults.string(forKey: "garageDoor2.name"), "Outside gate")
        XCTAssertEqual(defaults.string(forKey: "garageDoor.kind"), "homeassistant")
        XCTAssertEqual(secrets.read("garage-door2@open"), "https://example.com/open")
        XCTAssertNil(secrets.read("garage-door@open"))
        XCTAssertEqual(second.title, "Outside gate")
        XCTAssertEqual(first.savedSecrets().secret, "token1")
        XCTAssertEqual(second.savedSecrets().secret, "")

        // Read again from what is stored.
        let again = GarageDoor(number: 2)
        again.start(defaults, secrets) { _ in }
        XCTAssertEqual(again.config?.name, "Outside gate")
        XCTAssertEqual(again.savedSecrets().closeUrl, "https://example.com/close")

        // Removing the second door leaves the first.
        second.remove()
        XCTAssertNil(defaults.string(forKey: "garageDoor2.kind"))
        XCTAssertNil(secrets.read("garage-door2@open"))
        XCTAssertEqual(defaults.string(forKey: "garageDoor.kind"), "homeassistant")
        XCTAssertEqual(secrets.read("garage-door@secret"), "token1")
        XCTAssertNil(second.config)
    }
}

/** The watch's rows come in the order chosen on the phone. */
final class WatchOrderTests: XCTestCase {
    @MainActor func testTheWatchFollowsThePhonesOrder() {
        let watch = WatchModel()
        watch.receive(WatchWire.statusReply, #"{"name":"Car","battery":"50 %","order":["place","garage","lock"],"extras":[{"id":"doors","label":"Doors","value":"Locked"}]}"#)
        XCTAssertEqual(Array(watch.state?.order.prefix(4) ?? []), ["place", "garage", "lock", "distance"])
        XCTAssertEqual(watch.state?.extras.first?.id, "doors")
        // An older phone app sends no order.
        watch.receive(WatchWire.statusReply, #"{"name":"Car","battery":"50 %"}"#)
        XCTAssertEqual(watch.state?.order, WatchCar.defaultOrder)
    }

    func testMovingAWatchRowKeepsTheRest() {
        XCTAssertEqual(HomeLayout.ids(HomeLayout.move(HomeLayout.watchAll, "", "place", up: true, applies: { _ in true })).prefix(5),
                       ["distance", "lock", "flash", "place", "preheat"])
    }
}
