import SwiftUI
import UserNotifications

// The Charging tab: how full the battery is, what the charger is doing, the car's own limit, and the charging log.

private func f1(_ v: Double) -> String { Fmt.fixed(v, v < 10 ? 1 : 0) }
private func kwhText(_ v: Double) -> String { Fmt.fixed(v, v < 100 ? 1 : 0) + " kWh" }
private func money(_ v: Double, _ currency: String) -> String { Fmt.fixed(v, v < 10 ? 1 : 0) + " " + currency }
private func durText(_ hours: Double) -> String {
    let m = JSONValue.javaInt(hours * 60)
    return m >= 60 ? "\(m / 60) h \(m % 60) min" : "\(m) min"
}
private func pct(_ v: Double) -> String { String(JSONValue.javaInt(v)) }
private func price(_ text: String) -> Double { JSONValue.javaParseDouble(text.replacingOccurrences(of: ",", with: ".")) ?? 0.0 }
private func onlyPrice(_ text: String) -> String { String(text.filter { $0.isNumber || $0 == "." || $0 == "," }.prefix(6)) }

struct ChargingView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    @Environment(\.confirm) private var confirm
    @State private var pickStart = false
    let wide: Bool

    var body: some View {
        let ui = model.ui
        let st = ui.status
        let s = model.prefs
        ScreenColumn(wide: wide, refreshing: model.ui.refreshing, onRefresh: { model.refresh() }) {
            if st?.energyType == "Fuel" {
                ScreenHeader(kicker: ui.vehicle.map { model.vehicleKind($0) } ?? s.carName, title: "Battery")
                LfCard { T("Charging controls are unavailable. Fuel level and range are on the Home screen.").font(LfType.body).foregroundColor(c.text2) }
            } else {
                ScreenHeader(kicker: s.carName, title: "Battery")
                gauge(st, s)
                HStack(spacing: 10) {
                    LfIcon(LfIcons.bolt, c.accentInk, 20)
                    T(chargingLine(st, s)).font(.system(size: 14)).foregroundColor(c.okText).frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding(14)
                .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(c.okBg))
                .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(c.okLine, lineWidth: 1))
                TimeToTarget()
                details(ui, st, s)
                if model.remoteReady { chargeButton(ui, st) }
                T("Charging power is worked out by LionFlow (the car only reports range per hour): measured from the energy added between two car reports, or estimated from the time left until then. Scheduled start time is set in the car or in the MyPeugeot app; “Stop charging” works by turning the scheduled start on (the car then waits for that time). “Turn off” beside it lets the car charge as soon as it is plugged in again.")
                    .font(LfType.tiny).foregroundColor(c.muted)
                if model.remoteReady { CarLimitCard() } else { RemoteSetupHint() }
                ChargeLogSection()
            }
        }
    }

    private func gauge(_ st: VehicleStatus?, _ s: AppSettings) -> some View {
        ZStack {
            Ring(fraction: (st?.batteryPct ?? 0) / 100, color: c.meter, size: 210)
            VStack(spacing: 0) {
                (Text(verbatim: wholeNumber(st?.batteryPct)).foregroundColor(c.text).font(.system(size: 54, weight: .semibold))
                    + Text(verbatim: " %").foregroundColor(c.muted).font(.system(size: 24, weight: .semibold)))
                Plain("≈ \(fmtDistance(st?.rangeKm, s))").font(.system(size: 14)).foregroundColor(c.muted)
            }
        }
        .frame(maxWidth: .infinity)
        .frame(height: 230)
        .accessibilityElement(children: .combine)
    }

    private func details(_ ui: UiState, _ st: VehicleStatus?, _ s: AppSettings) -> some View {
        let power = ChargePower.powerLabel(st) ?? (st?.isCharging == true ? "Calculating…" : "—")
        var rate = "—"
        if let r = st?.chargingRateKmh, r > 0 { rate = fmtDistance(r, s) + "/h" }
        let kind = st?.chargingMode == "Quick" ? "Fast (DC)" : (st?.chargingMode == "Slow" ? "AC" : "—")
        var start = "Not set"
        let sched = st.flatMap { ChargePower.scheduledStart($0) }
        if let t = sched { start = TimeFmt.hm(t.hour, t.minute) }
        var health = "—"
        if let h = st?.batteryHealthPct { health = pct(h) + " %" }
        // The car waits for the scheduled time (like the timer button in the car); set or turned off here.
        // Not while LionFlow's own charging times use it (like the Android app).
        let canChange = model.remoteReady && ui.commandInProgress == nil && !s.chargeWindowOn
        return LfCard {
            DetailRow(label: "Charging power", value: power)
            LfDivider()
            DetailRow(label: "Range added per hour", value: rate, translate: false)
            LfDivider()
            DetailRow(label: "Type", value: kind)
            LfDivider()
            DetailRow(label: "Scheduled start", value: start, action: canChange ? "Change" : nil) { pickStart = true }
                .sheet(isPresented: $pickStart) {
                    ScheduledStartSheet(
                        hour: sched?.hour ?? st?.nextDelayedHour ?? 23, minute: sched?.minute ?? st?.nextDelayedMinute ?? 0,
                        canTurnOff: sched != nil,
                        onSet: { h, m in
                            pickStart = false
                            if st?.isCharging == true {
                                confirm(tr("Charging pauses until {0}. Set the scheduled start?").replacingOccurrences(of: "{0}", with: TimeFmt.hm(h, m))) { model.setScheduledStart(h, m) }
                            } else {
                                model.setScheduledStart(h, m)
                            }
                        },
                        onTurnOff: {
                            pickStart = false
                            confirm(st?.plugged == true ? "Turn off scheduled start? Charging starts now." : "Turn off scheduled start?") { model.clearScheduledStart() }
                        },
                        onCancel: { pickStart = false })
                }
            if model.remoteReady && !s.chargeWindowOn {
                ToggleRow(title: "Always charge right away",
                          subtitle: "If the car turns its own scheduled start back on and waits when you plug in, LionFlow starts charging when you open the app. Once each time you plug in, and not after you stop charging yourself.",
                          on: s.chargeRightAway) { v in model.update { $0.chargeRightAway = v } }
            }
            LfDivider()
            DetailRow(label: "Battery health", value: health, translate: false)
            EstimatedHealth(compact: false)
        }
    }

    private func chargeButton(_ ui: UiState, _ st: VehicleStatus?) -> some View {
        let charging = st?.isCharging == true
        let sending = ui.commandInProgress?.contains("harg") == true
        return PrimaryButton(sending ? "Sending…" : (charging ? "Stop charging" : "Charge now"), enabled: st?.plugged == true && ui.commandInProgress == nil) {
            confirm(charging ? "Stop charging" : "Start charging now") { model.charging(!charging) }
        }
    }
}

private struct DetailRow: View {
    @Environment(\.lf) private var c
    let label: String
    let value: String
    var translate = true
    var action: String? = nil
    var onAction: () -> Void = {}

    var body: some View {
        HStack(spacing: 0) {
            T(label).font(.system(size: 14)).foregroundColor(c.muted).frame(maxWidth: .infinity, alignment: .leading)
            (translate ? T(value) : Plain(value)).font(LfType.label).foregroundColor(c.text)
            if let action = action {
                T(action).font(LfType.label).foregroundColor(c.accentInk).padding(.vertical, 6).padding(.leading, 14).tap(onAction)
            }
        }
        .padding(.vertical, 2)
    }
}

