import SwiftUI

// The garage door on the iPhone: setting it up (Settings → Integrations), the card on Home and the question before
// anything moves. The same as in the Android app.

/** Redraws the screens when the garage door changes (it can change on any thread). */
final class GarageObserver: ObservableObject {
    static let shared = GarageObserver()
    private init() {
        GarageDoor.shared.onChange = { [weak self] in
            DispatchQueue.main.async { self?.objectWillChange.send() }
        }
    }
}

/** The garage door's symbol (iOS 16 and newer have one; before that, a house). */
var garageIcon: String {
    if #available(iOS 16.0, *) { return "door.garage.closed" }
    return "house.fill"
}

/** The line in Settings: what is set up, and the way into setting it up. */
func garageSummary() -> String {
    guard let c = GarageDoor.shared.config else { return tr("Not set up · ismartgate, Home Assistant and more") }
    let name = c.kind != "links" && !c.doorName.isEmpty ? " · " + c.doorName : ""
    return tr(GarageDoor.kindName(c.kind)) + name
}

/// Setting up the garage door: choose the opener, sign in, check it answers, choose the door, and whether there is a
/// card on Home and a menu on the watch.
struct GarageSetupSheet: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var platform: Platform
    @Environment(\.lf) private var c
    @ObservedObject private var observer = GarageObserver.shared
    let onClose: () -> Void

    @State private var kind = "ismartgate"
    @State private var host = ""
    @State private var user = ""
    @State private var secret = ""
    @State private var openUrl = ""
    @State private var closeUrl = ""
    @State private var doors: [Door]? = nil
    @State private var door: String? = nil
    @State private var connecting = false
    @State private var error: String? = nil
    @State private var homeCard = false
    @State private var watchMenu = true
    @State private var confirmRemove = false
    @State private var loaded = false

    private var saved: GarageDoor.Config? { GarageDoor.shared.config }

    private var filled: Bool {
        switch kind {
        case "ismartgate", "gogogate2": return !host.trimmingCharacters(in: .whitespaces).isEmpty && !user.trimmingCharacters(in: .whitespaces).isEmpty && !secret.isEmpty
        case "homeassistant": return !host.trimmingCharacters(in: .whitespaces).isEmpty && !secret.trimmingCharacters(in: .whitespaces).isEmpty
        default: return !openUrl.trimmingCharacters(in: .whitespaces).isEmpty && !closeUrl.trimmingCharacters(in: .whitespaces).isEmpty
        }
    }

    private func config() -> GarageDoor.Config {
        GarageDoor.Config(kind: kind, host: host, user: user, door: door ?? "1", doorName: doors?.first { $0.id == door }?.name ?? "")
    }

    private func secrets() -> GarageDoor.Secrets { GarageDoor.Secrets(secret: secret, openUrl: openUrl, closeUrl: closeUrl) }

    /** Anything changed in the login means connecting again. */
    private func edited() {
        doors = nil
        door = nil
        error = nil
    }

    private func load() {
        if loaded { return }
        loaded = true
        let s = model.prefs
        let keep = GarageDoor.shared.savedSecrets()
        if let c = saved {
            kind = c.kind
            host = c.host
            user = c.user
            doors = [Door(id: c.door, name: c.doorName, state: .unknown)]
            door = c.door
            homeCard = !HomeLayout.hidden(s.homeHidden).contains("garage")
        }
        secret = keep.secret
        openUrl = keep.openUrl
        closeUrl = keep.closeUrl
        watchMenu = !HomeLayout.hidden(s.watchHidden).contains("garage")
    }

    private var note: String {
        switch kind {
        case "ismartgate": return "Use the same username and password as in the ismartgate app. The UDI is in the ismartgate app under Settings → Device; with it the door works from anywhere. The IP address only works on your home Wi-Fi."
        case "gogogate2": return "Use the same username and password as in the Gogogate app. Works on the same Wi-Fi as the opener."
        case "homeassistant": return "Make a token in Home Assistant: your profile → Security → Long-lived access tokens. Use the address you reach Home Assistant at from outside to open the door away from home."
        default: return "LionFlow calls the first link to open and the second to close. Works with IFTTT, Homey, Shelly and most other services that have web links."
        }
    }

    private func connect() {
        if connecting || !filled { return }
        connecting = true
        error = nil
        let svc = GarageDoor.serviceFor(config(), secrets())
        Task { @MainActor in
            do {
                let found = try await svc.doors()
                if found.isEmpty { error = tr("No doors are set up on the opener") } else {
                    doors = found
                    door = found.first?.id
                }
            } catch let e as DoorError {
                error = tr(e.message)
            } catch {
                self.error = Http.describe(error)
            }
            connecting = false
        }
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                T("Garage door").font(LfType.stat).foregroundColor(c.text)
                T("Open and close your garage door from LionFlow and the watch. Choose your opener:").font(LfType.small).foregroundColor(c.muted)
                ForEach(0..<2, id: \.self) { row in
                    HStack(spacing: 8) {
                        ForEach(GarageDoor.kinds[(row * 2)..<(row * 2 + 2)], id: \.0) { option in
                            let on = option.0 == kind
                            T(option.1).font(.system(size: 14, weight: .semibold)).foregroundColor(on ? c.onAccent : c.text)
                                .frame(maxWidth: .infinity, minHeight: 44)
                                .background(RoundedRectangle(cornerRadius: 12, style: .continuous).fill(on ? c.accent : c.raised))
                                .tap { if !on { kind = option.0; edited() } }
                                .accessibilityAddTraits(on ? [.isSelected] : [])
                        }
                    }
                }
                T(note).font(LfType.tiny).foregroundColor(c.muted)
                switch kind {
                case "ismartgate", "gogogate2":
                    LfField(label: kind == "ismartgate" ? "UDI or IP address" : "IP address", text: Binding(get: { host }, set: { host = $0; edited() }), keyboard: .URL)
                    LfField(label: "Username", text: Binding(get: { user }, set: { user = $0; edited() }))
                    LfField(label: "Password", text: Binding(get: { secret }, set: { secret = $0; edited() }), secure: true)
                case "homeassistant":
                    LfField(label: "Home Assistant address", text: Binding(get: { host }, set: { host = $0; edited() }), keyboard: .URL)
                    LfField(label: "Access token", text: Binding(get: { secret }, set: { secret = $0.trimmingCharacters(in: .whitespacesAndNewlines); edited() }), secure: true)
                default:
                    LfField(label: "Link to open", text: Binding(get: { openUrl }, set: { openUrl = $0; edited() }), keyboard: .URL)
                    LfField(label: "Link to close", text: Binding(get: { closeUrl }, set: { closeUrl = $0; edited() }), keyboard: .URL)
                }

                if doors == nil {
                    SecondaryButton(connecting ? "Connecting…" : (kind == "links" ? "Check the links" : "Connect")) { connect() }
                    if !filled { T("Fill in all the fields first.").font(LfType.tiny).foregroundColor(c.muted) }
                }
                if let e = error { Plain(e).font(LfType.small).foregroundColor(c.danger) }

                if let list = doors {
                    if list.count > 1 {
                        T("Which door?").font(LfType.label).foregroundColor(c.text)
                        ForEach(list, id: \.id) { d in
                            HStack(spacing: 10) {
                                Circle().fill(d.id == door ? c.accent : c.line2).frame(width: 20, height: 20)
                                    .overlay(Circle().fill(c.onAccent).frame(width: 8, height: 8).opacity(d.id == door ? 1 : 0))
                                Plain(d.name).font(LfType.body).foregroundColor(c.text).frame(maxWidth: .infinity, alignment: .leading)
                                let st = GarageDoor.label(d.state)
                                if !st.isEmpty { T(st).font(LfType.tiny).foregroundColor(c.muted) }
                            }
                            .padding(.vertical, 6)
                            .tap { door = d.id }
                        }
                    } else if kind != "links" {
                        HStack(spacing: 8) {
                            LfIcon(LfIcons.check, c.accentInk, 18)
                            Plain(tr("Connected") + (list.first.map { $0.name.isEmpty ? "" : " · " + $0.name } ?? "")).font(LfType.label).foregroundColor(c.accentInk)
                        }
                    }
                    VStack(spacing: 0) {
                        ToggleRow(title: "Card on Home", subtitle: "Shows whether the door is open, and opens or closes it", on: homeCard, showDivider: platform.watchPossible) { homeCard = $0 }
                        if platform.watchPossible {
                            ToggleRow(title: "Menu on the watch", subtitle: "Open or close it from the watch. It asks before anything moves", on: watchMenu, showDivider: false) { watchMenu = $0 }
                        }
                    }
                    .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(c.raised))
                }
                if saved != nil {
                    T("Remove the garage door").font(.system(size: 13, weight: .semibold)).foregroundColor(c.danger).padding(.vertical, 8)
                        .tap { confirmRemove = true }
                }
                HStack {
                    Spacer()
                    T("Cancel").font(LfType.label).foregroundColor(c.muted).padding(12).tap(onClose)
                    T("Save").font(LfType.label).foregroundColor(doors != nil && door != nil ? c.accentInk : c.muted).padding(12)
                        .tap {
                            guard doors != nil, door != nil else { return }
                            GarageDoor.shared.save(config(), secrets())
                            let card = homeCard, menu = watchMenu
                            model.update {
                                $0.homeHidden = HomeLayout.toggle($0.homeHidden, "garage", show: card)
                                $0.watchHidden = HomeLayout.toggle($0.watchHidden, "garage", show: menu)
                            }
                            onClose()
                        }
                }
            }
            .padding(24)
        }
        .background(c.card.ignoresSafeArea())
        .onAppear { load() }
        .alert(isPresented: $confirmRemove) {
            Alert(title: Text(verbatim: tr("Remove the garage door?")),
                  message: Text(verbatim: tr("The login is deleted from the phone. The card on Home and the menu on the watch go away.")),
                  primaryButton: .destructive(Text(verbatim: tr("Remove"))) { GarageDoor.shared.remove(); onClose() },
                  secondaryButton: .cancel(Text(verbatim: tr("Cancel"))))
        }
    }
}

