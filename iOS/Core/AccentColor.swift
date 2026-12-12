import Foundation

/// The accent colour chosen in Settings, as ARGB numbers for every place it is used (phone, watch).
///
/// The setting is "lime" (LionFlow's own) or one of the older named colours, or "hue:N" from the colour slider:
/// N is 0–359 around the colour wheel. Slider colours are always light, so dark text on them stays readable.
/// The same sums are done in the Android app (model/AccentColor.kt): keep the two alike.
struct AccentColor: Equatable {
    /// The colour itself: buttons, fills, and the accent on the dark theme.
    let color: Int64
    /// Darker forms for text and meters on the light theme.
    let inkLight: Int64
    let meterLight: Int64
    /// The soft "all good" colours on the dark and the light theme.
    let okBgDark: Int64
    let okLineDark: Int64
    let okTextDark: Int64
    let okBgLight: Int64
    let okLineLight: Int64
    let okTextLight: Int64
    /// The colour on the light theme: the same colour in a dark tone, with white text on it.
    var colorLight: Int64 = 0

    static let lime = AccentColor(color: 0xFFC6F36B, inkLight: 0xFF3F6600, meterLight: 0xFF558F00,
                                  okBgDark: 0xFF1A1E12, okLineDark: 0xFF2F3A1A, okTextDark: 0xFFE4F7C2, okBgLight: 0xFFEEF5D8, okLineLight: 0xFFD0E39C, okTextLight: 0xFF2A4300)

    private static let named: [String: AccentColor] = [
        "lime": lime,
        "blue": AccentColor(color: 0xFF7DB7FF, inkLight: 0xFF1F5FBF, meterLight: 0xFF2B6FD6,
                            okBgDark: 0xFF121A26, okLineDark: 0xFF1E2C40, okTextDark: 0xFFD6E6FF, okBgLight: 0xFFE3EEFC, okLineLight: 0xFFB9D3F7, okTextLight: 0xFF123A73),
        "teal": AccentColor(color: 0xFF5EEAD4, inkLight: 0xFF0F6E62, meterLight: 0xFF13897A,
                            okBgDark: 0xFF0F1F1D, okLineDark: 0xFF1B3833, okTextDark: 0xFFCFF7F0, okBgLight: 0xFFDDF6F2, okLineLight: 0xFFA9E6DC, okTextLight: 0xFF0B4A42),
        "violet": AccentColor(color: 0xFFB9A6FF, inkLight: 0xFF5A3FC0, meterLight: 0xFF6A4FD6,
                              okBgDark: 0xFF19162A, okLineDark: 0xFF2B2547, okTextDark: 0xFFE5DEFF, okBgLight: 0xFFECE7FD, okLineLight: 0xFFCFC4F7, okTextLight: 0xFF35237A),
        "pink": AccentColor(color: 0xFFFF8FC7, inkLight: 0xFFA3245F, meterLight: 0xFFC2367A,
                            okBgDark: 0xFF24141C, okLineDark: 0xFF3D2230, okTextDark: 0xFFFFD9EC, okBgLight: 0xFFFCE6F1, okLineLight: 0xFFF2BFD9, okTextLight: 0xFF6B1840),
    ]
    /// Where the older named colours sit on the slider.
    private static let namedHue: [String: Int] = ["lime": 80, "blue": 213, "teal": 171, "violet": 253, "pink": 330]

    /// The colours for a setting; anything not understood is lime.
    static func of(_ setting: String) -> AccentColor {
        if var n = named[setting] {
            n.colorLight = darkTone(namedHue[setting] ?? 80)
            return n
        }
        if let h = hue(setting) { return fromHue(h) }
        var l = lime
        l.colorLight = darkTone(80)
        return l
    }

    /// A dark tone of the colour at this point of the wheel, dark enough for white text on it (contrast 4.8 or more).
    /// Yellow and green look brighter than blue at the same lightness, so the lightness is lowered until it is.
    static func darkTone(_ h: Int) -> Int64 {
        for step in 0...25 {
            let c = hsl(Double(h), 0.85, 0.40 - Double(step) * 0.01)
            if 1.05 / (luminance(c) + 0.05) >= 4.8 { return c }
        }
        return hsl(Double(h), 0.85, 0.15)
    }

    /// Relative luminance (WCAG) of an ARGB colour.
    static func luminance(_ c: Int64) -> Double {
        func ch(_ s: Int64) -> Double {
            let v = Double((c >> s) & 0xFF) / 255
            return v <= 0.03928 ? v / 12.92 : pow((v + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * ch(16) + 0.7152 * ch(8) + 0.0722 * ch(0)
    }

    /// The slider position (0–359) for a setting.
    static func hueOf(_ setting: String) -> Int { hue(setting) ?? namedHue[setting] ?? 80 }

    static func setting(_ hue: Int) -> String { "hue:\(((hue % 360) + 360) % 360)" }

    private static func hue(_ setting: String) -> Int? {
        guard setting.hasPrefix("hue:"), let n = Int(setting.dropFirst(4)) else { return nil }
        return ((n % 360) + 360) % 360
    }

    /// A light colour at this point of the wheel, with its darker and softer forms.
    static func fromHue(_ h: Int) -> AccentColor {
        let hd = Double(h)
        // Blue and violet look darker than yellow and green at the same strength: make them paler, so all stay light.
        let bluish = max(0, 1 - abs(hd - 240) / 60)
        return AccentColor(
            color: hsl(hd, 0.92 - 0.12 * bluish, 0.72 + 0.06 * bluish),
            inkLight: hsl(hd, 0.95, 0.24), meterLight: hsl(hd, 0.85, 0.32),
            okBgDark: hsl(hd, 0.25, 0.09), okLineDark: hsl(hd, 0.30, 0.16), okTextDark: hsl(hd, 0.80, 0.90),
            okBgLight: hsl(hd, 0.60, 0.92), okLineLight: hsl(hd, 0.55, 0.78), okTextLight: hsl(hd, 0.85, 0.15),
            colorLight: darkTone(h))
    }

    /// Hue in degrees, saturation and lightness 0–1, to an opaque ARGB number.
    static func hsl(_ h: Double, _ s: Double, _ l: Double) -> Int64 {
        let c = (1 - abs(2 * l - 1)) * s
        let hp = h.truncatingRemainder(dividingBy: 360) / 60
        let x = c * (1 - abs(hp.truncatingRemainder(dividingBy: 2) - 1))
        let (r, g, b): (Double, Double, Double)
        switch Int(hp) {
        case 0: (r, g, b) = (c, x, 0)
        case 1: (r, g, b) = (x, c, 0)
        case 2: (r, g, b) = (0, c, x)
        case 3: (r, g, b) = (0, x, c)
        case 4: (r, g, b) = (x, 0, c)
        default: (r, g, b) = (c, 0, x)
        }
        let m = l - c / 2
        func ch(_ v: Double) -> Int64 { Int64(min(255, max(0, ((v + m) * 255).rounded()))) }
        return (0xFF << 24) | (ch(r) << 16) | (ch(g) << 8) | ch(b)
    }
}