/// Battery health estimated from the phone's own charging log, shown under the car's official figure. Only for
/// cars that report the energy in the battery and whose size when new is known (set in Settings or reported).
struct EstimatedHealth: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    let compact: Bool

    var body: some View {
        if let st = model.ui.status, st.residualKwh != nil {
            let newKwh: Double? = model.prefs.batteryKwh > 0 ? model.prefs.batteryKwh : st.capacityKwh
            let est = ChargeSession.healthEstimate(ChargeLog.healthSessions(newKwh), newKwh)
            let value = est.map { "≈ \(pct($0.0)) %" }
            if compact {
                if let value = value { T("Estimated: \(value)").font(LfType.tiny).foregroundColor(c.muted) }
            } else {
                LfDivider()
                VStack(alignment: .leading, spacing: 2) {
                    HStack {
                        T("Estimated battery health based on charging sessions").font(.system(size: 14)).foregroundColor(c.muted)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        Plain(value ?? "—").font(LfType.label).foregroundColor(c.text)
                    }
                    T(est != nil ? "(not an official number) · from \(est!.1) sessions" : "(not an official number) · needs 3 charging sessions of 15 % or more")
                        .font(LfType.tiny).foregroundColor(c.muted)
                    // Start over, e.g. after sessions counted with a wrong battery size.
                    if est != nil {
                        T("Start the estimate over").font(LfType.tiny).foregroundColor(c.accentInk).padding(.vertical, 4)
                            .tap { ChargeLog.resetHealth() }
                    }
                }
                .padding(.vertical, 2)
            }
        }
    }
}

/** Shown where remote buttons would be when remote control isn't set up (nothing if the car can't do it). */
struct RemoteSetupHint: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    var body: some View {
        if model.remotePossible {
            T("Remote control isn't set up — tap to enable").font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk)
                .padding(.vertical, 4)
                .tap { model.openRemoteSetup() }
            NeedsPackHint(electric: true)
        }
    }
}

/// When the battery reaches the user's % (Settings' charge limit, 80 % at first), and a notification for it with a
/// "Stop charging" button (see ChargeStop). Worked out from the car's time to 100 %: AC charging is steady, so the
/// time to the % is that time scaled by how much of the climb is left.
private struct TimeToTarget: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var platform: Platform
    @Environment(\.lf) private var c
    @ObservedObject private var stop = ChargeStop.shared

    private func setTarget(_ pct: Int) {
        let p = min(max(pct, 50), 100)
        if p != model.prefs.chargeLimitPct { model.update { $0.chargeLimitPct = p } }
    }

    private func turn(_ on: Bool) {
        model.update { $0.chargeLimitOn = on }
        if on {
            // Asked only now, when the user turns it on.
            CarNotifier.ask { Task { @MainActor in stop.checkPermission(); stop.sync(model) } }
        } else if let vin = model.ui.vehicle?.vin {
            stop.cancel(vin)
        }
    }

    var body: some View {
        let ui = model.ui
        let s = model.prefs
        let target = s.chargeLimitPct
        // Charging and the car's battery %: only then is there a time to show and a notification to set.
        let charging: VehicleStatus? = (ui.status?.isCharging == true && ui.status?.batteryPct != nil) ? ui.status : nil
        let soc = charging?.batteryPct
        // Always shown (also when the car isn't charging), so the limit can be set before plugging in.
        LfCard {
            if let st = charging, let soc = soc, st.remainingMinutes != nil {
                if soc >= Double(target) {
                    T("Already past \(target) %").font(LfType.body).foregroundColor(c.text2)
                } else if let at = ChargeStop.reachAt(st, target) {
                    let parts = Calendar.current.dateComponents([.hour, .minute], from: Date(timeIntervalSince1970: Double(at) / 1000))
                    let clock = TimeFmt.hm(parts.hour ?? 0, parts.minute ?? 0)
                    let left = Int((at - nowMillis()) / 60_000)
                    T("Reaches \(target) % at \(clock)").font(.system(size: 18, weight: .semibold)).foregroundColor(c.text)
                    T("In " + (left >= 60 ? "\(left / 60) h \(left % 60) min" : "\(left) min")).font(LfType.small).foregroundColor(c.muted)
                }
            }
            HStack(spacing: 12) {
                T("LionFlow charge limit").font(LfType.label).foregroundColor(c.text).frame(maxWidth: .infinity, alignment: .leading)
                LfToggle(on: s.chargeLimitOn, label: "LionFlow charge limit") { turn($0) }
            }
            HStack(spacing: 0) {
                TargetStep(icon: "minus", label: "Less") { setTarget(target - 5) }
                Plain("\(target) %").font(LfType.label).foregroundColor(c.text).frame(minWidth: 56)
                TargetStep(icon: LfIcons.plus, label: "More") { setTarget(target + 5) }
                Spacer(minLength: 0)
            }
            if let line = note(soc, target, s.chargeLimitOn) {
                line.font(LfType.tiny).foregroundColor(c.muted)
            }
            if s.chargeLimitOn && (soc ?? 0) < Double(target) && stop.scheduled[ui.vehicle?.vin ?? ""] == nil {
                if stop.permission == .denied {
                    SecondaryButton("Allow notifications") { platform.openAppSettings() }.padding(.top, 10)
                } else if stop.permission == .notDetermined {
                    SecondaryButton("Allow notifications") { CarNotifier.ask { Task { @MainActor in stop.checkPermission(); stop.sync(model) } } }.padding(.top, 10)
                }
            }
        }
        .onAppear { stop.checkPermission() }
    }

    /** What happens at the %: the notification is set, can't come, or LionFlow hasn't set it (yet). `soc` is nil when
     *  the car isn't charging: the notification is then set once LionFlow sees it charging. */
    private func note(_ soc: Double?, _ target: Int, _ on: Bool) -> Text? {
        if !on { return T("Turn on for a notification with a Stop charging button when the battery gets there.") }
        if let soc = soc, soc >= Double(target) { return T("Stop charging yourself, or set a higher %.") }
        if let at = stop.scheduled[model.ui.vehicle?.vin ?? ""] {
            let parts = Calendar.current.dateComponents([.hour, .minute], from: Date(timeIntervalSince1970: Double(at) / 1000))
            return T("A notification with a Stop charging button comes at \(TimeFmt.hm(parts.hour ?? 0, parts.minute ?? 0)). LionFlow reads the car again before it stops charging.")
        }
        if stop.permission == .denied { return T("Allow notifications for LionFlow in the iPhone's Settings to get the reminder") }
        if stop.permission == .notDetermined || soc == nil { return nil }
        return T("No notification is set for this charging session: it started while LionFlow was closed. It is set the next time LionFlow reads the car.")
    }
}

/** − and + beside the charge-stop %. */
private struct TargetStep: View {
    @Environment(\.lf) private var c
    let icon: String
    let label: String
    let action: () -> Void
    var body: some View {
        Button(action: action) { LfIcon(icon, c.accentInk, 16).frame(width: 40, height: 44).contentShape(Rectangle()) }
            .buttonStyle(LfPress())
            .accessibilityLabel(Text(verbatim: tr(label)))
    }
}

