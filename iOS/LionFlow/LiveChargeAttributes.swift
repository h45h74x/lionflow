import Foundation
import ActivityKit

/// The data a charging / pre-heating Live Activity shows. This file is part of both the app and the widget target
/// (see `project.yml`), so both sides use the same type. It holds no secrets and no position.
@available(iOS 16.1, *)
struct LiveChargeAttributes: ActivityAttributes {
    struct ContentState: Codable, Hashable {
        var line = ""
        var battery = ""
        var range = ""
        var charging = true
    }
    var carName: String
}
