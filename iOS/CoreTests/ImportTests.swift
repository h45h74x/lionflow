import XCTest
@testable import LionFlowCore

/// Trip files from other apps (LionFlow's own CSV, the carmaker app's CSV in several languages, its .myp export) and
/// dates written in many ways, read by the iPhone app and compared with what the Android app's reader made of the
/// very same text. Android's answers were made with the clock on Norwegian time, so this runs on Norwegian time too.
final class ImportTests: ParityTestCase {
    override func setUp() {
        super.setUp()
        TripImport.timeZone = TimeZone(identifier: "Europe/Oslo")!
    }

    override func tearDown() {
        TripImport.timeZone = TimeZone.current
        super.tearDown()
    }

    func testTripFilesReadLikeAndroid() throws {
        let input = try JSONObject(text("import_inputs.json"))
        let want = try XCTUnwrap(expected("import_expected.json") as? [String: Any])
        XCTAssertEqual(want["zone"] as? String, "Europe/Oslo")
        let files = try input.getJSONArray("files").objects()
        let wantFiles = try XCTUnwrap(want["files"] as? [[String: Any]])
        XCTAssertEqual(files.count, wantFiles.count)
        var rowsSeen = 0
        for (f, w) in zip(files, wantFiles) {
            let name = f.optString("name")
            XCTAssertEqual(name, w["name"] as? String)
            let wantRows = w["rows"] as? [[String: Any]]
            do {
                let rows = try TripImport.parse(f.optString("text"))
                guard let wantRows = wantRows else {
                    miss(name, "\(rows.count) rows", "error \(w["error"] ?? "?")")
                    continue
                }
                same("\(name): rows", String(rows.count), String(wantRows.count))
                for (i, (r, wr)) in zip(rows, wantRows).enumerated() {
                    sameJSONText("\(name)[\(i)]", r.json.toString(), wr["json"] as? String)
                    same("\(name)[\(i)].tag", r.tag, wr["tag"] as? String)
                    rowsSeen += 1
                }
            } catch {
                if wantRows != nil { miss(name, "error \(error)", "\(wantRows!.count) rows") }
            }
        }
        XCTAssertGreaterThan(rowsSeen, 25)
    }

    func testAnEmptyExportIsToldApart() {
        XCTAssertTrue(TripImport.holdsNoTrips("[]"))
        XCTAssertTrue(TripImport.holdsNoTrips("\u{FEFF} [ ]\n"))
        XCTAssertTrue(TripImport.holdsNoTrips("[{\"vin\":\"VXKUHZKXZN4123456\",\"trips\":[]}]"))
        XCTAssertFalse(TripImport.holdsNoTrips("[{\"vin\":\"VXKUHZKXZN4123456\",\"trips\":[{\"id\":1}]}]"))
        XCTAssertFalse(TripImport.holdsNoTrips("{\"something\":\"else\"}"))
        XCTAssertFalse(TripImport.holdsNoTrips("Date;Distance\n"))
        XCTAssertFalse(TripImport.holdsNoTrips("[oops"))
    }

    func testDatesReadLikeAndroid() throws {
        let want = try XCTUnwrap(expected("import_expected.json") as? [String: Any])
        let dates = try XCTUnwrap(want["dates"] as? [[Any]])
        XCTAssertGreaterThan(dates.count, 80)
        var read = 0
        for d in dates {
            guard let s = d[0] as? String else { continue }
            let got = TripImport.date(s)
            sameLong("date «\(s)»", got, d[1])
            if got != nil { read += 1 }
        }
        XCTAssertGreaterThan(read, 40)
    }