/** The car's own limit: daily (the percentage is set in the car) or a full charge for a trip. */
private struct CarLimitCard: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    @Environment(\.confirm) private var confirm

    var body: some View {
        let ui = model.ui
        let st = ui.status
        let _ = model.dataVersion
        let carLimit = model.supports(RemoteControl.limit)
        let current = st?.chargeType == "Partial" ? "daily" : (st?.chargeType == "Full" ? "trip" : "")
        let about = st?.chargeType == "Partial" ? "The car stops at the daily limit set in the car's own settings."
            : (st?.chargeType == "Full" ? "The car charges to 100 %. Switch back to Daily limit after the trip." : "The car hasn't reported which limit is active.")
        LfCard {
            T("Charge limit").font(LfType.label).foregroundColor(c.text)
            T("Car's limit").font(LfType.small).foregroundColor(c.muted)
            // Hidden for cars that don't take it from an app.
            if carLimit {
                Segmented(options: [("daily", "Daily limit"), ("trip", "Full (trip)")], selected: current, fill: true) { v in
                    if v != current && ui.commandInProgress == nil && st != nil {
                        confirm(v == "daily" ? "Use the car's daily charge limit" : "Charge to 100 % for a trip") { model.setCarChargeLimit(v == "daily") }
                    }
                }
            } else {
                T("Your car doesn't let apps change this. Switch between the daily limit and 100 % in the car.").font(LfType.small).foregroundColor(c.text)
            }
            T(about + " The % for the daily limit can only be changed in the car.").font(LfType.tiny).foregroundColor(c.muted)
        }
        ChargeTimesCard()
    }
}

/// "Only charge between set times", one or two (e.g. cheap hours at midday and at night). The car starts by itself
/// when one opens; when one ends a notification with a Stop charging button comes (an iPhone app can't stop it in
/// the background), and LionFlow stops it by itself whenever it reads the car outside the charging times.
private struct ChargeTimesCard: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    @ObservedObject private var stop = ChargeStop.shared
    @EnvironmentObject private var platform: Platform
    @State private var editing: String?   // "from" | "to" | "from2" | "to2"

    private func value(_ key: String, _ s: AppSettings) -> Int {
        switch key {
        case "from": return s.chargeWindowFrom
        case "to": return s.chargeWindowTo
        case "from2": return s.chargeWindow2From
        default: return s.chargeWindow2To
        }
    }

    private func set(_ key: String, _ m: Int) {
        let s = model.prefs
        if key.hasSuffix("2") {
            model.setChargeWindow2(true, key == "from2" ? m : s.chargeWindow2From, key == "to2" ? m : s.chargeWindow2To)
        } else {
            // Picking a time also turns the option on.
            model.setChargeWindow(true, key == "from" ? m : s.chargeWindowFrom, key == "to" ? m : s.chargeWindowTo)
        }
        if !s.chargeWindowOn { CarNotifier.ask { Task { @MainActor in stop.checkPermission() } } }
    }

    private func hm(_ m: Int) -> String { TimeFmt.hm(m / 60, m % 60) }

    private func pair(_ fromKey: String, _ toKey: String, _ s: AppSettings) -> some View {
        HStack(spacing: 10) {
            ForEach([fromKey, toKey], id: \.self) { key in
                VStack(alignment: .leading, spacing: 2) {
                    T(key.hasPrefix("from") ? "From" : "To").font(LfType.tiny).foregroundColor(c.muted)
                    Plain(hm(value(key, s))).font(.system(size: 26, weight: .semibold)).foregroundColor(s.chargeWindowOn ? c.text : c.muted)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 14).padding(.vertical, 10)
                .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(c.raised))
                .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).strokeBorder(s.chargeWindowOn ? c.line2 : c.line, lineWidth: 1))
                .tap { editing = key }
            }
        }
    }

    /// Every day, Monday to Friday or the weekend.
    private func daysChoice(_ second: Bool, _ days: Int) -> some View {
        Segmented(options: [("0", "Every day"), ("1", "Weekdays"), ("2", "Weekends")], selected: String(days), fill: true) { id in
            model.setChargeWindowDays(second, Int(id) ?? 0)
        }
    }

    var body: some View {
        let s = model.prefs
        let two = s.chargeWindowOn && s.chargeWindow2On
        LfCard {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 2) {
                    T("Only charge between set times").font(LfType.label).foregroundColor(s.chargeWindowOn ? c.text : c.muted)
                    T("For example when power is cheapest").font(LfType.tiny).foregroundColor(c.muted)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                LfToggle(on: s.chargeWindowOn, label: "Only charge between set times") { on in
                    model.setChargeWindow(on, s.chargeWindowFrom, s.chargeWindowTo)
                    if on { CarNotifier.ask { Task { @MainActor in stop.checkPermission() } } }
                }
            }
            pair("from", "to", s)
            if s.chargeWindowOn { daysChoice(false, s.chargeWindowDays) }
            if two {
                HStack {
                    T("And between").font(LfType.tiny).foregroundColor(c.muted).frame(maxWidth: .infinity, alignment: .leading)
                    T("Remove").font(LfType.label).foregroundColor(c.accentInk).padding(.vertical, 6)
                        .tap { model.setChargeWindow2(false, s.chargeWindow2From, s.chargeWindow2To) }
                }
                pair("from2", "to2", s)
                daysChoice(true, s.chargeWindow2Days)
            } else if s.chargeWindowOn {
                T("Add a second charging time").font(LfType.label).foregroundColor(c.accentInk).padding(.vertical, 6)
                    .tap { model.setChargeWindow2(true, s.chargeWindow2From, s.chargeWindow2To) }
            }
            if s.chargeWindowOn {
                T("The car waits for your charging times and starts by itself. When one ends, a notification with a Stop charging button comes; LionFlow also stops charging by itself whenever it reads the car outside them, and starts it if you plug in during one.")
                    .font(LfType.tiny).foregroundColor(c.muted)
                if stop.permission == .denied {
                    SecondaryButton("Allow notifications") { platform.openAppSettings() }.padding(.top, 6)
                } else if stop.permission == .notDetermined {
                    SecondaryButton("Allow notifications") { CarNotifier.ask { Task { @MainActor in stop.checkPermission() } } }.padding(.top, 6)
                }
            }
        }
        .onAppear { stop.checkPermission() }
        .sheet(item: Binding(get: { editing.map { EditKey(id: $0) } }, set: { editing = $0?.id })) { k in
            let m = value(k.id, s)
            ScheduledStartSheet(title: k.id.hasPrefix("from") ? "Start charging at" : "Stop charging at",
                                hour: m / 60, minute: m % 60, canTurnOff: false,
                                onSet: { h, mm in editing = nil; set(k.id, h * 60 + mm) },
                                onTurnOff: {}, onCancel: { editing = nil })
        }
    }

    private struct EditKey: Identifiable { let id: String }
}

// MARK: Charging log

/** A charging session picked from the log (for its sheet). */
private struct PickedSession: Identifiable {
    let session: ChargeSession
    var id: Int64 { session.id }
}

