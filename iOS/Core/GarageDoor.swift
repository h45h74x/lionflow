import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
#if canImport(CommonCrypto)
import CommonCrypto
#endif

// The garage door: a port of the Android app's door package (DoorServices.kt and GarageDoor.kt), so both apps talk to
// the openers the same way.

/** Where a garage door stands. */
enum DoorState: String { case open, closed, opening, closing, unknown }

/** One door (or gate) the opener knows: its id for the opener, a name to show and where it stands. */
struct Door: Equatable {
    let id: String
    let name: String
    let state: DoorState
}

/** A message meant for the person: a wrong password, an address that can't be reached. */
struct DoorError: Error, LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

/** Something that opens and closes a garage door. */
protocol DoorService: AnyObject {
    /** The doors there are to choose from (also checks the login). */
    func doors() async throws -> [Door]
    func state(_ door: String) async throws -> DoorState
    /** Opens or closes `door`. False when it already was that way, so nothing was sent. */
    func set(_ door: String, open: Bool) async throws -> Bool
}

private func doorCall(_ url: URL, method: String = "GET", headers: [(String, String)] = [], body: Data? = nil) async throws -> (Int, String) {
    var r = URLRequest(url: url)
    r.httpMethod = method
    r.timeoutInterval = 15
    r.setValue(Http.userAgent, forHTTPHeaderField: "User-Agent")
    for (k, v) in headers { r.setValue(v, forHTTPHeaderField: k) }
    r.httpBody = body
    let (data, resp) = try await Http.session.data(for: r)
    return ((resp as? HTTPURLResponse)?.statusCode ?? 0, String(decoding: data, as: UTF8.self))
}

/** Percent-encodes a query value the way OkHttp does: only letters, digits and -._~ are left as they are. */
private func queryEncode(_ s: String) -> String {
    let ok = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~")
    return s.addingPercentEncoding(withAllowedCharacters: ok) ?? s
}

// MARK: ismartgate and Gogogate 2

/// ismartgate and Gogogate 2 openers, through the opener's own API (api.php): the command is sent AES-encrypted, and
/// the answer is XML. ismartgate derives the key from the username and password; Gogogate 2 uses one fixed key.
/// The protocol follows the MIT-licensed ismartgate library (github.com/bdraco/ismartgate) that Home Assistant uses.
///
/// An ismartgate is reached at home by its IP address, and from anywhere by its UDI (UDI.isgaccess.com, the opener's
/// remote access). The opener has one button per door that starts and stops it, so the door's state is checked first.
final class GateApi: DoorService, @unchecked Sendable {
    static let gogogateKey = "0e3b7%i1X9@54cAf"

    private let user: String
    private let password: String
    private let ismartgate: Bool
    private let key: String
    private let bases: [String]
    private var working: String?

    init(_ host: String, _ user: String, _ password: String, ismartgate: Bool = true) {
        self.user = user
        self.password = password
        self.ismartgate = ismartgate
        key = ismartgate ? Self.isgKey(user, password) : Self.gogogateKey
        bases = Self.bases(host, ismartgate: ismartgate)
    }

    static func sha1(_ s: String) -> String {
        #if canImport(CommonCrypto)
        let bytes = Array(s.utf8)
        var digest = [UInt8](repeating: 0, count: Int(CC_SHA1_DIGEST_LENGTH))
        CC_SHA1(bytes, CC_LONG(bytes.count), &digest)
        return digest.map { String(format: "%02x", $0) }.joined()
        #else
        return ""
        #endif
    }

    private static func cut(_ s: String, _ from: Int, _ to: Int) -> String {
        let a = s.index(s.startIndex, offsetBy: from), b = s.index(s.startIndex, offsetBy: to)
        return String(s[a..<b])
    }

    static func isgKey(_ user: String, _ password: String) -> String {
        let h = sha1(user.lowercased() + password)
        return cut(h, 32, 36) + "a" + cut(h, 7, 10) + "!" + cut(h, 18, 21) + "*#" + cut(h, 24, 26)
    }

