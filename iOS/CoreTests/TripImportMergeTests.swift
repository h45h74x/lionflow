import XCTest
@testable import LionFlowCore

/// merged() looks only near in time; it must give what comparing every row with every row gives.
/// merged() is private, so the trips go in as a .myp file through parse().
final class TripImportMergeTests: XCTestCase {
    private struct Trip {
        var start: Int64
        var end: Int64
        var km: Double
        var kwh = 0.0
        var liters: Double? = nil
    }

    private let min: Int64 = 60_000
    private var severalTwins = 0

    /** "1969-12-31T23:59:59.999Z": as written out, a time at or before 1970 is read as it is. */
    private func stamp(_ ms: Int64) -> String {
        let sec = (ms >= 0 ? ms : ms - 999) / 1000
        let whole = ISO8601DateFormatter().string(from: Date(timeIntervalSince1970: Double(sec)))
        return String(whole.dropLast()) + String(format: ".%03dZ", Int(ms - sec * 1000))
    }

    private func file(_ trips: [JSONObject]) -> String {
        let list = JSONArray()
        for t in trips { list.put(t) }
        return JSONArray([JSONObject().put("trips", list)]).toString()
    }

    private func myp(_ trips: [Trip]) -> [JSONObject] {
        trips.enumerated().map { i, t in
            let o = JSONObject().put("id", "r\(i)").put("startDateTime", stamp(t.start)).put("endDateTime", stamp(t.end))
            o.put("distance", t.km).put("electricConsumption", t.kwh)
            if let l = t.liters { o.put("fuelConsumption", l * 1_000_000) }
            return o
        }
    }

    /** The rules as first written: the first row in `out` that matches wins. */
    private func everyWithEvery(_ rows: [TripImport.Row]) -> [TripImport.Row] {
        var out: [TripImport.Row] = []
        for r in rows {
            let j = r.json
            let start = j.optLong("start")
            let km = j.optDouble("km")
            let kwh = j.optDouble("kwh")
            func twins(_ o: TripImport.Row) -> Bool {
                let a = o.json
                let gap = a.optLong("start") - start
                if abs(gap) > 4 * 60_000 { return false }
                let energyPair = abs(a.optDouble("km") - km) <= max(1.0, 0.15 * max(a.optDouble("km"), km)) &&
                    ((a.optDouble("kwh") > 0) != (kwh > 0))
                let fuelRepeat = a.has("liters") && j.has("liters") && a.optDouble("kwh") <= 0 && kwh <= 0 &&
                    gap == 0 && a.optLong("end") == j.optLong("end") && a.optDouble("km") == km
                return energyPair || fuelRepeat
            }
            if out.filter(twins).count > 1 { severalTwins += 1 }
            guard let t = out.firstIndex(where: twins) else { out.append(r); continue }
            let a = out[t].json
            TripImport.fillFuel(a, j)
            if a.optDouble("kwh") <= 0 {
                let k = a.optDouble("km")
                a.put("kwh", kwh)
                a.put("avg", k > 0 ? kwh / k * 100 : 0.0)
            }
        }
        return out
    }

    /** Reads the trips both ways, checks that they agree, and gives the number of trips merged away. */
    @discardableResult
    private func check(_ trips: [Trip], _ label: String) throws -> Int {
        let objects = myp(trips)
        // A file with one trip has nothing to merge: it gives the row as merged() gets it.
        let rows = try objects.flatMap { try TripImport.parse(file([$0])) }
        XCTAssertEqual(rows.count, trips.count, label)
        let want = everyWithEvery(rows).map { $0.json.toString() }
        let got = try TripImport.parse(file(objects)).map { $0.json.toString() }
        XCTAssertEqual(got, want, label)
        return trips.count - got.count
    }

    func testEdgesGiveTheSameAsEveryWithEvery() throws {
        func car(_ start: Int64) -> Trip { Trip(start: start, end: start + min, km: 10) }
        func energy(_ start: Int64) -> Trip { Trip(start: start, end: start + min, km: 10, kwh: 1.2) }
        XCTAssertEqual(try check([], "empty"), 0)
        // Across the 4 min steps, also around and before 1970.
        for edge in [-20 * min, -4 * min, 0, 4 * min, 1_700_000_000_000] {
            XCTAssertEqual(try check([car(edge - 1), energy(edge)], "step at \(edge)"), 1)
            XCTAssertEqual(try check([car(edge), energy(edge - 4 * min)], "4 min before \(edge)"), 1)
            XCTAssertEqual(try check([car(edge), energy(edge + 4 * min)], "4 min after \(edge)"), 1)
            XCTAssertEqual(try check([car(edge), energy(edge + 4 * min + 1)], "too late after \(edge)"), 0)
            XCTAssertEqual(try check([car(edge), energy(edge - 4 * min - 1)], "too early before \(edge)"), 0)
        }
        // Two match: the first listed wins, also when the other one is in an earlier step.
        XCTAssertEqual(try check([car(5 * min), car(2 * min), energy(4 * min)], "first listed, later step"), 1)
        XCTAssertEqual(try check([car(2 * min), car(5 * min), energy(4 * min)], "first listed, earlier step"), 1)
        // Fuel and no energy: only an exact repeat.
        let fuel = Trip(start: 0, end: min, km: 10, liters: 0.4)
        var longer = fuel
        longer.end += 1
        XCTAssertEqual(try check([fuel, fuel], "same fuel trip"), 1)
        XCTAssertEqual(try check([fuel, longer], "other end"), 0)
    }

    /** The sets of the Kotlin test (same generator and seed), as far as a file can say them. */
    private func trips(_ r: inout KotlinRandom) -> [Trip] {
        func pick<T>(_ l: [T]) -> T { l[r.nextInt(l.count)] }
        let base: Int64 = pick([-20 * min, -4 * min, -1, 0, 1_700_000_000_000])
        let width: Int = pick([1, 3, 10])
        var pool: [Int64] = []
        for _ in 0..<r.nextInt(1, 8) { pool.append(base + Int64(r.nextInt(-width, width + 1)) * min) }
        var out: [Trip] = []
        for _ in 0..<r.nextInt(0, 16) {
            let near: [Int64] = [0, 0, 0, 1, -1, 4 * min, -4 * min, 4 * min + 1, -4 * min - 1]
            let start = pick(pool) + pick(near)
            // A file cannot leave out the start, distance or energy of a row: the draws stay, the values are filled in.
            _ = r.nextInt(12)
            var t = Trip(start: start, end: start + Int64(r.nextInt(2)) * min, km: 0)
            if r.nextInt(8) > 0 { t.km = pick([0.0, 1.0, 1.0, 2.0, 2.5, 10.0, 11.5, 20.0]) }
            if r.nextInt(8) > 0 { t.kwh = pick([0.0, 0.0, 1.2]) }
            if r.nextInt(2) != 0 { t.liters = pick([0.4, 0.5]) }
            out.append(t)
        }
        return out
    }

    func testNearInTimeGivesTheSameAsEveryWithEvery() throws {
        var r = KotlinRandom(7)
        var mergedRows = 0
        // A tenth of the Kotlin test's sets: reading each one as a file is slower than calling merged().
        for n in 0..<3_000 {
            let set = trips(&r)
            mergedRows += try check(set, "set \(n): \(set)")
            if (testRun?.failureCount ?? 0) > 0 { return }
        }
        XCTAssertTrue(mergedRows > 1_000 && severalTwins > 100, "\(mergedRows) merged, \(severalTwins) with a choice")
    }
}
