import SwiftUI
import WidgetKit

/// The widget for CarPlay's dashboard (iOS 26 and newer show iPhone widgets there), drawn like LionFlow's start
/// screen in Android Auto: the car's photo filling it and fading to black at the bottom, the battery in large bold
/// type with its bar, the range with a battery in front, and the range from your own driving under it. It can be
/// put on the Home Screen too. The photo is the one chosen in the app (copied to the shared folder by the app).
struct DriveWidget: Widget {
    var body: some WidgetConfiguration {
        StaticConfiguration(kind: "LionFlowDrive", provider: CarTimeline()) { entry in
            DriveWidgetView(entry: entry)
        }
        .configurationDisplayName("LionFlow · CarPlay")
        .description("Like LionFlow's start screen in Android Auto: the car's photo, battery and range.")
        .supportedFamilies([.systemSmall])
        .driveNoContentMargins()
    }
}

struct DriveWidgetView: View {
    let entry: CarEntry

    private var snap: WidgetSnapshot { entry.snap ?? WidgetSnapshot() }

    /// The photo from the shared folder, when there is one.
    private var photo: UIImage? {
        guard snap.photoStamp != nil, let url = WidgetShelf.photoURL else { return nil }
        return UIImage(contentsOfFile: url.path)
    }

    /// The battery's colour by its level, as in Android Auto: red under 10 %, orange under 20 %, else LionFlow's green.
    private var level: Color {
        guard let b = snap.battery else { return WColor.accent }
        return b < 10 ? Color(hex: 0xFF5A52) : b < 20 ? WColor.orange : WColor.accent
    }

    /// Under the range: what charging is doing while it charges, else the range from your own driving.
    private var subLine: String? { snap.charging ? snap.chargeLine : snap.realRangeText }

    var body: some View {
        let picture = photo
        content(picture != nil)
            .widgetURL(URL(string: "lionflow://open"))
            .driveBackground(picture)
    }

    private func content(_ onPhoto: Bool) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(verbatim: snap.name).font(.system(size: 13, weight: .bold)).foregroundColor(WColor.text)
                .lineLimit(1).minimumScaleFactor(0.7).shadow(color: .black.opacity(onPhoto ? 0.6 : 0), radius: 2, y: 1)
            Spacer(minLength: 2)
            if snap.hasData {
                // The battery in large bold type, the % in the battery's colour.
                (Text(verbatim: snap.batteryText).font(.system(size: 44, weight: .bold)).foregroundColor(WColor.text)
                    + Text(verbatim: snap.battery == nil ? "" : "%").font(.system(size: 20, weight: .bold)).foregroundColor(level))
                    .lineLimit(1).minimumScaleFactor(0.5).shadow(color: .black.opacity(onPhoto ? 0.6 : 0), radius: 3, y: 1)
                bar.padding(.top, 2)
                HStack(spacing: 5) {
                    if snap.fuel {
                        Image(systemName: "fuelpump.fill").font(.system(size: 13, weight: .bold)).foregroundColor(level)
                    } else {
                        BatteryMark().frame(width: 11, height: 16)
                    }
                    (Text(verbatim: snap.rangeText).font(.system(size: 17, weight: .bold))
                        + Text(verbatim: snap.rangeUnit).font(.system(size: 13, weight: .bold)))
                        .foregroundColor(WColor.text).lineLimit(1).minimumScaleFactor(0.6)
                }
                .padding(.top, 7)
                if let line = subLine {
                    HStack(spacing: 3) {
                        if snap.charging { BoltMark().frame(width: 10, height: 10) }
                        Text(verbatim: line).font(.system(size: 11, weight: .semibold)).foregroundColor(WColor.text.opacity(0.85))
                            .lineLimit(1).minimumScaleFactor(0.7)
                    }
                    .padding(.top, 3)
                }
            } else {
                Text(verbatim: snap.note ?? snap.noData).font(.system(size: 13, weight: .medium)).foregroundColor(WColor.muted)
            }
        }
        .padding(13)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
    }

    /// The level as a thin bar, glowing a little in its colour, as in Android Auto.
    private var bar: some View {
        GeometryReader { g in
            let f = CGFloat(min(max((snap.battery ?? 0) / 100, 0), 1))
            ZStack(alignment: .leading) {
                Capsule().fill(Color.white.opacity(0.22))
                Capsule().fill(level).frame(width: max(5, g.size.width * f)).shadow(color: level.opacity(0.75), radius: 2)
            }
        }
        .frame(width: 92, height: 5)
    }
}

private extension View {
    /// The car's photo behind it all, fading to black at the bottom (as Android Auto's start screen), else the
    /// widget's dark background.
    @ViewBuilder func driveBackground(_ photo: UIImage?) -> some View {
        let back = ZStack {
            Rectangle().fill(WColor.bg)
            if let photo = photo {
                Image(uiImage: photo).resizable().scaledToFill()
                LinearGradient(stops: [
                    .init(color: .black.opacity(0.45), location: 0),
                    .init(color: .black.opacity(0.05), location: 0.3),
                    .init(color: .black.opacity(0.55), location: 0.6),
                    .init(color: .black.opacity(0.92), location: 1),
                ], startPoint: .top, endPoint: .bottom)
            }
        }
        if #available(iOSApplicationExtension 17.0, *) {
            containerBackground(for: .widget) { back }
        } else {
            background(back)
        }
    }
}

private extension WidgetConfiguration {
    /// iOS 17 adds margins around a widget's content; this widget lays out its own.
    func driveNoContentMargins() -> some WidgetConfiguration {
        if #available(iOSApplicationExtension 17.0, *) {
            return self.contentMarginsDisabled()
        } else {
            return self
        }
    }
}