    static func token(_ user: String) -> String { sha1(user.lowercased() + "@ismartgate") }

    private static let ip = try! NSRegularExpression(pattern: "^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?$")

    /// The addresses to try for what was typed: a UDI ("A1B2C3") becomes UDI.isgaccess.com (https first, then
    /// http); an IP address is reached directly on the home network.
    static func bases(_ typed: String, ismartgate: Bool) -> [String] {
        let t = typed.trimmingCharacters(in: .whitespacesAndNewlines)
        var scheme: String? = nil
        var rest = t
        for s in ["https://", "http://"] where t.lowercased().hasPrefix(s) {
            scheme = String(s.dropLast(3))
            rest = String(t.dropFirst(s.count))
        }
        let host = (rest.components(separatedBy: "/").first ?? "").trimmingCharacters(in: .whitespaces)
        if host.isEmpty { return [] }
        if let scheme = scheme { return ["\(scheme)://\(host)"] }
        let whole = NSRange(host.startIndex..., in: host)
        if ip.firstMatch(in: host, range: whole) != nil || host.hasSuffix(".local") || host.contains(":") { return ["http://\(host)"] }
        let name = ismartgate && !host.contains(".") ? "\(host).isgaccess.com" : host
        return ["https://\(name)", "http://\(name)"]
    }

    #if canImport(CommonCrypto)
    private static func aes(_ op: CCOperation, _ key: String, _ iv: [UInt8], _ data: [UInt8]) throws -> [UInt8] {
        let k = Array(key.utf8)
        var out = [UInt8](repeating: 0, count: data.count + kCCBlockSizeAES128)
        var moved = 0
        let status = CCCrypt(op, CCAlgorithm(kCCAlgorithmAES), 0, k, k.count, iv, data, data.count, &out, out.count, &moved)
        guard status == CCCryptorStatus(kCCSuccess) else { throw DoorError("The opener's answer couldn't be read. Check the address") }
        return Array(out[0..<moved])
    }
    #endif

    static func randomIv() -> String { String(UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased().prefix(16)) }

    /** AES/CBC/PKCS5 as the opener wants it: 16 characters of IV in front, then the ciphertext in Base64. */
    static func encrypt(_ key: String, _ content: String, iv: String = randomIv()) throws -> String {
        var ivb = Array(iv.utf8).prefix(16).map { $0 }
        while ivb.count < 16 { ivb.append(0) }
        var data = Array(content.utf8)
        let n = 16 - data.count % 16
        data += [UInt8](repeating: UInt8(n), count: n)
        #if canImport(CommonCrypto)
        let ct = try aes(CCOperation(kCCEncrypt), key, ivb, data)
        return String(decoding: ivb, as: UTF8.self) + Data(ct).base64EncodedString()
        #else
        throw DoorError("Not supported here")
        #endif
    }

    static func decrypt(_ key: String, _ content: String) throws -> String {
        guard content.count > 16 else { throw DoorError("too short") }
        let iv = Array(content.prefix(16).utf8)
        guard iv.count == 16, let ct = Data(base64Encoded: String(content.dropFirst(16)).trimmingCharacters(in: .whitespacesAndNewlines)) else {
            throw DoorError("not encrypted")
        }
        #if canImport(CommonCrypto)
        let out = try aes(CCOperation(kCCDecrypt), key, iv, Array(ct))
        guard let n = out.last.map(Int.init), n >= 1, n <= 16, n <= out.count else { throw DoorError("bad padding") }
        return String(decoding: out.dropLast(n), as: UTF8.self)
        #else
        throw DoorError("Not supported here")
        #endif
    }

    /** The command as Python's json.dumps writes it (", " between items, non-ASCII as \u escapes). */
    static func command(_ parts: String...) -> String {
        "[" + parts.map { s -> String in
            var out = "\""
            for u in s.utf16 {
                switch u {
                case 0x22: out += "\\\""
                case 0x5C: out += "\\\\"
                case 0x0A: out += "\\n"
                case 0x0D: out += "\\r"
                case 0x09: out += "\\t"
                case 0x08: out += "\\b"
                case 0x0C: out += "\\f"
                case 0..<0x20, 0x80...: out += String(format: "\\u%04x", u)
                default: out += String(UnicodeScalar(UInt8(u)))
                }
            }
            return out + "\""
        }.joined(separator: ", ") + "]"
    }