/** Charging log, home/away totals and cost estimates, at the bottom of the Charging tab. */
private struct ChargeLogSection: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    @State private var showAll = false
    @State private var editPlaces = false
    @State private var detail: PickedSession?

    var body: some View {
        let sessions = ChargeLog.sessions
        let active = ChargeLog.active
        let cfg = ChargeLog.places
        SectionTitle("Charging log")
        totals(sessions, cfg)
        CostCard(sessions: sessions, cfg: cfg)
        if let a = active {
            LfCard {
                HStack(spacing: 8) {
                    LfIcon(LfIcons.bolt, c.accentInk, 18)
                    T("Charging now · since \(TimeFmt.format(a.start, "HH:mm"))").font(.system(size: 15, weight: .semibold)).foregroundColor(c.text)
                }
                T("\(pct(a.startPct)) % → \(pct(a.endPct)) % · \(kwhText(a.kwh)) so far · \(ChargeLog.match(a, cfg).label)").font(LfType.small).foregroundColor(c.text2)
            }
        }
        if sessions.isEmpty {
            if active == nil {
                T("No charging sessions yet. LionFlow logs a session each time it sees the car charging (it checks every ~10 minutes while charging).")
                    .font(LfType.small).foregroundColor(c.muted)
            }
        } else {
            LfCard {
                ForEach(Array((showAll ? sessions : Array(sessions.prefix(12))).enumerated()), id: \.element.id) { i, sess in
                    if i > 0 { LfDivider() }
                    SessionRow(sess: sess, cfg: cfg).tap { detail = PickedSession(session: sess) }
                }
                if sessions.count > 12 {
                    LfDivider()
                    T(showAll ? "Show fewer" : "Show all \(sessions.count)").font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.vertical, 8)
                        .tap { showAll.toggle() }
                }
            }
        }
        SecondaryButton("Places & prices") { editPlaces = true }
            .sheet(isPresented: $editPlaces) {
                PlacesSheet { editPlaces = false }.environmentObject(model).environment(\.lf, c)
            }
        T("Built from the car's own reports, so start and end can be up to ~10 minutes off. Energy is what went into the battery; the meter at the charger reads a few percent more (charging losses).")
            .font(LfType.tiny).foregroundColor(c.muted)
            .sheet(item: $detail) { picked in
                SessionSheet(sess: picked.session) { detail = nil }.environmentObject(model).environment(\.lf, c)
            }
    }

    /** Totals for the last 30 days. */
    private func totals(_ sessions: [ChargeSession], _ cfg: PlacesConfig) -> some View {
        let since = nowMillis() - 30 * 86_400_000
        let recent = sessions.filter { $0.start >= since }
        let matches = recent.map { ($0, ChargeLog.match($0, cfg)) }
        let total = recent.reduce(0.0) { $0 + $1.kwh }
        let home = matches.filter { $0.1.kind == "home" }.reduce(0.0) { $0 + $1.0.kwh }
        let priced = matches.filter { $0.1.price != nil }
        let cost = priced.reduce(0.0) { $0 + $1.0.kwh * ($1.1.price ?? 0) }
        var line = "Add prices under Places & prices to see costs"
        if !priced.isEmpty {
            if priced.count < matches.count {
                line = "≈ \(money(cost, cfg.currency)) for \(priced.count) of \(matches.count) sessions (others have no price)"
            } else {
                line = "≈ \(money(cost, cfg.currency)) estimated cost" + (total > 0 ? " · \(money(cost / total, cfg.currency))/kWh average" : "")
            }
        }
        return LfCard {
            T("Last 30 days").font(LfType.small).foregroundColor(c.muted)
            HStack(alignment: .bottom) {
                Plain(kwhText(total)).font(.system(size: 28, weight: .semibold)).foregroundColor(c.text)
                Spacer()
                T("\(recent.count) sessions").font(LfType.small).foregroundColor(c.muted)
            }
            ProgressBar(fraction: total > 0 ? home / total : 0, color: c.meter)
            HStack {
                T("Home \(kwhText(home))").font(LfType.small).foregroundColor(c.text)
                Spacer()
                T("Away \(kwhText(total - home))").font(LfType.small).foregroundColor(c.text2)
            }
            LfDivider()
            T(line).font(LfType.small).foregroundColor(c.text2)
            if cfg.home?.lat == nil {
                T("Set your home under Places & prices to split home and away.").font(LfType.tiny).foregroundColor(c.muted)
            }
        }
    }
}

private struct SessionRow: View {
    @Environment(\.lf) private var c
    let sess: ChargeSession
    let cfg: PlacesConfig

    var body: some View {
        let m = ChargeLog.match(sess, cfg)
        var bits: [String] = []
        if let a = sess.avgKw { bits.append("avg \(f1(a)) kW") }
        if let p = sess.peakKw { bits.append("peak \(f1(p)) kW") }
        bits.append(sess.mode == "Quick" ? "DC" : "AC")
        if let p = m.price { bits.append(p == 0 ? "free" : "≈ \(money(sess.kwh * p, cfg.currency))") } else { bits.append("no price") }
        return VStack(alignment: .leading, spacing: 2) {
            HStack {
                Plain(TimeFmt.format(sess.start, "EEE d MMM, HH:mm")).font(.system(size: 15, weight: .semibold)).foregroundColor(c.text)
                Spacer()
                T(String(m.label.prefix(28))).font(.system(size: 13, weight: .semibold)).foregroundColor(m.kind == "home" ? c.accentInk : c.text2).lineLimit(1)
            }
            Plain("\(pct(sess.startPct)) % → \(pct(sess.endPct)) % · \(kwhText(sess.kwh)) · \(durText(sess.hours))").font(LfType.small).foregroundColor(c.text2)
            T(bits.joined(separator: " · ")).font(LfType.tiny).foregroundColor(c.muted)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.vertical, 8)
    }
}

private struct StatTile: View {
    @Environment(\.lf) private var c
    let label: String
    let value: String
    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            T(label).font(LfType.tiny).foregroundColor(c.muted)
            T(value).font(.system(size: 20, weight: .semibold)).foregroundColor(c.text)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, 14)
        .padding(.vertical, 12)
        .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(c.card))
        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(c.line, lineWidth: 1))
    }
}

private struct SheetHeader: View {
    @Environment(\.lf) private var c
    let title: String
    let subtitle: String
    var icon: String? = nil
    var iconTint: Color? = nil
    var iconBg: Color? = nil
    var translateTitle = true
    let onClose: () -> Void

    var body: some View {
        HStack(spacing: 14) {
            if let icon = icon {
                LfIcon(icon, iconTint ?? c.text2, 22).frame(width: 48, height: 48)
                    .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(iconBg ?? c.raised))
            }
            VStack(alignment: .leading, spacing: 0) {
                (translateTitle ? T(title) : Plain(title)).font(.system(size: 24, weight: .semibold)).foregroundColor(c.text).lineLimit(1)
                T(subtitle).font(LfType.small).foregroundColor(c.muted)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            Button(action: onClose) {
                LfIcon(LfIcons.close, c.text2, 18).frame(width: 36, height: 36).background(Circle().fill(c.raised)).contentShape(Circle())
            }
            .buttonStyle(LfPress())
            .accessibilityLabel(Text(verbatim: tr("Close")))
        }
    }
}

/// The charging curve, from the car's reports during the session: the charging power by battery level, or the battery
/// level over time. Only for sessions logged since the curve is kept, with at least two reports.
private struct SessionCurve: View {
    @Environment(\.lf) private var c
    let sess: ChargeSession
    @State private var byLevel = false

