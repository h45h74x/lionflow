import XCTest
@testable import LionFlowCore

/// American English is offered beside British, and differs only where the words or the spelling do.
final class AmericanEnglishTests: XCTestCase {
    func testAmericanEnglish() throws {
        let here = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        let android = here.deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Android/app/src/main/assets/l10n.tsv")
        let ios = here.deletingLastPathComponent().appendingPathComponent("l10n-ios.tsv")
        L10n.load([try String(contentsOf: android, encoding: .utf8), try String(contentsOf: ios, encoding: .utf8)])
        defer { L10n.setPreference("en") }
        XCTAssertTrue(L10n.options.contains { $0.0 == "en" && $0.1 == "English (UK)" })
        XCTAssertTrue(L10n.options.contains { $0.0 == "en-US" && $0.1 == "English (US)" })
        L10n.setPreference("en-US")
        XCTAssertEqual(L10n.lang, "en-US")
        XCTAssertEqual(tr("Accent colour"), "Accent color")
        XCTAssertEqual(tr("Bonnet"), "Hood")
        XCTAssertEqual(tr("Colour"), "Color")
        XCTAssertEqual(tr("Price per litre (kr/l)"), "Price per liter (kr/l)")
        // The same in both: left as it is, also with values in it.
        XCTAssertEqual(tr("Lock"), "Lock")
        XCTAssertEqual(tr("Stop at 80 %"), "Stop at 80 %")
        L10n.setPreference("en")
        XCTAssertEqual(tr("Accent colour"), "Accent colour")
    }
}