    static func tag(_ xml: String, _ name: String) -> String? {
        guard let re = try? NSRegularExpression(pattern: "<\(name)>(.*?)</\(name)>", options: [.dotMatchesLineSeparators]),
              let m = re.firstMatch(in: xml, range: NSRange(xml.startIndex..., in: xml)), let r = Range(m.range(at: 1), in: xml) else { return nil }
        return String(xml[r]).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func stateOf(_ s: String?) -> DoorState {
        switch s?.lowercased() { case "opened": return .open; case "closed": return .closed; default: return .unknown }
    }

    /** The doors in an info answer, with the code each needs to be moved. */
    static func parseDoors(_ xml: String, ismartgate: Bool) -> [(Door, String)] {
        let shared = ismartgate ? nil : tag(xml, "apicode")
        return (1...3).compactMap { i in
            guard let d = tag(xml, "door\(i)"), let code = ismartgate ? tag(d, "apicode") : shared else { return nil }
            let name = tag(d, "name") ?? ""
            let on = ismartgate ? tag(d, "enabled")?.lowercased() == "yes" : !name.isEmpty
            if !on || name.isEmpty { return nil }
            return (Door(id: String(i), name: name, state: stateOf(tag(d, "status"))), code)
        }
    }

    /** Throws the opener's own error, if the answer is one. */
    static func checkError(_ xml: String) throws {
        guard let err = tag(xml, "error") else { return }
        let code = tag(err, "errorcode").flatMap { Int($0) }
        let msg = tag(err, "errormsg") ?? ""
        switch code {
        case 11, 21, 22: throw DoorError("Wrong username or password")
        default: throw DoorError("The opener said: " + (msg.isEmpty ? "error \(code ?? 0)" : msg))
        }
    }

    private func request(_ option: String, _ arg1: String = "", _ arg2: String = "") async throws -> String {
        if bases.isEmpty { throw DoorError("Type the opener's address") }
        let data = try Self.encrypt(key, Self.command(user, password, option, arg1, arg2))
        var last: Error? = nil
        for base in [working].compactMap({ $0 }) + bases.filter({ $0 != working }) {
            var q = "data=" + queryEncode(data)
            if ismartgate { q += "&t=\(Int.random(in: 1...100_000_000))&token=" + Self.token(user) }
            guard let url = URL(string: "\(base)/api.php?\(q)") else { continue }
            do {
                let (code, body) = try await doorCall(url)
                if code < 200 || code > 299 { last = DoorError("The opener answered with error \(code)"); continue }
                // Errors come back unencrypted.
                let xml = (try? Self.decrypt(key, body)) ?? body
                if !xml.contains("<") { last = DoorError("The opener's answer couldn't be read. Check the address"); continue }
                try Self.checkError(xml)
                working = base
                return xml
            } catch let e as DoorError {
                if e.message.hasPrefix("Wrong") || e.message.hasPrefix("The opener said") { throw e }
                last = e
            } catch {
                last = error
            }
        }
        if let e = last as? DoorError { throw e }
        throw DoorError("Couldn't reach the opener" + (last.map { " (" + Http.describe($0) + ")" } ?? ""))
    }

    private func info() async throws -> [(Door, String)] { Self.parseDoors(try await request("info"), ismartgate: ismartgate) }

    func doors() async throws -> [Door] { try await info().map { $0.0 } }

    func state(_ door: String) async throws -> DoorState { try await info().first { $0.0.id == door }?.0.state ?? .unknown }

    private func activate(_ door: String, _ code: String) async throws {
        let xml = try await request("activate", door, code)
        if let result = Self.tag(xml, "result"), result.lowercased() != "ok" { throw DoorError("The opener said: \(result)") }
    }

    func set(_ door: String, open: Bool) async throws -> Bool {
        guard let hit = try await info().first(where: { $0.0.id == door }) else { throw DoorError("The door isn't set up on the opener any more") }
        let (d, code) = hit
        if d.state == (open ? .open : .closed) { return false }
        try await activate(door, code)
        return true
    }

    /// Presses the opener's button once, like the remote: a closed door opens, an open one closes, a moving one
    /// stops. Returns where the door stood before.
    func toggle(_ door: String) async throws -> DoorState {
        guard let hit = try await info().first(where: { $0.0.id == door }) else { throw DoorError("The door isn't set up on the opener any more") }
        let (d, code) = hit
        try await activate(door, code)
        return d.state
    }
}

// MARK: Home Assistant

/// A garage door (a "cover") in Home Assistant, through its REST API with a long-lived access token.
final class HomeAssistantApi: DoorService, @unchecked Sendable {
    private let base: String
    private let token: String