    var body: some View {
        let pts = sess.points.sorted { $0.t < $1.t }
        let power = pts.filter { $0.kw != nil }
        let usePower = !byLevel && power.count >= 2
        // x: battery level (power view) or minutes since the start (level view); y: kW or %.
        let xy: [(Double, Double)] = usePower ? power.map { ($0.pct, $0.kw ?? 0) } : pts.map { (Double($0.t - sess.start) / 60_000.0, $0.pct) }
        if pts.count >= 2, let first = xy.first {
            let xMin = xy.map { $0.0 }.min() ?? first.0
            let xTop = xy.map { $0.0 }.max() ?? first.0
            let xMax = xTop - xMin < 1e-6 ? xMin + 1 : xTop
            let yLow = xy.map { $0.1 }.min() ?? first.1
            let yHigh = xy.map { $0.1 }.max() ?? first.1
            let yMin = usePower ? 0 : max(yLow - 2, 0)
            let yTop = usePower ? max(yHigh * 1.1, 1) : min(yHigh + 2, 100)
            let yMax = yTop - yMin < 1e-6 ? yMin + 1 : yTop
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    T("Charging curve").font(LfType.label).foregroundColor(c.text)
                    Spacer()
                    if power.count >= 2 {
                        HStack(spacing: 6) {
                            ForEach([false, true], id: \.self) { level in
                                let on = byLevel == level
                                T(level ? "Battery" : "Charging power").font(.system(size: 12, weight: .semibold))
                                    .foregroundColor(on ? c.blueInk : c.muted)
                                    .padding(.horizontal, 10).padding(.vertical, 5)
                                    .background(Capsule().fill(on ? c.raisedBlue : c.raised))
                                    .tap { byLevel = level }
                            }
                        }
                    }
                }
                Plain(usePower ? "\(f1(yMax)) kW" : "\(pct(yMax)) %").font(LfType.tiny).foregroundColor(c.muted)
                GeometryReader { geo in
                    let w = geo.size.width, h = geo.size.height
                    let px = { (x: Double) -> CGFloat in CGFloat((x - xMin) / (xMax - xMin)) * w }
                    let py = { (y: Double) -> CGFloat in h - CGFloat((y - yMin) / (yMax - yMin)) * h }
                    ZStack {
                        Path { p in
                            for i in 0...3 {
                                let y = h * CGFloat(i) / 3
                                p.move(to: CGPoint(x: 0, y: y))
                                p.addLine(to: CGPoint(x: w, y: y))
                            }
                        }
                        .stroke(c.line, lineWidth: 1)
                        Path { p in
                            for (i, v) in xy.enumerated() {
                                let pt = CGPoint(x: px(v.0), y: py(v.1))
                                if i == 0 { p.move(to: pt) } else { p.addLine(to: pt) }
                            }
                        }
                        .stroke(c.accentInk, style: StrokeStyle(lineWidth: 2.5, lineCap: .round, lineJoin: .round))
                        Path { p in
                            for v in xy { p.addEllipse(in: CGRect(x: px(v.0) - 3, y: py(v.1) - 3, width: 6, height: 6)) }
                        }
                        .fill(c.accentInk)
                    }
                }
                .frame(height: 140)
                HStack {
                    Plain(usePower ? "\(pct(xMin)) %" : "0 min").font(LfType.tiny).foregroundColor(c.muted)
                    Spacer()
                    Plain(usePower ? "\(pct(xTop)) %" : durText(xTop / 60)).font(LfType.tiny).foregroundColor(c.muted)
                }
                T("From the car's reports during the charge").font(LfType.tiny).foregroundColor(c.muted)
            }
            .padding(18)
            .background(RoundedRectangle(cornerRadius: 22, style: .continuous).fill(c.card))
            .overlay(RoundedRectangle(cornerRadius: 22, style: .continuous).strokeBorder(c.line, lineWidth: 1))
        }
    }
}

/** One charging session in full. */
private struct SessionSheet: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    let shown: ChargeSession
    let onClose: () -> Void
    @State private var confirmDelete = false
    @State private var pickPlace = false
    @State private var editPrice = false

    init(sess: ChargeSession, onClose: @escaping () -> Void) {
        shown = sess
        self.onClose = onClose
    }

    var body: some View {
        // The session as it is now: changing its place or price shows at once.
        let _ = model.dataVersion
        let sess = ChargeLog.sessions.first { $0.id == shown.id } ?? shown
        let cfg = ChargeLog.places
        let m = ChargeLog.match(sess, cfg)
        let home = m.kind == "home"
        let when = "\(TimeFmt.format(sess.start, "EEE d MMM yyyy")) · \(TimeFmt.format(sess.start, "HH:mm"))–\(TimeFmt.format(sess.end, "HH:mm"))"
        let cost = m.price.map { $0 == 0 ? "Free" : "≈ " + money(sess.kwh * $0, cfg.currency) } ?? "—"
        let whereTitle = m.kind == "home" ? "Home" : (m.kind == "known" ? "\(m.label) (your charger)" : (sess.source ?? "Public / other"))
        let whereText = sess.address ?? (sess.lat == nil ? "The car didn't report a position" : "Looking up address…")
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                SheetHeader(title: m.label, subtitle: when, icon: home ? LfIcons.home : LfIcons.bolt, iconTint: home ? c.accentInk : c.blueInk,
                            iconBg: home ? c.okBg : c.raisedBlue, onClose: onClose)
                VStack(alignment: .leading, spacing: 12) {
                    HStack(alignment: .bottom) {
                        VStack(alignment: .leading, spacing: 0) {
                            T("Energy").font(LfType.tiny).foregroundColor(c.muted)
                            Plain(kwhText(sess.kwh)).font(.system(size: 34, weight: .semibold)).foregroundColor(c.text)
                        }
                        Spacer()
                        VStack(alignment: .trailing, spacing: 0) {
                            T("Cost").font(LfType.tiny).foregroundColor(c.muted)
                            T(cost).font(.system(size: 26, weight: .semibold)).foregroundColor(c.accentInk)
                        }
                    }
                    // The battery from the level it started at to the level it reached.
                    GeometryReader { geo in
                        let a = CGFloat(min(max(sess.startPct / 100, 0), 1))
                        let b = CGFloat(min(max(sess.endPct / 100, 0), 1))
                        ZStack(alignment: .leading) {
                            Capsule().fill(c.bar)
                            Capsule().fill(c.meter).frame(width: geo.size.width * b)
                            Capsule().fill(c.line2).frame(width: geo.size.width * a)
                        }
                    }
                    .frame(height: 10)
                    HStack {
                        Plain("\(pct(sess.startPct)) %").font(LfType.small).foregroundColor(c.muted)
                        Spacer()
                        Plain("+\(pct(sess.endPct - sess.startPct)) %").font(.system(size: 13, weight: .semibold)).foregroundColor(c.text)
                        Spacer()
                        Plain("\(pct(sess.endPct)) %").font(LfType.small).foregroundColor(c.text)
                    }
                    if let p = m.price, p > 0 { Plain(Fmt.fixed(p, 2) + " \(cfg.currency)/kWh").font(LfType.tiny).foregroundColor(c.muted) }
                }
                .padding(18)
                .background(RoundedRectangle(cornerRadius: 22, style: .continuous).fill(c.card))
                .overlay(RoundedRectangle(cornerRadius: 22, style: .continuous).strokeBorder(c.line, lineWidth: 1))
                HStack(spacing: 10) {
                    StatTile(label: "Duration", value: durText(sess.hours))
                    StatTile(label: "Type", value: sess.mode == "Quick" ? "Fast (DC)" : "AC")
                }
                HStack(spacing: 10) {
                    StatTile(label: "Average", value: sess.avgKw.map { "\(f1($0)) kW" } ?? "—")
                    StatTile(label: "Peak", value: sess.peakKw.map { "\(f1($0)) kW" } ?? "—")
                }
                SessionCurve(sess: sess)
                // Where: tap to set it by hand (GPS can drift a little, or the car didn't say where it was).
                HStack(spacing: 12) {
                    LfIcon(LfIcons.pin, c.muted, 20)
                    VStack(alignment: .leading, spacing: 0) {
                        T(whereTitle).font(LfType.label).foregroundColor(c.text)
                        T(whereText).font(LfType.small).foregroundColor(c.muted)
                        if sess.placeId != nil { T("Set by hand").font(LfType.tiny).foregroundColor(c.muted) }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    T("Change").font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk)
                }
                .padding(16)
                .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(c.card))
                .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(c.line, lineWidth: 1))
                .tap { pickPlace = true }
                // Price: set by hand, per kWh or as the total.
                HStack(spacing: 12) {
                    LfIcon(LfIcons.bolt, c.muted, 20)
                    VStack(alignment: .leading, spacing: 0) {
                        T("Price").font(LfType.label).foregroundColor(c.text)
                        Plain((m.price.map { $0 == 0 ? tr("Free") : Fmt.fixed($0, 2) + " \(cfg.currency)/kWh" } ?? tr("No price"))
                              + (sess.price != nil ? " · " + tr("Set by hand") : ""))
                            .font(LfType.small).foregroundColor(c.muted)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    T("Change").font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk)
                }
                .padding(16)
                .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(c.card))
                .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(c.line, lineWidth: 1))
                .tap { editPrice = true }
                HStack {
                    T(confirmDelete ? "Tap again to delete" : "Delete session").font(LfType.label).foregroundColor(c.danger).padding(.vertical, 12).tap {
                        if confirmDelete {
                            ChargeLog.delete(sess.id)
                            onClose()
                        } else {
                            confirmDelete = true
                        }
                    }
                    Spacer()
                    PrimaryButton("Done", fill: false, action: onClose)
                }
            }
            .padding(.horizontal, 20)
            .padding(.top, 20)
            .padding(.bottom, 24)
        }
        .background(c.bg.ignoresSafeArea())
        .sheet(isPresented: $pickPlace) {
            PickerSheet(title: "Where was this?", options: placeOptions(cfg), selected: sess.placeId ?? "auto", translate: false) { id in
                ChargeLog.edit(sess.id, placeId: id == "auto" ? nil : id, price: sess.price)
                pickPlace = false
            }
            .environment(\.lf, c)
        }
        .sheet(isPresented: $editPrice) {
            SessionPriceSheet(sess: sess, currency: cfg.currency) { editPrice = false }.environment(\.lf, c)
        }
    }

    /// Automatic (from the position), Home, each known charger, or somewhere else.
    private func placeOptions(_ cfg: PlacesConfig) -> [(String, String)] {
        var out: [(String, String)] = [("auto", tr("Automatic (from the car's position)"))]
        if cfg.home != nil { out.append(("home", tr("Home"))) }
        for k in cfg.known { out.append((k.id, k.name.allSatisfy({ $0.isWhitespace }) ? tr("Known charger") : k.name)) }
        out.append(("public", tr("Public / other")))
        return out
    }
}

