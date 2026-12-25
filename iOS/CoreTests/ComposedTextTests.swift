import XCTest
@testable import LionFlowCore

/// Texts the app puts together from parts read fully translated, as on Android.
final class ComposedTextTests: XCTestCase {
    func testNoEnglishLeft() throws {
        let here = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        let tsv = here.deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Android/app/src/main/assets/l10n.tsv")
        L10n.load([try String(contentsOf: tsv, encoding: .utf8)])
        defer { L10n.setPreference("en") }
        L10n.setPreference("de")
        XCTAssertEqual(tr("Charging at 11 kW (est.) · 1 h 2 min left"), "Lädt mit 11 kW (gesch.) · noch 1 Std. 2 Min.")
        XCTAssertEqual(tr("Charging at 11 kW (est.) · 1 h 2 min left to 80 %"), "Lädt mit 11 kW (gesch.) · noch 1 Std. 2 Min. bis 80 %")
        XCTAssertEqual(tr("Since May 2025."), "Seit May 2025.")
        XCTAssertEqual(tr("In 500 km (at ≈ 20000 km)"), "In 500 km (bei ≈ 20000 km)")
        XCTAssertEqual(tr("12 min · 45 km/h avg"), "12 Min. · Ø 45 km/h")
        XCTAssertEqual(tr("12 min · 30 mph avg"), "12 Min. · Ø 30 mph")
        for lang in L10n.columns where lang != L10n.us {
            L10n.setPreference(lang)
            for n in [1, 5] {
                XCTAssertEqual(tr("\(n) open"), tr("Open: \(n)"), lang)
                XCTAssertNotEqual(tr("\(n) open"), "\(n) open", lang)
            }
        }
    }
}