    init(_ address: String, _ token: String) {
        var a = address.trimmingCharacters(in: .whitespacesAndNewlines)
        while a.hasSuffix("/") { a.removeLast() }
        base = a.lowercased().hasPrefix("http://") || a.lowercased().hasPrefix("https://") ? a : "http://" + a
        self.token = token
    }

    static func stateOf(_ s: String?) -> DoorState {
        switch s?.lowercased() {
        case "open": return .open
        case "closed": return .closed
        case "opening": return .opening
        case "closing": return .closing
        default: return .unknown
        }
    }

    /** The covers in a /api/states answer: garage doors and gates first. */
    static func parseCovers(_ arr: [[String: Any]]) -> [Door] {
        var out: [(Door, Int, Int)] = []
        for (i, o) in arr.enumerated() {
            guard let id = o["entity_id"] as? String, id.hasPrefix("cover.") else { continue }
            let attrs = o["attributes"] as? [String: Any]
            let friendly = (attrs?["friendly_name"] as? String).flatMap { $0.trimmingCharacters(in: .whitespaces).isEmpty ? nil : $0 }
            let rank: Int
            switch attrs?["device_class"] as? String { case "garage": rank = 0; case "gate": rank = 1; default: rank = 2 }
            out.append((Door(id: id, name: friendly ?? String(id.dropFirst(6)), state: stateOf(o["state"] as? String)), rank, i))
        }
        return out.sorted { $0.1 != $1.1 ? $0.1 < $1.1 : $0.2 < $1.2 }.map { $0.0 }
    }

    private func call(_ path: String, method: String = "GET", body: Data? = nil) async throws -> String {
        guard let url = URL(string: base + path) else { throw DoorError("The address doesn't look right") }
        var headers = [("Authorization", "Bearer \(token)")]
        if body != nil { headers.append(("Content-Type", "application/json")) }
        let (code, text): (Int, String)
        do { (code, text) = try await doorCall(url, method: method, headers: headers, body: body) }
        catch { throw DoorError("Couldn't reach Home Assistant (" + Http.describe(error) + ")") }
        if code == 401 || code == 403 { throw DoorError("Home Assistant didn't accept the token") }
        if code < 200 || code > 299 { throw DoorError("Home Assistant answered with error \(code)") }
        return text
    }

    func doors() async throws -> [Door] {
        guard let data = try await call("/api/states").data(using: .utf8),
              let arr = (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]] else { throw DoorError("That doesn't look like Home Assistant") }
        let covers = Self.parseCovers(arr)
        if covers.isEmpty { throw DoorError("Home Assistant has no garage doors (covers)") }
        return covers
    }

    func state(_ door: String) async throws -> DoorState {
        let data = try await call("/api/states/\(door)").data(using: .utf8) ?? Data()
        return Self.stateOf(((try? JSONSerialization.jsonObject(with: data)) as? [String: Any])?["state"] as? String)
    }

