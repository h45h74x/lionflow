import XCTest
@testable import LionFlowCore

/// The home-screen widget's "Updated … ago" line, put together in the widget from the app's translated patterns.
final class WidgetSnapshotTests: XCTestCase {
    private let t0: Int64 = 1_795_000_000_000

    func testUpdatedLineCountsOn() {
        var w = WidgetSnapshot()
        w.carTime = t0
        w.fetched = t0
        XCTAssertEqual(w.updatedLine(now: t0 + 20_000, short: false), "Updated just now")
        XCTAssertEqual(w.updatedLine(now: t0 + 7 * 60_000, short: false), "Updated 7 min ago")
        // The car has been quiet for a long time when the app last asked: say so.
        w.fetched = t0 + 3 * 3_600_000
        XCTAssertEqual(w.updatedLine(now: t0 + 3 * 3_600_000, short: false), "Car asleep · Last report 3 h ago")
        XCTAssertEqual(w.updatedLine(now: t0 + 2 * 86_400_000, short: true), "Asleep · 2 d ago")
        w.note = "Open LionFlow to sign in"
        XCTAssertEqual(w.updatedLine(now: t0, short: false), "Open LionFlow to sign in")
    }

    func testTranslatedPatterns() {
        var w = WidgetSnapshot()
        w.carTime = t0
        w.fetched = t0
        w.ago["updated.min"] = "Oppdatert for {n} min siden"
        XCTAssertEqual(w.updatedLine(now: t0 + 12 * 60_000, short: false), "Oppdatert for 12 min siden")
        XCTAssertEqual(WidgetSnapshot.english.count, 12)
    }

    func testSnapshotSurvivesTheTripThroughJson() throws {
        var w = WidgetSnapshot()
        w.hasData = true
        w.battery = 80
        w.place = "Home"
        let back = try JSONDecoder().decode(WidgetSnapshot.self, from: JSONEncoder().encode(w))
        XCTAssertEqual(back, w)
    }

    /// A launch that never read the car (locked, still loading) has no data: the widget must keep showing the
    /// last known battery and range with their own "Updated … ago", not "No data yet".
    func testAnEmptySnapshotDoesNotWipeTheLastKnownValues() {
        var known = WidgetSnapshot()
        known.hasData = true
        known.batteryText = "76"
        known.rangeText = "≈312"
        known.carTime = t0
        known.fetched = t0
        var empty = WidgetSnapshot()
        empty.note = "Tap ↻ to load your car"
        XCTAssertFalse(empty.replaces(known))
        XCTAssertTrue(known.replaces(known))
        XCTAssertTrue(known.replaces(nil))
        // A first launch, and a new note over an empty snapshot, are written as usual.
        XCTAssertTrue(empty.replaces(nil))
        XCTAssertTrue(empty.replaces(WidgetSnapshot()))
        // What the widget shows while nothing new comes in: the old values with their age.
        XCTAssertEqual(known.updatedLine(now: t0 + 2 * 3_600_000, short: true), "Updated 2 h ago")
        // With the app itself quiet too, it says the car has been asleep (the same line the app shows).
        known.fetched = t0 + 3 * 3_600_000
        XCTAssertEqual(known.updatedLine(now: t0 + 4 * 3_600_000, short: true), "Asleep · 4 h ago")
    }

    func testGroupNamesFromAProfile() {
        let plist = """
        <?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>Entitlements</key><dict>
        <key>com.apple.security.application-groups</key><array><string>group.no.lionflow.app.ABCDE12345</string></array>
        </dict></dict></plist>
        """
        let data = Data([0x30, 0x80]) + Data(plist.utf8) + Data([0, 1, 2])
        XCTAssertEqual(WidgetShelf.profileGroups(data), ["group.no.lionflow.app.ABCDE12345"])
    }
}