/** The price of one charging session, per kWh or as the total, set by hand. */
private struct SessionPriceSheet: View {
    @Environment(\.lf) private var c
    let sess: ChargeSession
    let currency: String
    let onClose: () -> Void
    @State private var perKwh = ""
    @State private var total = ""
    @State private var loaded = false
    /** The field typed in last ("perKwh" or "total"): it decides what is saved. */
    @State private var last = "perKwh"

    private func num(_ t: String) -> Double? {
        guard let v = Double(t.replacingOccurrences(of: ",", with: ".")), v >= 0 else { return nil }
        return v
    }

    /// The price per kWh to save: the total over the kWh when the total was typed last, else the price typed.
    private var price: Double? {
        if last == "total", let t = num(total), sess.kwh > 0 { return t / sess.kwh }
        return num(perKwh) ?? (sess.kwh > 0 ? num(total).map { $0 / sess.kwh } : nil)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 10) {
                T("Price of this session").font(LfType.stat).foregroundColor(c.text).padding(.bottom, 4)
                T("Enter the price per kWh, or what the whole session cost. \(kwhText(sess.kwh)) went into the battery.")
                    .font(LfType.small).foregroundColor(c.muted)
                LfField(label: "Price per kWh (\(currency))", text: $perKwh, keyboard: .decimalPad)
                    .onChange(of: perKwh) { _ in if loaded { last = "perKwh" } }
                LfField(label: "Total cost (\(currency))", text: $total, keyboard: .decimalPad)
                    .onChange(of: total) { _ in if loaded { last = "total" } }
                if let p = price {
                    Plain("= " + Fmt.fixed(p, 2) + " \(currency)/kWh · " + money(p * sess.kwh, currency))
                        .font(LfType.tiny).foregroundColor(c.muted)
                }
                if sess.price != nil {
                    T("Use the place's price").font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk).padding(.vertical, 6).tap {
                        ChargeLog.edit(sess.id, placeId: sess.placeId, price: nil)
                        onClose()
                    }
                }
                HStack {
                    Spacer()
                    T("Cancel").font(LfType.label).foregroundColor(c.muted).padding(12).tap(onClose)
                    T("Save").font(LfType.label).foregroundColor(c.accentInk).padding(12).tap {
                        // The total is kept exactly: as a price per kWh that gives that total.
                        if let p = price { ChargeLog.edit(sess.id, placeId: sess.placeId, price: p) }
                        onClose()
                    }
                }
            }
            .padding(24)
        }
        .background(c.card.ignoresSafeArea())
        .onAppear {
            if loaded { return }
            if let p = sess.price {
                perKwh = Fmt.fixed(p, 2)
                total = Fmt.fixed(p * sess.kwh, 2)
                last = "total"
            }
            DispatchQueue.main.async { loaded = true }
        }
    }
}

/** Registered charging costs per period (sessions with a known price). Weeks start on Monday. */
private struct CostCard: View {
    @Environment(\.lf) private var c
    let sessions: [ChargeSession]
    let cfg: PlacesConfig

    private struct Period: Identifiable {
        let label: String
        let from: Int64
        let to: Int64
        var id: String { label }
    }

    private func periods() -> [Period] {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone.current
        cal.firstWeekday = 2
        let now = Date()
        func ms(_ d: Date?) -> Int64 { Int64(((d ?? now).timeIntervalSince1970 * 1000).rounded()) }
        func start(_ unit: Calendar.Component, _ back: Int) -> Int64 {
            let begin = cal.dateInterval(of: unit, for: now)?.start ?? cal.startOfDay(for: now)
            return ms(cal.date(byAdding: unit, value: -back, to: begin))
        }
        let far = Int64.max
        var out = [
            Period(label: "This week", from: start(.weekOfYear, 0), to: far), Period(label: "Last week", from: start(.weekOfYear, 1), to: start(.weekOfYear, 0)),
            Period(label: "This month", from: start(.month, 0), to: far), Period(label: "Last month", from: start(.month, 1), to: start(.month, 0)),
            Period(label: "This year", from: start(.year, 0), to: far),
        ]
        let lastYear = start(.year, 1)
        let thisYear = start(.year, 0)
        if sessions.contains(where: { $0.start >= lastYear && $0.start < thisYear }) { out.append(Period(label: "Last year", from: lastYear, to: thisYear)) }
        return out
    }

    var body: some View {
        if !sessions.isEmpty {
            LfCard {
                T("Charging costs").font(LfType.label).foregroundColor(c.text)
                ForEach(Array(periods().enumerated()), id: \.element.id) { i, p in
                    if i > 0 { LfDivider() }
                    row(p)
                }
            }
        }
    }

    private func row(_ p: Period) -> some View {
        let inside = sessions.filter { $0.start >= p.from && $0.start < p.to }
        let energy = inside.reduce(0.0) { $0 + $1.kwh }
        let prices = inside.map { ($0, ChargeLog.match($0, cfg).price) }
        let cost = prices.reduce(0.0) { $0 + $1.0.kwh * ($1.1 ?? 0) }
        let unpriced = prices.filter { $0.1 == nil }.count
        return HStack {
            VStack(alignment: .leading, spacing: 0) {
                T(p.label).font(LfType.body).foregroundColor(c.text)
                T(kwhText(energy) + (unpriced > 0 ? " · \(unpriced) without price" : "")).font(LfType.tiny).foregroundColor(c.muted)
            }
            Spacer()
            Plain(inside.isEmpty ? "—" : money(cost, cfg.currency)).font(.system(size: 18, weight: .semibold)).foregroundColor(c.text)
        }
        .padding(.vertical, 6)
    }
}

// MARK: Places and prices

private struct PickedPlace: Identifiable {
    let place: ChargePlace
    var id: String { place.id }
}