/** The card on Home: where the door stands, and a button that asks whether to open or close it. */
struct GarageCard: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.lf) private var c
    @ObservedObject private var observer = GarageObserver.shared
    @State private var ask = false

    var body: some View {
        let door = GarageDoor.shared
        if let cfg = door.config {
            let state = door.state
            let lit = state == .open || state == .opening || state == .closing
            LfCard(radius: 24, padding: 18, onTap: { ask = true }) {
                HStack(spacing: 12) {
                    LfIcon(garageIcon, lit ? c.onAccent : c.text, 24)
                        .frame(width: 44, height: 44)
                        .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(lit ? c.accent : c.raised))
                    VStack(alignment: .leading, spacing: 0) {
                        T("Garage door").font(.system(size: 20, weight: .semibold)).foregroundColor(c.text)
                        let label = GarageDoor.label(state)
                        T(label.isEmpty ? GarageDoor.kindName(cfg.kind) : label).font(LfType.small).foregroundColor(state == .open ? c.orangeInk : c.muted)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    PrimaryButton(door.busy ? "…" : "Open / close", enabled: !door.busy, fill: false) { ask = true }
                }
            }
            .task {
                // Fresh state while the card is on show.
                while !Task.isCancelled {
                    await door.refresh()
                    try? await Task.sleep(nanoseconds: 30_000_000_000)
                }
            }
            .confirmationDialog(Text(verbatim: tr("Garage door")), isPresented: $ask, titleVisibility: .visible) {
                if door.oneButton {
                    // ismartgate and Gogogate 2: one button, like their remote.
                    Button(tr("Open / close")) { run { await door.toggle() } }
                } else {
                    Button(tr("Open")) { run { await door.send(true) } }
                    Button(tr("Close")) { run { await door.send(false) } }
                }
                Button(tr("Cancel"), role: .cancel) {}
            } message: {
                Text(verbatim: tr(state == .open ? "The door is open. What do you want to do?" : state == .closed ? "The door is closed. What do you want to do?" : "Do you want to open or close the garage door?"))
            }
        }
    }

    private func run(_ action: @escaping @Sendable () async -> String) {
        Task { @MainActor in model.toastText(await action()) }
    }
}