    func set(_ door: String, open: Bool) async throws -> Bool {
        let now = try await state(door)
        if now == (open ? .open : .closed) || now == (open ? .opening : .closing) { return false }
        let body = try JSONSerialization.data(withJSONObject: ["entity_id": door])
        _ = try await call("/api/services/cover/" + (open ? "open_cover" : "close_cover"), method: "POST", body: body)
        return true
    }
}

// MARK: Links

/// Two web links, one to open and one to close (IFTTT, Homey, Shelly, Node-RED and most other services have them).
/// Called with GET; a link that wants POST (it answers 405) is called again with POST. Shelly Cloud links
/// (…shelly.cloud/device/relay/control?id=…&auth_key=…&channel=0&turn=on) only take POST, with the values as a form:
/// they are posted right away. Shelly answers 200 with "isok": false when it refused. There is no state to read.
final class LinksApi: DoorService, @unchecked Sendable {
    private let openUrl: String
    private let closeUrl: String

    init(_ openUrl: String, _ closeUrl: String) {
        self.openUrl = openUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        self.closeUrl = closeUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func web(_ s: String) -> URL? {
        let l = s.lowercased()
        guard l.hasPrefix("http://") || l.hasPrefix("https://"), let u = URL(string: s), u.host != nil else { return nil }
        return u
    }

    func doors() async throws -> [Door] {
        if Self.web(openUrl) == nil || Self.web(closeUrl) == nil { throw DoorError("Both links must start with http:// or https://") }
        return [Door(id: "1", name: "Garage door", state: .unknown)]
    }

    func state(_ door: String) async throws -> DoorState { .unknown }

    func set(_ door: String, open: Bool) async throws -> Bool {
        guard let url = Self.web(open ? openUrl : closeUrl) else { throw DoorError("The link doesn't look right") }
        var answer: (Int, String)
        do {
            if Self.isShellyCloud(url.host ?? "") { answer = try await Self.postForm(url) } else { answer = try await doorCall(url) }
            if answer.0 == 405 { answer = try await doorCall(url, method: "POST", body: Data()) }
        } catch {
            throw DoorError("Couldn't reach the link (" + Http.describe(error) + ")")
        }
        let code = answer.0
        if code < 200 || code > 299 { throw DoorError("The link answered with error \(code)") }
        if let why = Self.refusal(answer.1) { throw DoorError("The link answered: \(why)") }
        return true
    }

    private static func postForm(_ url: URL) async throws -> (Int, String) {
        guard var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return try await doorCall(url, method: "POST", body: Data()) }
        let form = (parts.queryItems ?? []).map { queryEncode($0.name) + "=" + queryEncode($0.value ?? "") }.joined(separator: "&")
        parts.query = nil
        return try await doorCall(parts.url ?? url, method: "POST", headers: [("Content-Type", "application/x-www-form-urlencoded")], body: Data(form.utf8))
    }

    static func isShellyCloud(_ host: String) -> Bool {
        let h = host.lowercased()
        return h == "shelly.cloud" || h.hasSuffix(".shelly.cloud")
    }

    /// What a JSON answer of `"isok": false` (Shelly Cloud) says went wrong, else nil.
    static func refusal(_ body: String) -> String? {
        guard let data = body.trimmingCharacters(in: .whitespacesAndNewlines).data(using: .utf8),
              let j = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let ok = j["isok"] as? Bool, !ok else { return nil }
        var parts: [String] = []
        if let e = j["errors"] as? [String: Any] {
            for k in e.keys.sorted() { let v = (e[k] as? String) ?? ""; parts.append(v.isEmpty ? k : v) }
        } else if let a = j["errors"] as? [Any] {
            parts += a.map { ($0 as? String) ?? "\($0)" }
        }
        let text = parts.filter { !$0.isEmpty }.joined(separator: ", ")
        return String((text.isEmpty ? "isok: false" : text).prefix(80))
    }
}

// MARK: The garage door