    func testServerCopyOfAnImportedTripIsLeftOut() {
        let min: Int64 = 60_000
        func trip(_ id: String, _ from: Int64, _ to: Int64?, _ km: Double = 10) -> Trip {
            Trip(id: id, startMillis: from * min, endMillis: to.map { $0 * min }, distanceKm: km,
                 durationSec: nil, kwh: nil, avgKwhPer100: nil, avgSpeedKmh: nil)
        }
        func left(_ trips: [Trip], vin: String = "VF3SYNTHETIC123456", edits: String = "", tags: TagData = TagData()) -> [String] {
            TripImport.oneCopyPerDrive(trips, vin, TripEdits(edits), tags).map { $0.id }
        }
        let s = trip("s", 100, 120)
        let a = trip("myp--a", 100, 120)
        XCTAssertEqual(left([s, trip("myp--a", 101, 121)]), ["s"])
        XCTAssertEqual(left([trip("csv-a", 100, 120), s]), ["s"])
        XCTAssertEqual(left([s, trip("myp--a", 200, 220)]), ["s", "myp--a"])
        XCTAssertEqual(left([a, trip("csv-b", 100, 120)]), ["myp--a", "csv-b"])
        XCTAssertEqual(left([a, a]), ["myp--a"])
        XCTAssertEqual(left([trip("s", 100, 110), trip("myp--a", 110, 120)]), ["s", "myp--a"])
        XCTAssertEqual(left([trip("s", 100, 111), trip("csv-a", 110, 120)]), ["s", "csv-a"])
        XCTAssertEqual(left([s, trip("imp-1", 100, 120), trip("car-1", 100, 120)]), ["s", "imp-1", "car-1"])
        XCTAssertEqual(left([trip("car-1", 100, 120), a]), ["car-1", "myp--a"])
        XCTAssertEqual(left([s, trip("myp--a", 100, nil), trip("myp--b", 100, 100)]), ["s", "myp--a", "myp--b"])
        let row = trip("myp--a", 100, 220, 40)
        XCTAssertEqual(left([trip("s", 100, 120, 20), trip("t", 200, 220, 20), row]), ["s", "t"])
        XCTAssertEqual(left([trip("s", 100, 120, 12), row]), ["s", "myp--a"])
        XCTAssertEqual(left([trip("s", 100, 160, 30), trip("myp--a", 100, 120, 15), trip("myp--b", 140, 160, 15)]), ["s"])
        XCTAssertEqual(left([trip("s", 0, 16_000, 2), trip("myp--a", 500, 560, 40)]), ["s", "myp--a"])
        XCTAssertEqual(left([trip("late", 900, 920), trip("myp--1", 300, 320), trip("long", 100, 400, 100),
                             trip("myp--2", 900, 920), trip("short", 200, 210, 4)]), ["late", "long", "short"])

        func mark(_ tag: String, _ auto: Bool) -> TagData {
            TagData(marks: ["myp--a": TagMark(tag: tag, auto: auto, km: 10, speed: nil, at: 0)])
        }
        XCTAssertEqual(left([s, a], tags: mark("t1", false)), ["s", "myp--a"])
        XCTAssertEqual(left([s, a], tags: mark("t1", true)), ["s"])
        XCTAssertEqual(left([s, a], tags: mark("", false)), ["s"])
        XCTAssertEqual(left([s, a], edits: "{\"edits\":{\"myp--a\":{\"km\":11}}}"), ["s", "myp--a"])
        XCTAssertEqual(left([s, a], edits: "{\"deleted\":[\"s\"]}"), ["s", "myp--a"])
        let later = trip("myp--a", 500, 520)
        XCTAssertEqual(left([s, later], edits: "{\"edits\":{\"s\":{\"start\":30000000,\"end\":31200000}}}"), ["s"])
        XCTAssertEqual(left([trip("s", 500, 520), later], edits: "{\"edits\":{\"s\":{\"km\":2}}}"), ["s", "myp--a"])

        XCTAssertEqual(left([s, trip("myp-999999-1", 100, 120)]), ["s", "myp-999999-1"])
        XCTAssertEqual(left([s, trip("myp-123456-1", 100, 120)]), ["s"])
        XCTAssertEqual(left([s, trip("myp-abc12x-1", 100, 120)], vin: "VF3SYNTHETICABC12X"), ["s"])
        XCTAssertEqual(left([s, trip("myp-123456-1", 100, 120)], vin: ""), ["s", "myp-123456-1"])
    }

