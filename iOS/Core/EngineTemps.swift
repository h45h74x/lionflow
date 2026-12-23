import Foundation

/// The temperatures of a petrol or diesel engine (°C), for the cars that send them (seen on a Peugeot Traveller):
/// engines › type "Thermic" › extension › thermic › coolant / oil › temp. As old as the car's last report.
enum EngineTemps {
    static func coolant(_ raw: JSONObject) -> Double? { temp(raw, "coolant") }
    static func oil(_ raw: JSONObject) -> Double? { temp(raw, "oil") }

    private static func temp(_ raw: JSONObject, _ part: String) -> Double? {
        let engines = raw.optJSONArray("engines")?.objects() ?? []
        for e in engines {
            guard let t = e.obj("extension", "thermic", part)?.num("temp") else { continue }
            // Far outside what an engine can have: a "no reading" code, not a temperature.
            return t > -40 && t < 200 ? t : nil
        }
        return nil
    }
}
