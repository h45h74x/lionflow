import XCTest
@testable import LionFlowCore

/// The recall button opens the brand's own page for the country, or a search where none is known.
final class RecallsTests: XCTestCase {
    func testOpensTheOfficialPageOfBrandAndCountry() {
        XCTAssertEqual(Recalls.url(.ds, "FR"), "https://www.dsautomobiles.fr/votreds/votreds-et-vous/campagne-de-rappel.html")
        XCTAssertEqual(Recalls.url(.peugeot, "no"), "https://www.peugeot.no/din-bil/vedlikehold-din-bil/kontroller-utestaende-innkallingsaksjoner.html")
        XCTAssertEqual(Recalls.url(.vauxhall, "GB"), "https://www.vauxhall.co.uk/owners/maintenance-and-repair/vehicle-recall-check.html")
    }

    func testSearchesWhereNoPageIsKnown() {
        XCTAssertNil(Recalls.page(.citroen, "JP"))
        XCTAssertEqual(Recalls.url(.citroen, "JP"), "https://www.google.com/search?q=Citro%C3%ABn%20recall%20VIN%20check%20Japan")
        XCTAssertNotNil(URL(string: Recalls.url(.ds, "NO")))
    }
}