private struct SheetLabel: View {
    @Environment(\.lf) private var c
    let text: String
    var body: some View {
        Text(verbatim: tr(text).uppercased(with: L10n.locale)).font(.system(size: 12, weight: .semibold)).tracking(1).foregroundColor(c.muted).padding(.top, 6)
    }
}

/** Home, up to five chargers of your own, and what other chargers cost: used for the home/away split and the costs. */
private struct PlacesSheet: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    let onClose: () -> Void
    @State private var editing: PickedPlace?
    @State private var ac = ""
    @State private var dc = ""
    @State private var cur = ""
    @State private var loaded = false

    private func save() {
        var cfg = ChargeLog.places
        cfg.publicAcPrice = price(ac)
        cfg.publicDcPrice = price(dc)
        cfg.currency = cur.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "kr" : cur
        ChargeLog.savePlaces(cfg)
        onClose()
    }

    var body: some View {
        let cfg = ChargeLog.places
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                SheetHeader(title: "Places & prices", subtitle: "Used to split home and away charging, and to estimate what it costs.", onClose: onClose)
                SheetLabel(text: "Your places")
                GroupCard {
                    PlaceRow(icon: LfIcons.home, tint: c.accentInk, bg: c.okBg, title: "Home", place: cfg.home, currency: cfg.currency)
                        .tap { editing = PickedPlace(place: cfg.home ?? ChargePlace(id: "home", name: "Home", address: "", lat: nil, lon: nil, price: 0.0)) }
                    ForEach(cfg.known, id: \.id) { k in
                        LfDivider()
                        PlaceRow(icon: LfIcons.pin, tint: c.blueInk, bg: c.raisedBlue, title: k.name, place: k, currency: cfg.currency, translateTitle: false)
                            .tap { editing = PickedPlace(place: k) }
                    }
                    if cfg.known.count < 5 {
                        LfDivider()
                        HStack(spacing: 14) {
                            LfIcon(LfIcons.plus, c.accentInk, 18).frame(width: 40, height: 40)
                                .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(c.line2, lineWidth: 1.5))
                            VStack(alignment: .leading, spacing: 0) {
                                T("Add a charger").font(LfType.label).foregroundColor(c.accentInk)
                                T("Work, cabin, a friend's place · \(5 - cfg.known.count) left").font(LfType.tiny).foregroundColor(c.muted)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 14)
                        .tap { editing = PickedPlace(place: ChargePlace(id: "k\(nowMillis())", name: "", address: "", lat: nil, lon: nil, price: 0.0)) }
                    }
                }
                SheetLabel(text: "Other chargers")
                T("An estimate for charging anywhere else. Leave empty if you don't know.").font(LfType.tiny).foregroundColor(c.muted)
                HStack(spacing: 10) {
                    PriceBox(label: "Normal (AC)", value: $ac, currency: cur)
                    PriceBox(label: "Fast (DC)", value: $dc, currency: cur)
                }
                SheetLabel(text: "Currency")
                let options = ChargeLog.currencies.contains(ChargeLog.places.currency) ? ChargeLog.currencies : ChargeLog.currencies + [ChargeLog.places.currency]
                ForEach(Array(stride(from: 0, to: options.count, by: 5)), id: \.self) { start in
                    let line = Array(options[start..<min(start + 5, options.count)])
                    HStack(spacing: 8) {
                        ForEach(line, id: \.self) { opt in
                            let on = cur == opt
                            Plain(opt).font(LfType.label).foregroundColor(on ? c.onAccent : c.text)
                                .frame(maxWidth: .infinity).frame(height: 44)
                                .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(on ? c.accent : c.card))
                                .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(on ? c.accent : c.line, lineWidth: 1))
                                .tap { cur = opt }
                        }
                        ForEach(0..<(5 - line.count), id: \.self) { _ in Color.clear.frame(maxWidth: .infinity).frame(height: 44) }
                    }
                }
                PrimaryButton("Save", action: save).padding(.top, 6)
            }
            .padding(.horizontal, 20)
            .padding(.top, 20)
            .padding(.bottom, 24)
        }
        .background(c.bg.ignoresSafeArea())
        .onAppear {
            if loaded { return }
            loaded = true
            ac = cfg.publicAcPrice > 0 ? JSONValue.javaDouble(cfg.publicAcPrice) : ""
            dc = cfg.publicDcPrice > 0 ? JSONValue.javaDouble(cfg.publicDcPrice) : ""
            cur = cfg.currency
        }
        .sheet(item: $editing) { picked in
            PlaceEditor(place: picked.place) { editing = nil }.environmentObject(model).environment(\.lf, c)
        }
    }
}

private struct PlaceRow: View {
    @Environment(\.lf) private var c
    let icon: String
    let tint: Color
    let bg: Color
    let title: String
    let place: ChargePlace?
    let currency: String
    var translateTitle = true

    var body: some View {
        let set = place?.lat != nil
        let name = title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "Charger" : title
        let address = place?.address ?? ""
        HStack(spacing: 14) {
            LfIcon(icon, tint, 20).frame(width: 40, height: 40).background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(bg))
            VStack(alignment: .leading, spacing: 0) {
                (translateTitle || name == "Charger" ? T(name) : Plain(name)).font(LfType.label).foregroundColor(c.text)
                if set {
                    (address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? T("Location set") : Plain(address)).font(LfType.tiny).foregroundColor(c.muted).lineLimit(1)
                } else {
                    T("Not set — tap to add").font(LfType.tiny).foregroundColor(c.accentInk).lineLimit(1)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if set, let p = place {
                T(p.price == 0 ? "Free" : "\(JSONValue.javaDouble(p.price)) \(currency)/kWh").font(.system(size: 12, weight: .semibold)).foregroundColor(c.text)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(RoundedRectangle(cornerRadius: 10, style: .continuous).fill(c.raised))
            }
            LfIcon(LfIcons.chevron, c.muted, 16)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 14)
    }
}

private struct PriceBox: View {
    @Environment(\.lf) private var c
    let label: String
    @Binding var value: String
    let currency: String

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            T(label).font(LfType.tiny).foregroundColor(c.muted)
            HStack(alignment: .lastTextBaseline) {
                TextField("0.00", text: $value)
                    .keyboardType(.decimalPad)
                    .font(.system(size: 24, weight: .semibold))
                    .foregroundColor(c.text)
                    .accentColor(c.accentInk)
                    .onChange(of: value) { v in
                        let clean = onlyPrice(v)
                        if clean != v { value = clean }
                    }
                    .accessibilityLabel(Text(verbatim: tr(label)))
                Plain("\(currency)/kWh").font(LfType.tiny).foregroundColor(c.muted)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 12)
        .background(RoundedRectangle(cornerRadius: 18, style: .continuous).fill(c.card))
        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(c.line, lineWidth: 1))
    }
}

