import XCTest
@testable import LionFlowCore

/// A template that uses a value twice matches only when both places hold the same value, as on Android.
final class RepeatedPlaceholderTests: XCTestCase {
    private let colder = "Schedules run when the forecast is colder than 5°C, and are skipped when it is 5°C or warmer."
    private let warmer = "Schedules run when the forecast is warmer than 73°F, and are skipped when it is 73°F or colder."

    private func android() throws -> String {
        let here = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        let tsv = here.deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Android/app/src/main/assets/l10n.tsv")
        return try String(contentsOf: tsv, encoding: .utf8)
    }

    func testRepeatedValue() throws {
        L10n.load([try android()])
        defer { L10n.setPreference("en") }
        L10n.setPreference("de")
        XCTAssertEqual(tr(colder), "Zeitpläne laufen, wenn die Vorhersage kälter als 5°C ist, und werden bei 5°C oder wärmer übersprungen.")
        XCTAssertEqual(tr(warmer), "Zeitpläne laufen, wenn die Vorhersage wärmer als 73°F ist, und werden bei 73°F oder kälter übersprungen.")
        XCTAssertFalse(tr(colder.replacingOccurrences(of: "is 5°C or", with: "is 6°C or")).hasPrefix("Zeitpläne"))
        XCTAssertEqual(tr("Stop at 80 %"), "Stopp bei 80 %")
        L10n.setPreference("fi")
        XCTAssertEqual(tr(colder), "Aikataulut käyvät, kun ennuste on kylmempi kuin 5°C, ja ohitetaan, kun on 5°C tai lämpimämpää.")
        XCTAssertEqual(tr(warmer), "Aikataulut käyvät, kun ennuste on lämpimämpi kuin 73°F, ja ohitetaan, kun on 73°F tai kylmempää.")
        for lang in L10n.columns where lang != L10n.us {
            L10n.setPreference(lang)
            for s in [colder, warmer] { XCTAssertFalse(tr(s).hasPrefix("Schedules run"), lang) }
        }
    }

    func testEveryRowCompiles() throws {
        for line in try android().split(whereSeparator: \.isNewline).dropFirst() {
            let en = String(line.prefix { $0 != "\t" }).replacingOccurrences(of: "\\n", with: "\n")
            XCTAssertNotNil(L10n.toRegex(en), en)
        }
    }
}
