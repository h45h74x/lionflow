import XCTest
@testable import LionFlowCore

final class TripTagsTests: XCTestCase {
    private func trip(_ i: Int) -> Trip {
        Trip(id: "t\(i)", startMillis: 1_000_000 * Int64(i + 1), endMillis: nil, distanceKm: 10 + Double(i), durationSec: 1800, kwh: nil, avgKwhPer100: nil, avgSpeedKmh: nil)
    }

    func testManyAtOnceIsTheSameAsOneByOne() {
        // An existing tag, trips that already have one (by hand and automatic), and nearly the most marks kept.
        var marks: [String: TagMark] = [:]
        for i in 0..<2995 { marks["old\(i)"] = TagMark(tag: "w", auto: false, km: 1, speed: nil, at: 10_000 + Int64(i)) }
        marks["t1"] = TagMark(tag: "w", auto: true, km: 11, speed: nil, at: 2_000_000)
        marks["t2"] = TagMark(tag: "", auto: false, km: 12, speed: nil, at: 3_000_000)
        let saved = TripTags.toJson(TagData(tags: [TripTag(id: "w", name: "Work", color: 3)], marks: marks))
        // Nine names, so the colours wrap round; the same name again in other letters.
        let names = ["Home", "work", " WORK ", "Gym", "home", "a", "b", "c", "d", "e", "f", "g", "A name longer than the limit of 24", "A name longer than the limit of 24"]
        let picks = names.enumerated().map { (trip($0.offset), $0.element) }
        var writes = 0
        func fresh(_ onSave: @escaping (String) -> Void) -> TripTags {
            let t = TripTags(load: { saved }, save: onSave)
            t.clock = { 1_795_000_000_000 }
            return t
        }

        let single = fresh { _ in }
        for (t, n) in picks {
            let tag = single.byName(n) ?? single.create(n, single.data.tags.count % TripTags.colors)
            single.set(t, tag.id)
        }
        let bulk = fresh { _ in writes += 1 }
        bulk.setByName(picks)

        XCTAssertEqual(bulk.data.tags, single.data.tags)
        XCTAssertEqual(bulk.data.marks, single.data.marks)
        XCTAssertEqual(writes, 1)
        bulk.setByName([])
        XCTAssertEqual(writes, 1)
    }
}
