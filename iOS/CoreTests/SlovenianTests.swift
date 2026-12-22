import XCTest
@testable import LionFlowCore

/// Slovenian is offered, translates, and the watch has its words.
final class SlovenianTests: XCTestCase {
    private func files() throws -> [String] {
        let here = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        let android = here.deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Android/app/src/main/assets/l10n.tsv")
        let ios = here.deletingLastPathComponent().appendingPathComponent("l10n-ios.tsv")
        return [try String(contentsOf: android, encoding: .utf8), try String(contentsOf: ios, encoding: .utf8)]
    }

    func testSlovenianIsOfferedAndTranslates() throws {
        XCTAssertTrue(L10n.options.contains { $0.0 == "sl" && $0.1 == "Slovenščina" })
        XCTAssertTrue(L10n.columns.contains("sl"))
        L10n.load(try files())
        defer { L10n.setPreference("en") }
        L10n.setPreference("sl")
        XCTAssertEqual(L10n.lang, "sl")
        XCTAssertEqual(tr("Lock"), "Zakleni")
        XCTAssertEqual(tr("Stop at 80 %"), "Ustavi pri 80 %")
        XCTAssertEqual(tr("Use Face ID or Touch ID"), "Uporabi Face ID ali Touch ID")
        XCTAssertEqual(WatchText.table["sl"]?["Lock"], "Zakleni")
        // Czech is still where it was.
        L10n.setPreference("cs")
        XCTAssertEqual(tr("Lock"), "Zamknout")
    }
}
