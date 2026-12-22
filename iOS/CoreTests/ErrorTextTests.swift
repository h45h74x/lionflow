import XCTest
@testable import LionFlowCore

/// A refused command reads "Pre-heating: <reason> (code 400 · Peugeot says: …)". Every part must be translated
/// whole: without the "{0}: {1} (code {2} · {3})" template the "{0} or {1}" template caught it and gave
/// "Your car eller subscription". (A general "{0}: {1}" template would break other texts, see AndroidParityTests.)
final class ErrorTextTests: XCTestCase {
    func testARefusedCommandIsTranslatedWhole() throws {
        let here = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        let android = here.deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Android/app/src/main/assets/l10n.tsv")
        L10n.load([try String(contentsOf: android, encoding: .utf8)])
        defer { L10n.setPreference("en") }
        L10n.setPreference("nb")
        XCTAssertEqual(
            tr("Pre-heating: Your car or subscription doesn't support this command (code 400 · Peugeot says: authorization.denied.cvs.response.no.matching.service.key)"),
            "Forvarming: Bilen eller abonnementet ditt støtter ikke denne kommandoen (kode 400 · Peugeot sier: authorization.denied.cvs.response.no.matching.service.key)"
        )
    }
}