/// The garage door: which opener it is (set up in Settings), where the door stands, and opening and closing it.
/// Used by the Home card and the watch. Passwords, tokens and links are kept in the Keychain and only ever sent to
/// the opener itself.
///
/// `shared` is the first door, kept under the keys it always had. A second door or gate (`second`) works the same
/// way, with its own opener, and is kept under keys of its own ("garageDoor2.", "garage-door2@").
final class GarageDoor: @unchecked Sendable {
    static let shared = GarageDoor(number: 1)
    /** The second door or gate (optional). */
    static let second = GarageDoor(number: 2)
    /** Both doors, first and second, set up or not. */
    static var all: [GarageDoor] { [shared, second] }
    /** The doors that are set up, the first door first. */
    static var configuredDoors: [GarageDoor] { all.filter { $0.configured } }
    /** True when at least one door is set up. */
    static var anyConfigured: Bool { all.contains { $0.configured } }

    /** 1 for the first door, 2 for the second. */
    let number: Int
    /** What the stored settings' names start with. */
    private let prefix: String
    /** What the Keychain keys start with. */
    private let keyPrefix: String

    init(number: Int) {
        self.number = number
        prefix = number == 1 ? "garageDoor." : "garageDoor\(number)."
        keyPrefix = number == 1 ? "garage-door@" : "garage-door\(number)@"
    }

    /** The openers to choose from, in the order they are offered. */
    static let kinds: [(String, String)] = [("ismartgate", "ismartgate"), ("gogogate2", "Gogogate 2"), ("homeassistant", "Home Assistant"), ("links", "Web links")]

    /// `host`: the opener's or Home Assistant's address; `door`: which door on it; `doorName`: its name on the opener,
    /// to show; `name`: the person's own name for it ("" for the usual one).
    struct Config: Equatable {
        var kind: String
        var host = ""
        var user = ""
        var door = "1"
        var doorName = ""
        var name = ""
    }

    /** What the setup form holds besides `Config`: the password or token, and the two links. */
    struct Secrets: Equatable {
        var secret = ""
        var openUrl = ""
        var closeUrl = ""
    }

    private let lock = NSRecursiveLock()
    private var defaults: UserDefaults?
    private var secrets: SecretBackend?
    private var log: (String) -> Void = { _ in }
    private var tag: String { number == 1 ? "garage" : "garage \(number)" }
    private var _config: Config?
    private var _state: DoorState = .unknown
    private var _busy = false
    private var service: DoorService?
    private var target: DoorState?
    private var targetUntil = 0.0
    private var lastRead = 0.0
    private var poll: Task<Void, Never>?
    /** Told after anything here has changed (on any thread). */
    var onChange: () -> Void = {}

    // The Keychain keys have an "@" no account profile starts with, so signing out of a car account leaves them.
    private func key(_ name: String) -> String { keyPrefix + name }
    /** The stored settings of a door (the secrets are kept apart, in the Keychain). */
    private static let settingNames = ["kind", "host", "user", "door", "doorName", "name"]

    private func locked<T>(_ f: () -> T) -> T { lock.lock(); defer { lock.unlock() }; return f() }
    private func changed() { onChange() }

    var config: Config? { locked { _config } }
    var state: DoorState { locked { _state } }
    var busy: Bool { locked { _busy } }
    var configured: Bool { config != nil }

    /** The usual name, in English, when the person hasn't given one. */
    var defaultName: String { number == 1 ? "Garage door" : "Second door" }

