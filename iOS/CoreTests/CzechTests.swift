import XCTest
@testable import LionFlowCore

/// Czech is offered, every text has a Czech translation, and the watch has its words.
final class CzechTests: XCTestCase {
    private func files() throws -> [String] {
        let here = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        let android = here.deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Android/app/src/main/assets/l10n.tsv")
        let ios = here.deletingLastPathComponent().appendingPathComponent("l10n-ios.tsv")
        return [try String(contentsOf: android, encoding: .utf8), try String(contentsOf: ios, encoding: .utf8)]
    }

    func testCzechIsOfferedAndTranslates() throws {
        XCTAssertTrue(L10n.options.contains { $0.0 == "cs" && $0.1 == "Čeština" })
        XCTAssertTrue(L10n.columns.contains("cs"))
        L10n.load(try files())
        defer { L10n.setPreference("en") }
        L10n.setPreference("cs")
        XCTAssertEqual(L10n.lang, "cs")
        XCTAssertEqual(tr("Lock"), "Zamknout")
        XCTAssertEqual(tr("Stop at 80 %"), "Zastavit na 80 %")
        XCTAssertEqual(tr("Use Face ID or Touch ID"), "Použít Face ID nebo Touch ID")
        XCTAssertEqual(WatchText.table["cs"]?["Lock"], "Zamknout")
        // The other languages are where they were.
        L10n.setPreference("da")
        XCTAssertEqual(tr("Lock"), "Lås")
    }

    func testEveryLineHasAllFourteenLanguages() throws {
        for text in try files() {
            let lines = text.split(separator: "\n", omittingEmptySubsequences: true)
            XCTAssertEqual(lines.first.map(String.init)?.hasSuffix("\tcs\tsl\ten-US"), true)
            for line in lines {
                let cols = line.split(separator: "\t", omittingEmptySubsequences: false)
                // One more only where American English differs from British.
                XCTAssertTrue(cols.count == 14 || cols.count == 15, String(line.prefix(60)))
                XCTAssertFalse(cols.contains { $0.isEmpty }, String(line.prefix(60)))
            }
        }
    }
}