    func testMypFuelIsReadInLitresAndFilledIn() throws {
        func row(_ id: Int, _ extra: String = "", _ at: String = "08:00") -> String {
            "{\"id\":\(id),\"start\":{\"date\":\"2020-01-02T\(at):00.000Z\",\"mileage\":100},\"end\":{\"date\":\"2020-01-02T09:00:00.000Z\",\"mileage\":110},\"distance\":10\(extra)}"
        }
        func parse(_ rows: String...) throws -> [JSONObject] {
            try TripImport.parse("[{\"vin\":\"VF3SYNTHETIC000001\",\"trips\":[\(rows.joined(separator: ","))]}]").map { $0.json }
        }
        let fuel = ",\"fuelConsumption\":500000"

        let read = try parse(row(1, fuel))[0]
        XCTAssertEqual(read.optDouble("liters"), 0.5, accuracy: 1e-9)
        let shown = CarTrips.importedTrip(read)
        XCTAssertEqual(shown.liters, 0.5)
        XCTAssertEqual(shown.avgLPer100, 5.0)
        XCTAssertNil(shown.fuelEndPct)

        for none in ["", ",\"fuelConsumption\":0", ",\"fuelConsumption\":2147483600", ",\"fuelConsumption\":-1"] {
            XCTAssertFalse(try parse(row(1, none))[0].has("liters"), none)
        }

        let pair = try parse(row(1), row(2, ",\"electricConsumption\":2" + fuel, "08:01"))
        XCTAssertEqual(pair.count, 1)
        XCTAssertEqual(pair[0].optDouble("liters"), 0.5, accuracy: 1e-9)

        XCTAssertEqual(try parse(row(1, fuel), row(2, fuel)).count, 1)
        XCTAssertEqual(try parse(row(1, fuel), row(2, fuel, "08:01")).count, 2)
        XCTAssertEqual(try parse(row(1), row(2)).count, 2)

        let stored = try JSONObject("{\"km\":10}")
        TripImport.fillFuel(stored, try JSONObject("{\"km\":99,\"liters\":0.5}"))
        TripImport.fillFuel(stored, try JSONObject("{\"liters\":0.9}"))
        XCTAssertEqual(stored.optDouble("km"), 10)
        XCTAssertEqual(stored.optDouble("liters"), 0.5)

        var server = shown
        server.id = "s"
        let both = TripImport.oneCopyPerDrive([server, shown], "VF3SYNTHETIC000001", TripEdits(""), TagData())
        XCTAssertEqual(FuelStats.liters(both), 0.5)
    }

    /// A file exported on one phone reads the same on another, whatever its clock is set to: the times are written
    /// without a time zone, and read back in the phone's own.
    func testOwnFileKeepsItsClockTimes() throws {
        for zone in ["UTC", "America/New_York", "Asia/Kolkata", "Pacific/Auckland"] {
            TripImport.timeZone = TimeZone(identifier: zone)!
            let rows = try TripImport.parse("id,start,end,distance_km\na,2026-06-01 10:00,2026-06-01 11:30,50")
            XCTAssertEqual(rows.count, 1)
            let start = rows[0].json.optLong("start")
            var cal = Calendar(identifier: .gregorian)
            cal.timeZone = TimeZone(identifier: zone)!
            let c = cal.dateComponents([.year, .month, .day, .hour, .minute], from: Date(timeIntervalSince1970: Double(start) / 1000))
            XCTAssertEqual([c.year, c.month, c.day, c.hour, c.minute], [2026, 6, 1, 10, 0], zone)
            XCTAssertEqual(rows[0].json.optLong("end") - start, 90 * 60_000, zone)
        }
    }
}