/** One place: its name, where it is (an address, or where the car stands now) and what a kWh costs there. */
private struct PlaceEditor: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    let place: ChargePlace
    let onClose: () -> Void
    @State private var name = ""
    @State private var address = ""
    @State private var cost = ""
    // Cheaper hours (a night rate): their price, and from when to when.
    @State private var offOn = false
    @State private var offCost = ""
    @State private var offFrom = Date()
    @State private var offTo = Date()
    @State private var lat: Double?
    @State private var lon: Double?
    @State private var status: String?
    @State private var busy = false
    @State private var loaded = false
    /** The address the app itself filled in (from the saved place, or for the car's position). */
    @State private var filledIn: String?

    private var isHome: Bool { place.id == "home" }

    private static func clock(_ minutes: Int) -> Date {
        Calendar.current.date(bySettingHour: minutes / 60, minute: minutes % 60, second: 0, of: Date()) ?? Date()
    }

    private static func minutes(_ d: Date) -> Int {
        let p = Calendar.current.dateComponents([.hour, .minute], from: d)
        return (p.hour ?? 0) * 60 + (p.minute ?? 0)
    }

    private func store(_ la: Double?, _ lo: Double?) {
        var cfg = ChargeLog.places
        var np = place
        let typed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        np.name = isHome ? "Home" : (typed.isEmpty ? "Charger" : typed)
        np.address = address.trimmingCharacters(in: .whitespacesAndNewlines)
        np.lat = la
        np.lon = lo
        np.price = price(cost)
        np.offPrice = offOn ? price(offCost) : nil
        np.offFrom = Self.minutes(offFrom)
        np.offTo = Self.minutes(offTo)
        if isHome { cfg.home = np } else { cfg.known = Array((cfg.known.filter { $0.id != place.id } + [np]).prefix(5)) }
        ChargeLog.savePlaces(cfg)
        onClose()
    }

    private func save() {
        if let la = lat, let lo = lon { store(la, lo); return }
        if address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            status = "Enter an address or use the car's location"
            return
        }
        busy = true
        status = "Finding the address…"
        let wanted = address
        Task {
            let found = try? await Geocoder.find(wanted)
            busy = false
            if let f = found { store(f.0, f.1) } else { status = "Couldn't find that address. Try adding the town, or use the car's location." }
        }
    }

    private func useCar(_ carLat: Double, _ carLon: Double) {
        lat = carLat
        lon = carLon
        status = "Using the car's location"
        let lookup = model.services.address
        Task {
            if let a = await lookup(carLat, carLon) {
                filledIn = a
                address = a
                lat = carLat
                lon = carLon
            }
        }
    }

    var body: some View {
        let st = model.ui.status
        ScrollView {
            VStack(alignment: .leading, spacing: 10) {
                (isHome ? T("Home") : (place.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? T("Add charger") : Plain(place.name)))
                    .font(LfType.stat).foregroundColor(c.text).padding(.bottom, 4)
                if !isHome {
                    LfField(label: "Name (e.g. Work, Cabin)", text: $name)
                        .onChange(of: name) { v in if v.count > 30 { name = String(v.prefix(30)) } }
                }
                LfField(label: "Address", text: $address)
                    .onChange(of: address) { v in
                        if v.count > 120 { address = String(v.prefix(120)) }
                        // An address typed by hand has to be looked up again.
                        if v != filledIn {
                            lat = nil
                            lon = nil
                        }
                    }
                if let carLat = st?.lat, let carLon = st?.lon {
                    T("Use the car's current location").font(.system(size: 13, weight: .semibold)).foregroundColor(c.accentInk)
                        .padding(.vertical, 4)
                        .tap { useCar(carLat, carLon) }
                }
                LfField(label: "Price per kWh (empty = free)", text: $cost, keyboard: .decimalPad)
                    .onChange(of: cost) { v in
                        let clean = onlyPrice(v)
                        if clean != v { cost = clean }
                    }
                HStack {
                    T("Cheaper hours (night rate)").font(LfType.body).foregroundColor(c.text)
                    Spacer()
                    LfToggle(on: offOn, label: "Cheaper hours (night rate)") { offOn = $0 }
                }
                if offOn {
                    LfField(label: "Price per kWh in those hours", text: $offCost, keyboard: .decimalPad)
                        .onChange(of: offCost) { v in
                            let clean = onlyPrice(v)
                            if clean != v { offCost = clean }
                        }
                    HStack(spacing: 8) {
                        T("From").font(LfType.small).foregroundColor(c.muted)
                        DatePicker("", selection: $offFrom, displayedComponents: .hourAndMinute)
                            .labelsHidden()
                            .environment(\.locale, Locale(identifier: TimeFmt.use24 ? "en_GB" : "en_US"))
                        T("to").font(LfType.small).foregroundColor(c.muted)
                        DatePicker("", selection: $offTo, displayedComponents: .hourAndMinute)
                            .labelsHidden()
                            .environment(\.locale, Locale(identifier: TimeFmt.use24 ? "en_GB" : "en_US"))
                    }
                    T("A session that runs into these hours is priced by how much of it fell in them.")
                        .font(LfType.tiny).foregroundColor(c.muted)
                }
                T(isHome ? "Sessions within 50 m of this spot count as home." : "Sessions within 75 m of this spot use this charger's price.")
                    .font(LfType.tiny).foregroundColor(c.muted)
                if let status = status { T(status).font(LfType.tiny).foregroundColor(c.text2) }
                HStack {
                    if !isHome && !place.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        T("Remove").font(LfType.label).foregroundColor(c.danger).padding(12).tap {
                            var cfg = ChargeLog.places
                            cfg.known = cfg.known.filter { $0.id != place.id }
                            ChargeLog.savePlaces(cfg)
                            onClose()
                        }
                    }
                    Spacer()
                    T("Cancel").font(LfType.label).foregroundColor(c.muted).padding(12).tap(onClose)
                    T(busy ? "Saving…" : "Save").font(LfType.label).foregroundColor(c.accentInk).padding(12).tap { if !busy { save() } }
                }
            }
            .padding(24)
        }
        .background(c.card.ignoresSafeArea())
        .onAppear {
            if loaded { return }
            loaded = true
            name = place.name
            filledIn = place.address
            address = place.address
            cost = place.price > 0 ? JSONValue.javaDouble(place.price) : ""
            offOn = place.offPrice != nil
            offCost = (place.offPrice ?? 0) > 0 ? JSONValue.javaDouble(place.offPrice ?? 0) : ""
            offFrom = Self.clock(place.offFrom)
            offTo = Self.clock(place.offTo)
            lat = place.lat
            lon = place.lon
        }
    }
}

/// Picks the car's scheduled start time, like the timer button in the car.
struct ScheduledStartSheet: View {
    @Environment(\.lf) private var c
    let title: String
    let canTurnOff: Bool
    let onSet: (Int, Int) -> Void
    let onTurnOff: () -> Void
    let onCancel: () -> Void
    @State private var time: Date

    init(title: String = "Scheduled start", hour: Int, minute: Int, canTurnOff: Bool, onSet: @escaping (Int, Int) -> Void, onTurnOff: @escaping () -> Void, onCancel: @escaping () -> Void) {
        self.title = title
        self.canTurnOff = canTurnOff
        self.onSet = onSet
        self.onTurnOff = onTurnOff
        self.onCancel = onCancel
        _time = State(initialValue: Calendar.current.date(bySettingHour: hour, minute: minute, second: 0, of: Date()) ?? Date())
    }

    var body: some View {
        VStack(spacing: 16) {
            T(title).font(LfType.stat).foregroundColor(c.text)
            DatePicker("", selection: $time, displayedComponents: .hourAndMinute)
                .datePickerStyle(WheelDatePickerStyle())
                .labelsHidden()
                .environment(\.locale, Locale(identifier: TimeFmt.use24 ? "en_GB" : "en_US"))
            HStack {
                if canTurnOff { Button(action: onTurnOff) { T("Turn off").foregroundColor(c.accentInk) } }
                Spacer()
                Button(action: onCancel) { T("Cancel").foregroundColor(c.muted) }
                Button(action: {
                    let p = Calendar.current.dateComponents([.hour, .minute], from: time)
                    onSet(p.hour ?? 0, p.minute ?? 0)
                }) { T("Set").font(LfType.label).foregroundColor(c.accentInk) }
                .padding(.leading, 16)
            }
        }
        .padding(24)
        .background(c.bg.ignoresSafeArea())
    }
}
