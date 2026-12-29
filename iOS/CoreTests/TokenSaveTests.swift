import XCTest
@testable import LionFlowCore

/** A Keychain that can be made to refuse. */
private final class FailingSecrets: SecretBackend {
    private let memory = MemorySecrets()
    /** How many more writes of a key fail. */
    var failWrites: [String: Int] = [:]
    /** How many more reads of a key work before it can't be read. */
    var readsLeft: [String: Int] = [:]

    func read(_ key: String) -> String? {
        if let n = readsLeft[key] {
            if n == 0 { return nil }
            readsLeft[key] = n - 1
        }
        return memory.read(key)
    }
    @discardableResult func write(_ key: String, _ value: String?) -> Bool {
        if value != nil, let n = failWrites[key], n > 0 {
            failWrites[key] = n - 1
            return false
        }
        return memory.write(key, value)
    }
    func keys() -> [String] { memory.keys() }
    func unreadable(_ key: String) -> Bool { readsLeft[key] == 0 }
}

/** The renewed sign-in must not be lost when the Keychain refuses, the caller gives up or the user signs out. */
final class TokenSaveTests: XCTestCase {
    private var suite = ""
    private var realSession: URLSession?
    private var secrets = FailingSecrets()
    private var secure = SecureStore(MemorySecrets())
    private var api: StellantisApi!

    override func setUp() {
        super.setUp()
        suite = "lionflow-token-tests-" + UUID().uuidString
        Brands.current = .peugeot
        let configs = ParityTestCase.assets.appendingPathComponent("stellantis_configs.json")
        if let text = try? String(contentsOf: configs, encoding: .utf8) { try? StellantisConfig.setText(text) }
        FakeServer.reset()
        realSession = Http.session
        Http.session = FakeServer.session()
        FakeServer.answer("grant_type=", #"{"access_token": "access-2", "refresh_token": "refresh-2", "expires_in": 3600}"#)
        secrets = FailingSecrets()
        secure = SecureStore(secrets)
        secure.retryNanos = 1_000_000
        secure.put(StellantisApi.kRefresh, "refresh-1")
        api = StellantisApi(secure, SettingsStore(UserDefaults(suiteName: suite)!))
    }

    override func tearDown() {
        if let s = realSession { Http.session = s }
        FakeServer.reset()
        UserDefaults().removePersistentDomain(forName: suite)
        super.tearDown()
    }

    private func vehiclesError() async -> Error? {
        do { _ = try await api.vehicles(); return nil } catch { return error }
    }

    private func answerCars(code: Int = 200) { FakeServer.answer("/user/vehicles", #"{"_embedded": {"vehicles": []}}"#, code: code) }

    func testAShortFaultLosesNothing() async {
        answerCars()
        secrets.failWrites[StellantisApi.kRefresh] = 3
        let error = await vehiclesError()
        XCTAssertNil(error)
        XCTAssertEqual(secure.get(StellantisApi.kRefresh), "refresh-2")
        XCTAssertEqual(secure.get(StellantisApi.kAccess), "access-2")
    }

    func testALastingFaultIsAnErrorAndNotASignOut() async {
        secrets.failWrites[StellantisApi.kRefresh] = 1000
        let error = await vehiclesError()
        XCTAssertTrue(error is ApiException, "\(String(describing: error))")
        XCTAssertEqual(secure.get(StellantisApi.kRefresh), "refresh-1")
        XCTAssertNil(secure.get(StellantisApi.kAccess), "nothing else is saved after it")
        XCTAssertTrue(api.isSignedIn)
    }

    func testAnUnreadableAccessTokenAfterA401IsNotASignOut() async {
        secure.put(StellantisApi.kAccess, "access-1")
        secure.put(StellantisApi.kExpires, String(nowMillis() + 3_600_000))
        answerCars(code: 401)
        secrets.readsLeft[StellantisApi.kAccess] = 2
        let error = await vehiclesError()
        XCTAssertTrue(error is ApiException, "\(String(describing: error))")
        XCTAssertEqual(secure.get(StellantisApi.kRefresh), "refresh-1")
    }

    func testARenewalIsSavedWhenItsCallerIsCancelled() async {
        answerCars()
        let api: StellantisApi = self.api
        let task = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            _ = try? await api.vehicles()
        }
        await task.value
        XCTAssertEqual(secure.get(StellantisApi.kRefresh), "refresh-2")
    }

    func testASignOutDuringARenewalStaysASignOut() async {
        let api: StellantisApi = self.api
        FakeServer.onAsk = { url in if url.contains("grant_type=") { api.signOut() } }
        let error = await vehiclesError()
        XCTAssertNotNil(error)
        XCTAssertNil(secure.get(StellantisApi.kRefresh))
        XCTAssertNil(secure.get(StellantisApi.kAccess))
    }

    func testAnotherSignInDuringARenewalStays() async {
        let secure = self.secure
        FakeServer.onAsk = { url in if url.contains("grant_type=") { secure.put(StellantisApi.kRefresh, "refresh-other") } }
        let error = await vehiclesError()
        XCTAssertNotNil(error)
        XCTAssertEqual(secure.get(StellantisApi.kRefresh), "refresh-other")
        XCTAssertNil(secure.get(StellantisApi.kAccess))
    }

    func testASignInOnlyNeedsTheRefreshToken() async throws {
        secrets.failWrites[StellantisApi.kAccess] = 1000
        try await api.exchangeCode("code")
        XCTAssertEqual(secure.get(StellantisApi.kRefresh), "refresh-2")
        XCTAssertNil(secure.get(StellantisApi.kAccess))
    }
}