    /** The name to show: the person's own, or "Garage door" (the first door) or "Second door", translated. */
    var title: String {
        let n = (config?.name ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return n.isEmpty ? tr(defaultName) : n
    }

    func start(_ defaults: UserDefaults, _ secrets: SecretBackend, log: @escaping (String) -> Void) {
        locked {
            self.defaults = defaults
            self.secrets = secrets
            self.log = log
            let p = prefix
            _config = defaults.string(forKey: p + "kind").map {
                Config(kind: $0, host: defaults.string(forKey: p + "host") ?? "", user: defaults.string(forKey: p + "user") ?? "",
                       door: defaults.string(forKey: p + "door") ?? "1", doorName: defaults.string(forKey: p + "doorName") ?? "",
                       name: defaults.string(forKey: p + "name") ?? "")
            }
            service = nil
            _state = .unknown
        }
    }

    /** Reads the set-up again (after a backup was put back). The passwords stay as they are on this phone. */
    func reload() {
        let saved: (UserDefaults, SecretBackend, (String) -> Void)? = locked {
            guard let d = defaults, let s = secrets else { return nil }
            return (d, s, log)
        }
        guard let it = saved else { return }
        locked { poll?.cancel(); poll = nil; target = nil; lastRead = 0 }
        start(it.0, it.1, log: it.2)
        changed()
    }

    func savedSecrets() -> Secrets {
        locked {
            Secrets(secret: secrets?.read(key("secret")) ?? "", openUrl: secrets?.read(key("open")) ?? "", closeUrl: secrets?.read(key("close")) ?? "")
        }
    }

    static func serviceFor(_ c: Config, _ s: Secrets) -> DoorService {
        switch c.kind {
        case "ismartgate": return GateApi(c.host, c.user, s.secret, ismartgate: true)
        case "gogogate2": return GateApi(c.host, c.user, s.secret, ismartgate: false)
        case "homeassistant": return HomeAssistantApi(c.host, s.secret)
        default: return LinksApi(s.openUrl, s.closeUrl)
        }
    }

    private func current() -> DoorService? {
        locked {
            guard let c = _config else { return nil }
            if let s = service { return s }
            let s = Self.serviceFor(c, savedSecretsUnlocked())
            service = s
            return s
        }
    }

    private func savedSecretsUnlocked() -> Secrets {
        Secrets(secret: secrets?.read(key("secret")) ?? "", openUrl: secrets?.read(key("open")) ?? "", closeUrl: secrets?.read(key("close")) ?? "")
    }

    func save(_ c: Config, _ s: Secrets) {
        var c = c
        c.host = c.host.trimmingCharacters(in: .whitespacesAndNewlines)
        c.user = c.user.trimmingCharacters(in: .whitespacesAndNewlines)
        c.name = c.name.trimmingCharacters(in: .whitespacesAndNewlines)
        locked {
            if let d = defaults {
                d.set(c.kind, forKey: prefix + "kind")
                d.set(c.host, forKey: prefix + "host")
                d.set(c.user, forKey: prefix + "user")
                d.set(c.door, forKey: prefix + "door")
                d.set(c.doorName, forKey: prefix + "doorName")
                d.set(c.name, forKey: prefix + "name")
            }
            func put(_ name: String, _ v: String) {
                let t = v.trimmingCharacters(in: .whitespacesAndNewlines)
                secrets?.write(key(name), name == "secret" ? (v.isEmpty ? nil : v) : (t.isEmpty ? nil : t))
            }
            put("secret", s.secret)
            put("open", s.openUrl)
            put("close", s.closeUrl)
            service = nil
            target = nil
            lastRead = 0
            _state = .unknown
            _config = c
        }
        log("\(tag): set up (\(c.kind))")
        changed()
        Task { await self.refresh(force: true) }
    }

    func remove() {
        locked {
            for k in Self.settingNames { defaults?.removeObject(forKey: prefix + k) }
            for k in ["secret", "open", "close"] { secrets?.write(key(k), nil) }
            service = nil
            target = nil
            poll?.cancel()
            _config = nil
            _state = .unknown
        }
        log("\(tag): removed")
        changed()
    }

    /** Reads where the door stands (at most every 15 seconds unless `force`). */
    func refresh(force: Bool = false) async {
        guard let svc = current(), let c = config else { return }
        if c.kind == "links" { settle(.unknown); return }
        let now = Date().timeIntervalSince1970
        let skip: Bool = locked {
            if !force && now - lastRead < 15 { return true }
            lastRead = now
            return false
        }
        if skip { return }
        guard let read = try? await svc.state(c.door) else { return }
        settle(read)
    }

    /** While the door is moving, "Opening…" or "Closing…" stays until the opener reports it there (or a minute has passed). */
    private func settle(_ read: DoorState) {
        locked {
            if let t = target, read != t, Date().timeIntervalSince1970 < targetUntil {
                _state = t == .open ? .opening : .closing
                return
            }
            target = nil
            _state = read
        }
        changed()
    }

    private func begin() -> Bool {
        locked {
            if _busy { return false }
            _busy = true
            return true
        }
    }

    private func end() {
        locked { _busy = false }
        changed()
    }

    private func moving(to t: DoorState?, seconds: Double) {
        locked {
            target = t
            targetUntil = Date().timeIntervalSince1970 + seconds
            if let t = t { _state = t == .open ? .opening : .closing }
        }
        changed()
        watch()
    }

    /** Opens or closes the door. Returns what to tell the person. */
    func send(_ open: Bool) async -> String {
        guard let svc = current(), let c = config else { return "No garage door is set up" }
        if !begin() { return "Wait a moment, the last command is still on its way" }
        defer { end() }
        do {
            let sent = try await svc.set(c.door, open: open)
            if !sent {
                settle(open ? .open : .closed)
                log("\(tag): already \(open ? "open" : "closed") (\(c.kind))")
                return open ? "The garage door is already open" : "The garage door is already closed"
            }
            log("\(tag): \(open ? "open" : "close") sent (\(c.kind))")
            moving(to: open ? .open : .closed, seconds: c.kind == "links" ? 20 : 60)
            return open ? "Opening the garage door" : "Closing the garage door"
        } catch {
            let msg = (error as? DoorError)?.message ?? Http.describe(error)
            log("\(tag): failed (\(c.kind)): \(msg)")
            return msg
        }
    }

    /// ismartgate and Gogogate 2 have one button per door, like their remote, so they get one "Open / close" button
    /// instead of two.
    var oneButton: Bool { ["ismartgate", "gogogate2"].contains(config?.kind ?? "") }

    /** Presses the opener's one button: a closed door opens, an open one closes, a moving one stops. */
    func toggle() async -> String {
        guard let c = config else { return "No garage door is set up" }
        guard let gate = current() as? GateApi else { return await send(state != .open) }
        if !begin() { return "Wait a moment, the last command is still on its way" }
        defer { end() }
        do {
            let was = try await gate.toggle(c.door)
            log("\(tag): button pressed, was \(was.rawValue) (\(c.kind))")
            switch was {
            case .open: moving(to: .closed, seconds: 60); return "Closing the garage door"
            case .closed: moving(to: .open, seconds: 60); return "Opening the garage door"
            default:
                locked { lastRead = 0 }
                Task {
                    try? await Task.sleep(nanoseconds: 5_000_000_000)
                    await self.refresh(force: true)
                }
                return "Sent to the garage door"
            }
        } catch {
            let msg = (error as? DoorError)?.message ?? Http.describe(error)
            log("\(tag): failed (\(c.kind)): \(msg)")
            return msg
        }
    }

    /** Follows the door until it has got there. */
    private func watch() {
        let task = Task { [weak self] in
            while true {
                guard let s = self else { return }
                let going: Bool = s.locked { s.target != nil && Date().timeIntervalSince1970 < s.targetUntil + 1 }
                if !going { break }
                try? await Task.sleep(nanoseconds: 4_000_000_000)
                if Task.isCancelled { return }
                await s.refresh(force: true)
            }
            guard let s = self else { return }
            let still: Bool = s.locked { s.target != nil }
            if still {
                s.locked { s.target = nil }
                await s.refresh(force: true)
            }
        }
        locked {
            poll?.cancel()
            poll = task
        }
    }

    /** The state as a short text ("" when it isn't known). */
    static func label(_ s: DoorState) -> String {
        switch s {
        case .open: return "Door is open"
        case .closed: return "Door is closed"
        case .opening: return "Opening…"
        case .closing: return "Closing…"
        case .unknown: return ""
        }
    }

    static func kindName(_ kind: String?) -> String { kinds.first { $0.0 == kind }?.1 ?? "Garage door" }
}
