//
// Copyright (C) 2026 Curity AB. All rights reserved.
//
// The contents of this file are the property of Curity AB.
// You may not copy or use this file, in either source code
// or executable form, except in compliance with terms
// set by Curity AB.
//
// For further information, please contact Curity AB.
//
import Foundation
import XCTest
import IdsvrHaapiSdk
internal import ExpoModulesCore
@testable import RNIdsvrHaapiSdk

// File delivered alongside the Android `IdsvrHaapiReactNativeSdkModuleTest.kt`
// and mirrors that test in coverage and case order. Since HSRN-23, this file
// runs in the full native iOS test workspace (`npm run test:ios:native`).
//
// SDK type construction strategy:
//   - `HaapiAccessor` / `OAuthAccessor`: implemented by hand-rolled fakes
//     conforming to the `@objc` protocols. The protocols expose
//     `haapiManager` / `oAuthTokenManager` as non-optional getters whose
//     concrete types are `final`, so negative-path tests still use fakes that
//     `fatalError` from those getters; the tests intentionally avoid paths
//     that would read them.
//   - Cases that need a fully-wired bridge use `RealHaapiAccessor` /
//     `RealOAuthAccessor`, which wrap real SDK managers built via
//     `HaapiModelFixtures` and let the production bridge constructors read the
//     accessors without trapping.
//   - The suite therefore covers both categories now: store/error-mapping
//     paths with fakes, and fully wired lifecycle paths with real managers.

// MARK: - Fakes

/// Bare-minimum HaapiAccessor whose manager getters fatalError. Used for
/// tests that assert the bridge throws before the manager is read.
private final class FakeHaapiAccessor: NSObject, HaapiAccessor, @unchecked Sendable {
    var haapiManager: HaapiManager {
        fatalError("FakeHaapiAccessor.haapiManager is not constructible in JVM-equivalent iOS unit tests.")
    }
    var oAuthTokenManager: OAuthTokenManager {
        fatalError("FakeHaapiAccessor.oAuthTokenManager is not constructible in JVM-equivalent iOS unit tests.")
    }

    private(set) var closeCalls = 0
    func close() {
        closeCalls += 1
    }
}

private final class FakeOAuthAccessor: NSObject, OAuthAccessor {
    var oAuthTokenManager: OAuthTokenManager {
        fatalError("FakeOAuthAccessor.oAuthTokenManager is not constructible in JVM-equivalent iOS unit tests.")
    }
}

/// Real accessor returning real `HaapiManager` and `OAuthTokenManager`
/// instances constructed via `HaapiModelFixtures`. Used by the bridge-wired
/// lifecycle tests that need a non-fatal manager getter. The managers'
/// network calls never fire because the lifecycle tests don't drive flow
/// operations — they only exercise init / close / re-init orchestration.
private final class RealHaapiAccessor: NSObject, HaapiAccessor, @unchecked Sendable {
    let _haapiManager: HaapiManager
    let _oAuthTokenManager: OAuthTokenManager
    private(set) var closeCalls = 0

    // `NSObject.init()` is non-throwing, so we can't override it with a
    // throwing init. `try!` is acceptable for test fixtures — a failure to
    // construct the SDK manager from test config is a fatal test setup
    // error, not a meaningful test outcome.
    override init() {
        let config = HaapiModelFixtures.haapiConfiguration()
        self._haapiManager = try! HaapiModelFixtures.haapiManager(configuration: config)
        self._oAuthTokenManager = HaapiModelFixtures.oAuthTokenManager(configuration: config)
        super.init()
    }

    var haapiManager: HaapiManager { _haapiManager }
    var oAuthTokenManager: OAuthTokenManager { _oAuthTokenManager }
    func close() { closeCalls += 1 }
}

private final class RealOAuthAccessor: NSObject, OAuthAccessor, @unchecked Sendable {
    let _oAuthTokenManager: OAuthTokenManager

    override init() {
        self._oAuthTokenManager = HaapiModelFixtures.oAuthTokenManager()
        super.init()
    }

    var oAuthTokenManager: OAuthTokenManager { _oAuthTokenManager }
}

/// An OAuth invoker whose DPoP lookup answers one real `Dpop` and signs with it; the token operations are
/// not exercised where it is used.
private final class SigningInvoker: OAuthTokenInvoker, @unchecked Sendable {
    private let dpop: Dpop
    private let lock = NSLock()
    private var _lookups: [String] = []
    var lookups: [String] { lock.withLock { _lookups } }

    init(dpop: Dpop) {
        self.dpop = dpop
    }

    func fetchAccessToken(authorizationCode: String, dpop: Dpop?, additionalParameters: [String: String]?) async
        -> TokenResponse { .error(StubError.notStubbed) }
    func refreshAccessToken(refreshToken: String, additionalParameters: [String: String]?) async -> TokenResponse {
        .error(StubError.notStubbed)
    }
    func revokeAccessToken(token: String) async -> TokenRevocationResponse { .error(StubError.notStubbed) }
    func revokeRefreshToken(token: String) async -> TokenRevocationResponse { .error(StubError.notStubbed) }

    func dpop(forAccessToken accessToken: String) throws -> Dpop? {
        lock.withLock { _lookups.append(accessToken) }
        return dpop
    }

    func createProof(dpop: Dpop, httpMethod: String, url: URL, nonce: String?, accessToken: String) throws -> String {
        try dpop.createProof(httpMethod: httpMethod, url: url, nonce: nonce, accessToken: accessToken)
    }
}

/// An OAuth invoker whose token requests the native SDK refuses: each answers with `refusal` in the `.error`
/// case of the response, as the native token manager reports a refused redirect.
private final class RefusingInvoker: OAuthTokenInvoker, @unchecked Sendable {
    private let refusal: NativeRefusal

    init(refusal: NativeRefusal) {
        self.refusal = refusal
    }

    func fetchAccessToken(authorizationCode: String, dpop: Dpop?, additionalParameters: [String: String]?) async
        -> TokenResponse { .error(refusal) }
    func refreshAccessToken(refreshToken: String, additionalParameters: [String: String]?) async -> TokenResponse {
        .error(refusal)
    }
    func revokeAccessToken(token: String) async -> TokenRevocationResponse { .error(refusal) }
    func revokeRefreshToken(token: String) async -> TokenRevocationResponse { .error(refusal) }
    func dpop(forAccessToken accessToken: String) throws -> Dpop? { nil }
    func createProof(dpop: Dpop, httpMethod: String, url: URL, nonce: String?, accessToken: String) throws -> String {
        throw StubError.notStubbed
    }
}

/// Recording stub for `HaapiAccessorBuilderProvider`. Defaults to throwing
/// the placeholder so happy-path setup is opt-in. Self-locking: concurrent
/// initializations call it from several tasks at once.
private final class RecordingBuilderProvider: HaapiAccessorBuilderProvider, @unchecked Sendable {
    private let lock = NSLock()
    private var _buildForHaapiCalls = 0
    private var _buildForOAuthCalls = 0
    private var _stubbedHaapiAccessors: [any HaapiAccessor] = []
    private var _stubbedHaapiAccessor: (any HaapiAccessor)?
    private var _stubbedOAuthAccessor: (any OAuthAccessor)?
    private var _stubbedError: Error? = StubError.notStubbed
    private var _onBuildForHaapi: (() -> Void)?
    private var _onBuildForOAuth: (() -> Void)?
    private var _holdNextHaapiBuild: (() async -> Void)?

    var buildForHaapiCalls: Int { lock.withLock { _buildForHaapiCalls } }
    var buildForOAuthCalls: Int { lock.withLock { _buildForOAuthCalls } }

    var stubbedHaapiAccessor: (any HaapiAccessor)? {
        get { lock.withLock { _stubbedHaapiAccessor } }
        set { lock.withLock { _stubbedHaapiAccessor = newValue } }
    }
    /// Handed out first, one per build, before ``stubbedHaapiAccessor``.
    var stubbedHaapiAccessors: [any HaapiAccessor] {
        get { lock.withLock { _stubbedHaapiAccessors } }
        set { lock.withLock { _stubbedHaapiAccessors = newValue } }
    }
    var stubbedOAuthAccessor: (any OAuthAccessor)? {
        get { lock.withLock { _stubbedOAuthAccessor } }
        set { lock.withLock { _stubbedOAuthAccessor = newValue } }
    }
    var stubbedError: Error? {
        get { lock.withLock { _stubbedError } }
        set { lock.withLock { _stubbedError = newValue } }
    }
    /// Fired at the start of `buildForHaapi`, so a test can act while the build
    /// is in flight (a teardown, say).
    var onBuildForHaapi: (() -> Void)? {
        get { lock.withLock { _onBuildForHaapi } }
        set { lock.withLock { _onBuildForHaapi = newValue } }
    }
    /// Fired at the start of `buildForOAuth`, like ``onBuildForHaapi``.
    var onBuildForOAuth: (() -> Void)? {
        get { lock.withLock { _onBuildForOAuth } }
        set { lock.withLock { _onBuildForOAuth = newValue } }
    }
    /// The next `buildForHaapi` awaits this before returning — a build held in
    /// flight while the test does something else.
    var holdNextHaapiBuild: (() async -> Void)? {
        get { lock.withLock { _holdNextHaapiBuild } }
        set { lock.withLock { _holdNextHaapiBuild = newValue } }
    }

    func buildForHaapi(configuration: RNHaapiConfigurationRecord) async throws -> any HaapiAccessor {
        let (hold, hook, queued, stubbed, error) = lock.withLock {
            _buildForHaapiCalls += 1
            let hold = _holdNextHaapiBuild
            _holdNextHaapiBuild = nil
            let queued = _stubbedHaapiAccessors.isEmpty ? nil : _stubbedHaapiAccessors.removeFirst()
            return (hold, _onBuildForHaapi, queued, _stubbedHaapiAccessor, _stubbedError)
        }
        hook?()
        if let hold { await hold() }
        if let accessor = queued ?? stubbed { return accessor }
        throw error ?? StubError.notStubbed
    }

    func buildForOAuth(configuration: RNHaapiConfigurationRecord) async throws -> any OAuthAccessor {
        let (hook, stubbed, error) = lock.withLock {
            _buildForOAuthCalls += 1
            return (_onBuildForOAuth, _stubbedOAuthAccessor, _stubbedError)
        }
        hook?()
        if let accessor = stubbed { return accessor }
        throw error ?? StubError.notStubbed
    }
}

private enum StubError: Error {
    case notStubbed
}

/// A flow invoker that only counts calls; the paired ``SeedingMapping`` decides
/// what the flow offers. Self-locking (it runs off the bridge actor).
private final class CountingFlowInvoker: HaapiFlowInvoker, @unchecked Sendable {
    private let lock = NSLock()
    private var _starts = 0
    private var _submits = 0
    var starts: Int { lock.withLock { _starts } }
    var submits: Int { lock.withLock { _submits } }

    func start() async -> HaapiResult {
        lock.withLock { _starts += 1 }
        return .error(StubError.notStubbed)
    }

    func submitForm(_ form: FormActionModel, parameters: [String: any Sendable]) async -> HaapiResult {
        lock.withLock { _submits += 1 }
        return .error(StubError.notStubbed)
    }

    func followLink(_ link: Link) async -> HaapiResult { .error(StubError.notStubbed) }
}

/// Converts every result to an empty record and reports `formActions` as what
/// the step offered, so a `start()` seeds the bridge's flow cache with them.
private final class SeedingMapping: HaapiResponseMapping, @unchecked Sendable {
    let collectedFormActionModels: [FormActionModel]
    let collectedLinks: [Link] = []

    init(formActions: [FormActionModel] = []) {
        self.collectedFormActionModels = formActions
    }

    func convert(_ result: HaapiResult) throws -> RNHaapiResponseRecord { RNHaapiResponseRecord() }
}

/// An OAuth invoker that counts refreshes and answers each with an error.
private final class CountingOAuthInvoker: OAuthTokenInvoker, @unchecked Sendable {
    private let lock = NSLock()
    private var _refreshes = 0
    var refreshes: Int { lock.withLock { _refreshes } }

    func fetchAccessToken(authorizationCode: String, dpop: Dpop?, additionalParameters: [String: String]?) async
        -> TokenResponse { .error(StubError.notStubbed) }
    func refreshAccessToken(refreshToken: String, additionalParameters: [String: String]?) async -> TokenResponse {
        lock.withLock { _refreshes += 1 }
        return .error(StubError.notStubbed)
    }
    func revokeAccessToken(token: String) async -> TokenRevocationResponse { .error(StubError.notStubbed) }
    func revokeRefreshToken(token: String) async -> TokenRevocationResponse { .error(StubError.notStubbed) }
    func dpop(forAccessToken accessToken: String) throws -> Dpop? { nil }
    func createProof(dpop: Dpop, httpMethod: String, url: URL, nonce: String?, accessToken: String) throws -> String {
        throw StubError.notStubbed
    }
}

/// Holds an async caller until `open()` — opening first lets it straight through.
private final class Gate: @unchecked Sendable {
    private let lock = NSLock()
    private var opened = false
    private var waiter: CheckedContinuation<Void, Never>?

    func wait() async {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let passThrough = lock.withLock { () -> Bool in
                if opened { return true }
                waiter = continuation
                return false
            }
            if passThrough { continuation.resume() }
        }
    }

    func open() {
        let continuation = lock.withLock { () -> CheckedContinuation<Void, Never>? in
            opened = true
            defer { waiter = nil }
            return waiter
        }
        continuation?.resume()
    }
}

// MARK: - Helpers

/// A config record for `name` — the iOS identity the store keys accessors on.
/// The recording builder ignores the rest of the record.
private func makeConfigRecord(name: String = "account-a") -> RNHaapiConfigurationRecord {
    var record = RNHaapiConfigurationRecord()
    record.iosConfig.name = name
    return record
}

/// As ``makeConfigRecord(name:)``, with the iOS token binding set — the module reads it itself.
private func makeConfigRecord(tokenBinding: RNTokenBindingConfigurationRecord) -> RNHaapiConfigurationRecord {
    var record = makeConfigRecord()
    record.iosConfig.tokenBindingConfiguration = tokenBinding
    return record
}

/// What `iOSTokenBinding({ keyPairType: CryptoKeyType.P256 })` sends.
private func boundTokenBinding() -> RNTokenBindingConfigurationRecord {
    RNTokenBindingConfigurationRecord(kind: .bound, keyPairType: .p256)
}

/// Asserts the thrown error carries a HAAPI bridge code matching `expected`.
private func assertBridgeError(_ error: Error, code expected: String, file: StaticString = #file, line: UInt = #line) {
    if let bridgeError = error as? HaapiAccessorBridgeException {
        XCTAssertEqual(bridgeError.code, expected, file: file, line: line)
    } else {
        XCTFail("Expected HaapiAccessorBridgeException with code \(expected), got \(type(of: error)): \(error)", file: file, line: line)
    }
}

// MARK: - Tests

final class IdsvrHaapiReactNativeSdkModuleTests: XCTestCase {
    private var module: IdsvrHaapiReactNativeSdkModule!
    private var store: HaapiAccessorStore!
    private var builderProvider: RecordingBuilderProvider!

    override func setUp() {
        super.setUp()
        store = HaapiAccessorStore()
        builderProvider = RecordingBuilderProvider()
        module = newModule()
        module.haapiBuildLock = AsyncLock()
    }

    override func tearDown() {
        module = nil
        store = nil
        builderProvider = nil
        super.tearDown()
    }

    /// A module wired to this test's store and builder, with the app-wide HAAPI build lock.
    private func newModule() -> IdsvrHaapiReactNativeSdkModule {
        let module = IdsvrHaapiReactNativeSdkModule(appContext: AppContext())
        module.accessorStore = store
        module.builderProvider = builderProvider
        return module
    }

    /// Opens an accessor directly in the store — for handler tests that need
    /// specific bridges, or an identity already taken, without a build.
    @discardableResult
    private func openInStore(
        _ identity: String,
        accessor: any HaapiManagerAccessor = FakeHaapiAccessor(),
        flowBridge: RNHaapiManagerBridge? = nil,
        oauthBridge: RNOAuthTokenManagerBridge = RNOAuthTokenManagerBridge(invoker: CountingOAuthInvoker())
    ) throws -> String {
        let id = try store.reserve(identity: identity)
        try store.commit(id, entry: HaapiAccessorStore.Entry(accessor: accessor, flowBridge: flowBridge, oauthBridge: oauthBridge))
        return id
    }

    /// A HAAPI entry whose flow is driven by the given invoker and mapping.
    @discardableResult
    private func openHaapiInStore(
        _ identity: String,
        invoker: CountingFlowInvoker = CountingFlowInvoker(),
        mapping: SeedingMapping = SeedingMapping(),
        oauthInvoker: CountingOAuthInvoker = CountingOAuthInvoker()
    ) throws -> String {
        try openInStore(
            identity,
            flowBridge: RNHaapiManagerBridge(invoker: invoker, mapper: mapping),
            oauthBridge: RNOAuthTokenManagerBridge(invoker: oauthInvoker)
        )
    }

    private func formRecord(href: String = "/submit", method: String = "POST") -> RNFormActionModelRecord {
        let record = RNFormActionModelRecord()
        record.href = href
        record.method = method
        return record
    }

    // MARK: Same identity is refused before anything is built (HSRN-42 order)

    func test_initializeForHaapi_whenIdentityIsHeldByAHaapiAccessor_throwsAlreadyInitialized() async throws {
        try openInStore("account-a")
        builderProvider.stubbedHaapiAccessor = FakeHaapiAccessor()

        do {
            _ = try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a"))
            XCTFail("Expected ALREADY_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.alreadyInitialized)
        }

        XCTAssertEqual(builderProvider.buildForHaapiCalls, 0,
                       "a refused init must be refused before any native accessor is built")
    }

    func test_initializeForOAuth_whenIdentityIsHeldByAnOAuthAccessor_throwsAlreadyInitialized() async throws {
        try openInStore("account-a", accessor: FakeOAuthAccessor())
        builderProvider.stubbedOAuthAccessor = FakeOAuthAccessor()

        do {
            _ = try await module.handleInitializeForOAuth(makeConfigRecord(name: "account-a"))
            XCTFail("Expected ALREADY_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.alreadyInitialized)
        }

        XCTAssertEqual(builderProvider.buildForOAuthCalls, 0,
                       "a refused init must be refused before any native accessor is built")
    }

    func test_initializeForOAuth_whenIdentityIsHeldByAHaapiAccessor_throwsAlreadyInitialized() async throws {
        try openInStore("account-a")
        builderProvider.stubbedOAuthAccessor = FakeOAuthAccessor()

        do {
            _ = try await module.handleInitializeForOAuth(makeConfigRecord(name: "account-a"))
            XCTFail("Expected ALREADY_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.alreadyInitialized)
        }

        XCTAssertEqual(builderProvider.buildForOAuthCalls, 0,
                       "a refused init must be refused before any native accessor is built")
    }

    func test_initializeForHaapi_whenIdentityIsHeldByAnOAuthAccessor_throwsAlreadyInitialized() async throws {
        try openInStore("account-a", accessor: FakeOAuthAccessor())
        builderProvider.stubbedHaapiAccessor = FakeHaapiAccessor()

        do {
            _ = try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a"))
            XCTFail("Expected ALREADY_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.alreadyInitialized)
        }

        XCTAssertEqual(builderProvider.buildForHaapiCalls, 0,
                       "a refused init must be refused before any native accessor is built")
    }

    // MARK: - Reservation ordering (HSRN-42)

    /// A failed build must hand its identity back, so the next initialization
    /// with it is not refused against a reservation nobody owns any more.
    func test_initializeForHaapi_afterBuildFailure_canInitializeAgain() async throws {
        builderProvider.stubbedError = StubError.notStubbed
        do {
            _ = try await module.handleInitializeForHaapi(makeConfigRecord())
            XCTFail("expected the stubbed build failure to propagate")
        } catch {
            // Expected: the *build* failed. The identity is what must stay free.
        }

        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedError = nil

        let id = try await module.handleInitializeForHaapi(makeConfigRecord())

        XCTAssertNoThrow(try store.requireHaapi(id), "a failed build must not block its identity")
    }

    /// A teardown while a build is in flight drops its reservation: the JS
    /// context that asked is gone, so what the build made is closed, not kept
    /// open with no owner.
    func test_initializeForHaapi_whenTornDownDuringBuild_closesWhatItBuilt() async throws {
        let store = self.store!
        // Real managers: the module builds the accessor's bridges before it tries to commit.
        let built = RealHaapiAccessor()
        builderProvider.stubbedHaapiAccessor = built
        builderProvider.stubbedError = nil
        builderProvider.onBuildForHaapi = { store.clear() }

        do {
            _ = try await module.handleInitializeForHaapi(makeConfigRecord())
            XCTFail("Expected NOT_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.notInitialized)
        }

        XCTAssertEqual(built.closeCalls, 1, "the accessor built after the teardown must be closed, not leaked")
        XCTAssertNoThrow(try store.reserve(identity: "account-a"), "nothing was stored for its identity")
    }

    /// The same for an OAuth-only init, which has no `close()` to call: it
    /// rejects, and nothing is stored for its identity.
    func test_initializeForOAuth_whenTornDownDuringBuild_rejectsAndStoresNothing() async throws {
        let store = self.store!
        // A real manager: the module builds the accessor's OAuth bridge before it tries to commit.
        builderProvider.stubbedOAuthAccessor = RealOAuthAccessor()
        builderProvider.stubbedError = nil
        builderProvider.onBuildForOAuth = { store.clear() }

        do {
            _ = try await module.handleInitializeForOAuth(makeConfigRecord())
            XCTFail("Expected NOT_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.notInitialized)
        }

        XCTAssertNoThrow(try store.reserve(identity: "account-a"), "nothing was stored for its identity")
    }

    // MARK: - Unknown ids

    func test_everyHandler_withAnUnknownId_throwsNotInitialized() async throws {
        let unknown = "never-issued"
        let calls: [(String, () async throws -> Void)] = [
            ("start", { _ = try await self.module.handleStart(accessorId: unknown) }),
            ("submitForm", { _ = try await self.module.handleSubmitForm(accessorId: unknown, self.formRecord(), parameters: [:]) }),
            ("followLink", { _ = try await self.module.handleFollowLink(accessorId: unknown, RNLinkRecord()) }),
            ("fetch", { _ = try await self.module.handleOAuthFetchAccessToken(accessorId: unknown, authorizationCode: "abc", additionalParameters: nil) }),
            ("refresh", { _ = try await self.module.handleOAuthRefreshAccessToken(accessorId: unknown, refreshToken: "rt", additionalParameters: nil) }),
            ("revokeAccess", { try await self.module.handleOAuthRevokeAccessToken(accessorId: unknown, token: "tok") }),
            ("revokeRefresh", { try await self.module.handleOAuthRevokeRefreshToken(accessorId: unknown, token: "tok") }),
            ("dpopProof", {
                _ = try await self.module.handleOAuthCreateDpopProof(
                    accessorId: unknown, accessToken: "at", httpMethod: "GET", url: "https://api.example.com/orders", nonce: nil
                )
            }),
        ]
        for (name, call) in calls {
            do {
                try await call()
                XCTFail("\(name): expected NOT_INITIALIZED, got success.")
            } catch {
                assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.notInitialized)
            }
        }
    }

    // Flow calls with an OAuth-only accessor's id → WRONG_KIND (codes stay distinct).
    func test_flowCalls_withAnOAuthOnlyAccessorsId_throwWrongKind() async throws {
        let id = try openInStore("account-a", accessor: FakeOAuthAccessor())

        for call in [
            { _ = try await self.module.handleStart(accessorId: id) },
            { _ = try await self.module.handleSubmitForm(accessorId: id, self.formRecord(), parameters: [:]) },
        ] as [() async throws -> Void] {
            do {
                try await call()
                XCTFail("Expected WRONG_KIND, got success.")
            } catch {
                assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.wrongKind)
            }
        }
    }

    // MARK: - Several accessors

    func test_initializeForHaapi_withDistinctNames_opensTwoAccessorsWithDistinctIds() async throws {
        builderProvider.stubbedHaapiAccessors = [RealHaapiAccessor(), RealHaapiAccessor()]
        builderProvider.stubbedError = nil

        let first = try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a"))
        let second = try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-b"))

        XCTAssertNotEqual(first, second)
        XCTAssertFalse(try store.requireHaapi(first) === store.requireHaapi(second), "each accessor has its own flow bridge")
        XCTAssertFalse(try store.requireOAuth(first) === store.requireOAuth(second), "each accessor has its own OAuth bridge")
        XCTAssertEqual(builderProvider.buildForHaapiCalls, 2)
    }

    func test_flowCalls_interleavedOnTwoAccessors_reachEachAccessorsOwnInvoker() async throws {
        let action = try HaapiModelFixtures.formActionModel(href: "/submit", method: "POST")
        let firstInvoker = CountingFlowInvoker()
        let secondInvoker = CountingFlowInvoker()
        let first = try openHaapiInStore("account-a", invoker: firstInvoker, mapping: SeedingMapping(formActions: [action]))
        let second = try openHaapiInStore("account-b", invoker: secondInvoker, mapping: SeedingMapping(formActions: [action]))

        _ = try await module.handleStart(accessorId: first)
        _ = try await module.handleStart(accessorId: second)
        _ = try await module.handleSubmitForm(accessorId: first, formRecord(), parameters: [:])
        _ = try await module.handleSubmitForm(accessorId: second, formRecord(), parameters: [:])
        _ = try await module.handleSubmitForm(accessorId: first, formRecord(), parameters: [:])

        XCTAssertEqual(firstInvoker.starts, 1)
        XCTAssertEqual(secondInvoker.starts, 1)
        XCTAssertEqual(firstInvoker.submits, 2)
        XCTAssertEqual(secondInvoker.submits, 1)
    }

    /// Each accessor keeps its own flow cache: an action one flow offered is
    /// unknown to another, and the refusal leaves the first flow untouched.
    func test_aFormActionFromOneFlow_isACacheMissOnAnother() async throws {
        let action = try HaapiModelFixtures.formActionModel(href: "/submit", method: "POST")
        let firstInvoker = CountingFlowInvoker()
        let secondInvoker = CountingFlowInvoker()
        let first = try openHaapiInStore("account-a", invoker: firstInvoker, mapping: SeedingMapping(formActions: [action]))
        let second = try openHaapiInStore("account-b", invoker: secondInvoker)
        _ = try await module.handleStart(accessorId: first)
        _ = try await module.handleStart(accessorId: second)

        do {
            _ = try await module.handleSubmitForm(accessorId: second, formRecord(), parameters: [:])
            XCTFail("Expected FLOW_CACHE_MISS, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.flowCacheMiss)
        }
        _ = try await module.handleSubmitForm(accessorId: first, formRecord(), parameters: [:])

        XCTAssertEqual(secondInvoker.submits, 0)
        XCTAssertEqual(firstInvoker.submits, 1)
    }

    func test_tokenCalls_onAnOAuthAccessorBesideAHaapiAccessor_reachEachAccessorsOwnInvoker() async throws {
        let haapiInvoker = CountingOAuthInvoker()
        let oauthInvoker = CountingOAuthInvoker()
        let haapi = try openHaapiInStore("account-a", oauthInvoker: haapiInvoker)
        let oauth = try openInStore(
            "account-b",
            accessor: FakeOAuthAccessor(),
            oauthBridge: RNOAuthTokenManagerBridge(invoker: oauthInvoker)
        )

        _ = try? await module.handleOAuthRefreshAccessToken(accessorId: oauth, refreshToken: "stored-rt", additionalParameters: nil)
        _ = try? await module.handleOAuthRefreshAccessToken(accessorId: oauth, refreshToken: "stored-rt", additionalParameters: nil)
        _ = try? await module.handleOAuthRefreshAccessToken(accessorId: haapi, refreshToken: "fresh-rt", additionalParameters: nil)

        XCTAssertEqual(oauthInvoker.refreshes, 2)
        XCTAssertEqual(haapiInvoker.refreshes, 1)
    }

    /// The native SDK runs one attestation check at a time, app-wide, so HAAPI
    /// accessors are built one at a time: B's build starts only once A's has
    /// ended, and then both are open.
    func test_initializeForHaapi_forAnotherIdentity_buildsOnlyAfterABuildInFlightEnds() async throws {
        builderProvider.stubbedError = nil
        builderProvider.stubbedHaapiAccessors = [RealHaapiAccessor(), RealHaapiAccessor()]
        let held = expectation(description: "A's build is in flight")
        let release = Gate()
        builderProvider.holdNextHaapiBuild = {
            held.fulfill()
            await release.wait()
        }
        let module = self.module!

        let first = Task { try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a")) }
        await fulfillment(of: [held], timeout: 5)
        let secondBuilds = expectation(description: "B builds while A's build runs")
        secondBuilds.isInverted = true
        builderProvider.onBuildForHaapi = { secondBuilds.fulfill() }
        let second = Task { try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-b")) }
        await fulfillment(of: [secondBuilds], timeout: 0.5)
        builderProvider.onBuildForHaapi = nil

        release.open()
        let firstId = try await first.value
        let secondId = try await second.value
        XCTAssertNoThrow(try store.requireHaapi(firstId))
        XCTAssertNoThrow(try store.requireHaapi(secondId))
        XCTAssertEqual(builderProvider.buildForHaapiCalls, 2)
    }

    /// A build that fails still lets the initialization waiting behind it build.
    func test_initializeForHaapi_waitingBehindABuildThatFails_stillOpens() async throws {
        builderProvider.stubbedError = StubError.notStubbed
        let held = expectation(description: "A's build is in flight")
        let release = Gate()
        builderProvider.holdNextHaapiBuild = {
            held.fulfill()
            await release.wait()
        }
        let module = self.module!

        let first = Task { try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a")) }
        await fulfillment(of: [held], timeout: 5)
        // A read its (failing) stub when its build started; B's build reads these.
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedError = nil
        let secondBuilds = expectation(description: "B builds while A's build runs")
        secondBuilds.isInverted = true
        builderProvider.onBuildForHaapi = { secondBuilds.fulfill() }
        let secondOpens = expectation(description: "B opens")
        let second = Task {
            defer { secondOpens.fulfill() }
            return try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-b"))
        }
        await fulfillment(of: [secondBuilds], timeout: 0.5)
        builderProvider.onBuildForHaapi = nil
        release.open()

        // XCTWaiter, not fulfillment(of:): a lock A's failure never released
        // must fail this test, not leave `second.value` awaited forever.
        let waited = await XCTWaiter().fulfillment(of: [secondOpens], timeout: 5)
        guard waited == .completed else { return XCTFail("B still waits after A's build failed") }
        let firstResult = await first.result
        XCTAssertThrowsError(try firstResult.get())
        let secondId = try await second.value
        XCTAssertNoThrow(try store.requireHaapi(secondId))
    }

    /// The wait is app-wide, like the native check: an init in a reloaded JS
    /// context (a new module instance) waits for a build the old context still runs.
    func test_initializeForHaapi_onAnotherModuleInstance_waitsForABuildInFlight() async throws {
        builderProvider.stubbedError = nil
        builderProvider.stubbedHaapiAccessors = [RealHaapiAccessor(), RealHaapiAccessor()]
        let held = expectation(description: "the old context's build is in flight")
        let release = Gate()
        builderProvider.holdNextHaapiBuild = {
            held.fulfill()
            await release.wait()
        }
        let old = newModule()
        let reloaded = newModule()

        let first = Task { try await old.handleInitializeForHaapi(makeConfigRecord(name: "account-a")) }
        await fulfillment(of: [held], timeout: 5)
        let secondBuilds = expectation(description: "the reloaded context builds while the old one's build runs")
        secondBuilds.isInverted = true
        builderProvider.onBuildForHaapi = { secondBuilds.fulfill() }
        let second = Task { try await reloaded.handleInitializeForHaapi(makeConfigRecord(name: "account-b")) }
        await fulfillment(of: [secondBuilds], timeout: 0.5)
        builderProvider.onBuildForHaapi = nil

        release.open()
        _ = try await first.value
        _ = try await second.value
        XCTAssertEqual(builderProvider.buildForHaapiCalls, 2)
    }

    /// OAuth-only accessors run no attestation check, so their initialization
    /// does not wait for a HAAPI build.
    func test_initializeForOAuth_completesWhileAHaapiBuildIsInFlight() async throws {
        builderProvider.stubbedError = nil
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedOAuthAccessor = RealOAuthAccessor()
        let held = expectation(description: "A's build is in flight")
        let release = Gate()
        builderProvider.holdNextHaapiBuild = {
            held.fulfill()
            await release.wait()
        }
        let module = self.module!

        let first = Task { try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a")) }
        await fulfillment(of: [held], timeout: 5)
        let oauth = try await module.handleInitializeForOAuth(makeConfigRecord(name: "account-b"))
        XCTAssertNoThrow(try store.requireOAuth(oauth), "the OAuth-only accessor is open while A still builds")

        release.open()
        let firstId = try await first.value
        XCTAssertNoThrow(try store.requireHaapi(firstId))
    }

    // MARK: - DPoP proof and token binding wiring

    // The native lookup itself reads the keychain, which this test bundle has no entitlement for
    // (errSecMissingEntitlement); the E2E `dpop-proof-*` scenarios cover it in the entitled app.
    func test_oauthCreateDpopProof_signsThroughTheAccessorsOAuthBridge() async throws {
        let invoker = SigningInvoker(dpop: try HaapiModelFixtures.dpop())
        let id = try openInStore(
            "account-a",
            accessor: RealOAuthAccessor(),
            oauthBridge: RNOAuthTokenManagerBridge(invoker: invoker, isTokenBound: true)
        )

        let proof = try await module.handleOAuthCreateDpopProof(
            accessorId: id,
            accessToken: "at-1",
            httpMethod: "GET",
            url: "https://api.example.com/orders",
            nonce: nil
        )

        XCTAssertEqual(try XCTUnwrap(proof).split(separator: ".").count, 3, "a compact JWS")
        XCTAssertEqual(invoker.lookups, ["at-1"])
    }

    // The token endpoint answers a refresh with a 302: the app gets the code a flow call gets for it, which
    // the Android bridge also gives (RNOAuthTokenManagerBridgeTest).
    func test_oauthRefreshAccessToken_answeredWithARedirect_reachesTheAppAsRedirectRefused() async throws {
        let id = try openInStore(
            "account-a",
            accessor: RealOAuthAccessor(),
            oauthBridge: RNOAuthTokenManagerBridge(
                invoker: RefusingInvoker(refusal: NativeRefusal.redirectRefused(statusCode: 302))
            )
        )

        do {
            _ = try await module.handleOAuthRefreshAccessToken(
                accessorId: id,
                refreshToken: "rt",
                additionalParameters: nil
            )
            XCTFail("Expected the refresh to fail.")
        } catch {
            assertBridgeError(error, code: "HAAPI_REDIRECT_REFUSED")
            let text = try XCTUnwrap(error as? HaapiAccessorBridgeException).description
            let prefix = "HAAPI_ERROR_V1::"
            XCTAssertTrue(text.hasPrefix(prefix))
            let data = try XCTUnwrap(String(text.dropFirst(prefix.count)).data(using: .utf8))
            let envelope = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
            XCTAssertEqual(envelope["code"] as? String, "HAAPI_REDIRECT_REFUSED")
            XCTAssertEqual(envelope["category"] as? String, "networking")
            XCTAssertEqual((envelope["recovery"] as? [String: Any])?["kind"] as? String, "unrecoverable")
            XCTAssertEqual(envelope["cause"] as? String, "HTTP 302 redirect refused: the SDK does not follow redirects.")
        }
    }

    // The revocation endpoint answers with a 307 when the app signs out: the app gets the code a refresh gets for
    // it, which the Android bridge also gives (RNOAuthTokenManagerBridgeTest).
    func test_oauthRevokeRefreshToken_answeredWithARedirect_reachesTheAppAsRedirectRefused() async throws {
        let id = try openInStore(
            "account-a",
            accessor: RealOAuthAccessor(),
            oauthBridge: RNOAuthTokenManagerBridge(
                invoker: RefusingInvoker(refusal: NativeRefusal.redirectRefused(statusCode: 307))
            )
        )

        do {
            try await module.handleOAuthRevokeRefreshToken(accessorId: id, token: "rt")
            XCTFail("Expected the revocation to fail.")
        } catch {
            assertBridgeError(error, code: "HAAPI_REDIRECT_REFUSED")
            let text = try XCTUnwrap(error as? HaapiAccessorBridgeException).description
            let data = try XCTUnwrap(String(text.dropFirst("HAAPI_ERROR_V1::".count)).data(using: .utf8))
            let envelope = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
            XCTAssertEqual(envelope["category"] as? String, "networking")
            XCTAssertEqual((envelope["recovery"] as? [String: Any])?["kind"] as? String, "unrecoverable")
            XCTAssertEqual(envelope["cause"] as? String, "HTTP 307 redirect refused: the SDK does not follow redirects.")
        }
    }

    // The OAuth bridge answers no proof for an accessor without token binding (its own tests); these pin
    // that both init paths hand it the binding the app configured.
    func test_initializeForHaapi_withoutTokenBinding_wiresAnUnboundOAuthBridge() async throws {
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedError = nil

        let id = try await module.handleInitializeForHaapi(makeConfigRecord(tokenBinding: RNTokenBindingConfigurationRecord(kind: .unbound)))

        XCTAssertEqual(try store.requireOAuth(id).isTokenBound, false)
    }

    func test_initializeForHaapi_withTokenBinding_wiresABoundOAuthBridge() async throws {
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedError = nil

        let id = try await module.handleInitializeForHaapi(makeConfigRecord(tokenBinding: boundTokenBinding()))

        XCTAssertEqual(try store.requireOAuth(id).isTokenBound, true)
    }

    func test_initializeForOAuth_withoutTokenBinding_wiresAnUnboundOAuthBridge() async throws {
        builderProvider.stubbedOAuthAccessor = RealOAuthAccessor()
        builderProvider.stubbedError = nil

        let id = try await module.handleInitializeForOAuth(makeConfigRecord(tokenBinding: RNTokenBindingConfigurationRecord(kind: .unbound)))

        XCTAssertEqual(try store.requireOAuth(id).isTokenBound, false)
    }

    func test_initializeForOAuth_withTokenBinding_wiresABoundOAuthBridge() async throws {
        builderProvider.stubbedOAuthAccessor = RealOAuthAccessor()
        builderProvider.stubbedError = nil

        let id = try await module.handleInitializeForOAuth(makeConfigRecord(tokenBinding: boundTokenBinding()))

        XCTAssertEqual(try store.requireOAuth(id).isTokenBound, true)
    }

    // The OAuth-only path reads the binding too, so a binding it can't convert must fail like the HAAPI
    // path: an invalid configuration, nothing built, and the identity free for the next attempt.
    func test_initializeForOAuth_withAnInvalidTokenBinding_failsAndFreesTheIdentity() async throws {
        builderProvider.stubbedOAuthAccessor = RealOAuthAccessor()
        builderProvider.stubbedError = nil

        do {
            _ = try await module.handleInitializeForOAuth(makeConfigRecord(tokenBinding: RNTokenBindingConfigurationRecord(kind: .bound)))
            XCTFail("expected HAAPI_INVALID_CONFIGURATION")
        } catch {
            assertBridgeError(error, code: "HAAPI_INVALID_CONFIGURATION")
        }
        XCTAssertEqual(builderProvider.buildForOAuthCalls, 0, "nothing is built for a configuration that is refused")

        let id = try await module.handleInitializeForOAuth(makeConfigRecord(tokenBinding: boundTokenBinding()))
        XCTAssertEqual(try store.requireOAuth(id).isTokenBound, true)
    }

    // MARK: - close

    func test_close_withAnUnknownId_isANoOp() throws {
        let id = try openInStore("account-a")

        module.handleClose(accessorId: "never-issued")

        XCTAssertNoThrow(try store.requireOAuth(id), "closing an unknown id leaves open accessors alone")
    }

    func test_close_ofAnOAuthOnlyAccessor_freesItsIdentity() throws {
        let id = try openInStore("account-a", accessor: FakeOAuthAccessor())

        module.handleClose(accessorId: id)

        XCTAssertNoThrow(try store.reserve(identity: "account-a"))
    }

    func test_close_ofAHaapiAccessor_closesItAndFreesItsIdentity() throws {
        let fake = FakeHaapiAccessor()
        let id = try openInStore("account-a", accessor: fake)

        module.handleClose(accessorId: id)

        XCTAssertEqual(fake.closeCalls, 1)
        XCTAssertNoThrow(try store.reserve(identity: "account-a"))
    }

    // MARK: - Same identity: refusal details

    /// The refusal JavaScript receives, decoded from the envelope.
    private func decodedEnvelope(of error: Error, file: StaticString = #filePath, line: UInt = #line) throws -> [String: Any] {
        let text = try XCTUnwrap(error as? HaapiAccessorBridgeException, file: file, line: line).description
        let prefix = "HAAPI_ERROR_V1::"
        XCTAssertTrue(text.hasPrefix(prefix), file: file, line: line)
        let data = try XCTUnwrap(String(text.dropFirst(prefix.count)).data(using: .utf8), file: file, line: line)
        return try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any], file: file, line: line)
    }

    /// The same text on both platforms, naming the rule but never the identity an app chose — it may be an
    /// account identifier.
    func test_aSameIdentityRefusal_explainsTheRuleWithoutNamingTheIdentity() async throws {
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedError = nil
        _ = try await module.handleInitializeForHaapi(makeConfigRecord(name: "user@example.com"))

        do {
            _ = try await module.handleInitializeForOAuth(makeConfigRecord(name: "user@example.com"))
            XCTFail("Expected ALREADY_INITIALIZED, got success.")
        } catch {
            let envelope = try decodedEnvelope(of: error)
            let recovery = try XCTUnwrap(envelope["recovery"] as? [String: Any])
            let action = try XCTUnwrap(recovery["action"] as? [String: Any])
            XCTAssertEqual(envelope["code"] as? String, "HAAPI_ACCESSOR_ALREADY_INITIALIZED")
            XCTAssertEqual(envelope["category"] as? String, "bridge")
            XCTAssertEqual(
                envelope["errorDescription"] as? String,
                "An accessor with this identity is already open. Close it first, or give the new accessor its own "
                    + "identity (iOS name, Android keyStoreAlias)."
            )
            XCTAssertEqual(recovery["kind"] as? String, "unrecoverable")
            XCTAssertEqual(action["kind"] as? String, "modifyConfiguration")
            XCTAssertEqual(
                action["reason"] as? String,
                "Close the open accessor with this identity, or use a different iOS name / Android keyStoreAlias."
            )
            XCTAssertFalse(String(describing: envelope).contains("user@example.com"))
        }
        XCTAssertEqual(builderProvider.buildForOAuthCalls, 0)
    }

    func test_aCallForAnIdThatIsNotOpen_explainsThatNoAccessorIsOpenForIt() async throws {
        do {
            _ = try await module.handleStart(accessorId: "never-issued")
            XCTFail("Expected NOT_INITIALIZED, got success.")
        } catch {
            let envelope = try decodedEnvelope(of: error)
            let recovery = try XCTUnwrap(envelope["recovery"] as? [String: Any])
            let action = try XCTUnwrap(recovery["action"] as? [String: Any])
            XCTAssertEqual(envelope["code"] as? String, "HAAPI_ACCESSOR_NOT_INITIALIZED")
            XCTAssertEqual(
                envelope["errorDescription"] as? String,
                "No open accessor for this call. Call initializeForHaapi() or initializeForOAuth()."
            )
            XCTAssertEqual(recovery["kind"] as? String, "unrecoverable")
            XCTAssertEqual(action["kind"] as? String, "modifyConfiguration")
            XCTAssertEqual(action["reason"] as? String, "Call initializeForHaapi() or initializeForOAuth() first.")
        }
    }

    func test_aFlowCallOnAnOAuthOnlyAccessor_saysTheAccessorIsOAuthOnly() async throws {
        let id = try openInStore("account-a", accessor: FakeOAuthAccessor())

        do {
            _ = try await module.handleStart(accessorId: id)
            XCTFail("Expected WRONG_KIND, got success.")
        } catch {
            let envelope = try decodedEnvelope(of: error)
            let recovery = try XCTUnwrap(envelope["recovery"] as? [String: Any])
            let action = try XCTUnwrap(recovery["action"] as? [String: Any])
            XCTAssertEqual(envelope["code"] as? String, "HAAPI_ACCESSOR_WRONG_KIND")
            XCTAssertEqual(
                envelope["errorDescription"] as? String,
                "This accessor is OAuth-only. Use an accessor from initializeForHaapi() for flow methods."
            )
            XCTAssertEqual(recovery["kind"] as? String, "unrecoverable")
            XCTAssertEqual(action["kind"] as? String, "modifyConfiguration")
            XCTAssertEqual(action["reason"] as? String, "Use an accessor from initializeForHaapi() for flow methods.")
        }
    }

    /// While the first build for an identity is still running, a second initialization with it is refused
    /// at once, without a second build.
    func test_initializeForHaapi_withAnIdentityStillBeingBuilt_isRefusedWithoutBuilding() async throws {
        builderProvider.stubbedError = nil
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        let held = expectation(description: "the first build is in flight")
        let release = Gate()
        builderProvider.holdNextHaapiBuild = {
            held.fulfill()
            await release.wait()
        }
        let module = self.module!

        let first = Task { try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a")) }
        await fulfillment(of: [held], timeout: 5)
        do {
            _ = try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a"))
            XCTFail("Expected ALREADY_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.alreadyInitialized)
        }
        XCTAssertEqual(builderProvider.buildForHaapiCalls, 1, "the refused init built nothing")

        release.open()
        let firstId = try await first.value
        XCTAssertNoThrow(try store.requireHaapi(firstId))
    }

    /// One identity's failing build frees that identity and leaves the other accessors alone.
    func test_aFailedBuild_freesItsIdentityAndLeavesOtherAccessorsOpen() async throws {
        let other = try openInStore("account-b")
        builderProvider.stubbedError = StubError.notStubbed

        do {
            _ = try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a"))
            XCTFail("expected the stubbed build failure to propagate")
        } catch {}

        XCTAssertNoThrow(try store.requireOAuth(other))
        builderProvider.stubbedError = nil
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        let id = try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a"))
        XCTAssertNoThrow(try store.requireHaapi(id))
    }

    // MARK: - Closing one of several accessors

    /// A HAAPI entry whose closes are counted, with a flow offering the submit action.
    private func openCountedHaapi(
        _ identity: String,
        accessor: FakeHaapiAccessor,
        invoker: CountingFlowInvoker,
        oauthInvoker: CountingOAuthInvoker = CountingOAuthInvoker()
    ) throws -> String {
        let action = try HaapiModelFixtures.formActionModel(href: "/submit", method: "POST")
        return try openInStore(
            identity,
            accessor: accessor,
            flowBridge: RNHaapiManagerBridge(invoker: invoker, mapper: SeedingMapping(formActions: [action])),
            oauthBridge: RNOAuthTokenManagerBridge(invoker: oauthInvoker)
        )
    }

    func test_close_ofOneAccessor_leavesTheOtherWorkingAndClosesOnlyTheFirst() async throws {
        let firstAccessor = FakeHaapiAccessor()
        let secondAccessor = FakeHaapiAccessor()
        let secondInvoker = CountingFlowInvoker()
        let secondOAuthInvoker = CountingOAuthInvoker()
        let first = try openCountedHaapi("account-a", accessor: firstAccessor, invoker: CountingFlowInvoker())
        let second = try openCountedHaapi(
            "account-b", accessor: secondAccessor, invoker: secondInvoker, oauthInvoker: secondOAuthInvoker
        )
        _ = try await module.handleStart(accessorId: second)

        module.handleClose(accessorId: first)

        XCTAssertEqual(firstAccessor.closeCalls, 1)
        XCTAssertEqual(secondAccessor.closeCalls, 0)
        _ = try await module.handleSubmitForm(accessorId: second, formRecord(), parameters: [:])
        _ = try? await module.handleOAuthRefreshAccessToken(accessorId: second, refreshToken: "rt-b", additionalParameters: nil)
        XCTAssertEqual(secondInvoker.submits, 1, "the other accessor's flow, cache included, is untouched")
        XCTAssertEqual(secondOAuthInvoker.refreshes, 1)
    }

    func test_aClosedAccessorsId_isRefusedWithNotInitialized() async throws {
        let first = try openCountedHaapi("account-a", accessor: FakeHaapiAccessor(), invoker: CountingFlowInvoker())
        module.handleClose(accessorId: first)

        do {
            _ = try await module.handleStart(accessorId: first)
            XCTFail("Expected NOT_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.notInitialized)
        }
    }

    /// A late call carrying a closed accessor's id never reaches the accessor
    /// opened afterwards with the same identity.
    func test_aStaleId_afterItsIdentityIsReopened_neverReachesTheNewAccessor() async throws {
        let oldId = try openCountedHaapi("account-a", accessor: FakeHaapiAccessor(), invoker: CountingFlowInvoker())
        module.handleClose(accessorId: oldId)
        let newInvoker = CountingFlowInvoker()
        let newId = try openCountedHaapi("account-a", accessor: FakeHaapiAccessor(), invoker: newInvoker)

        do {
            _ = try await module.handleStart(accessorId: oldId)
            XCTFail("Expected NOT_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.notInitialized)
        }

        XCTAssertNotEqual(newId, oldId)
        XCTAssertEqual(newInvoker.starts, 0)
    }

    func test_closingTheSameAccessorTwice_closesItOnce() throws {
        let accessor = FakeHaapiAccessor()
        let id = try openCountedHaapi("account-a", accessor: accessor, invoker: CountingFlowInvoker())

        module.handleClose(accessorId: id)
        module.handleClose(accessorId: id)

        XCTAssertEqual(accessor.closeCalls, 1)
    }

    /// Closing another accessor does not disturb an initialization in flight.
    func test_close_ofAnotherAccessor_whileABuildIsInFlight_letsThatInitComplete() async throws {
        let other = try openCountedHaapi("account-b", accessor: FakeHaapiAccessor(), invoker: CountingFlowInvoker())
        builderProvider.stubbedError = nil
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        let held = expectation(description: "A's build is in flight")
        let release = Gate()
        builderProvider.holdNextHaapiBuild = {
            held.fulfill()
            await release.wait()
        }
        let module = self.module!

        let first = Task { try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a")) }
        await fulfillment(of: [held], timeout: 5)
        module.handleClose(accessorId: other)
        release.open()

        let firstId = try await first.value
        XCTAssertNoThrow(try store.requireHaapi(firstId))
    }

    func test_closeAll_closesEveryAccessorAndFreesEveryIdentity() throws {
        let firstAccessor = FakeHaapiAccessor()
        let secondAccessor = FakeHaapiAccessor()
        let first = try openCountedHaapi("account-a", accessor: firstAccessor, invoker: CountingFlowInvoker())
        let second = try openCountedHaapi("account-b", accessor: secondAccessor, invoker: CountingFlowInvoker())
        let oauth = try openInStore("account-c", accessor: FakeOAuthAccessor())

        module.handleCloseAll()

        XCTAssertEqual(firstAccessor.closeCalls, 1)
        XCTAssertEqual(secondAccessor.closeCalls, 1)
        for id in [first, second, oauth] {
            XCTAssertThrowsError(try store.requireOAuth(id))
        }
        for identity in ["account-a", "account-b", "account-c"] {
            XCTAssertNoThrow(try store.reserve(identity: identity))
        }
    }

    /// The JS context goes away while a build is in flight: what it built is
    /// closed, nothing is stored, and the identity is free for the next context.
    func test_closeAll_whileABuildIsInFlight_closesWhatTheBuildMade() async throws {
        let built = RealHaapiAccessor()
        builderProvider.stubbedError = nil
        builderProvider.stubbedHaapiAccessor = built
        let module = self.module!
        builderProvider.onBuildForHaapi = { module.handleCloseAll() }

        do {
            _ = try await module.handleInitializeForHaapi(makeConfigRecord())
            XCTFail("Expected NOT_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.notInitialized)
        }

        XCTAssertEqual(built.closeCalls, 1)
        XCTAssertNoThrow(try store.reserve(identity: "account-a"))
    }

    /// The JS context goes away while an init waits for another's build: once
    /// that build ends, the waiting init fails without building, so a reloaded
    /// context's first init doesn't wait behind a build nobody can use.
    func test_closeAll_whileAnInitWaitsForABuild_failsItWithoutBuilding() async throws {
        builderProvider.stubbedError = nil
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        let held = expectation(description: "A's build is in flight")
        let release = Gate()
        builderProvider.holdNextHaapiBuild = {
            held.fulfill()
            await release.wait()
        }
        let module = self.module!

        let first = Task { try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-a")) }
        await fulfillment(of: [held], timeout: 5)
        let secondBuilds = expectation(description: "B builds while A's build runs")
        secondBuilds.isInverted = true
        builderProvider.onBuildForHaapi = { secondBuilds.fulfill() }
        let secondEnds = expectation(description: "B's init ends")
        let second = Task {
            defer { secondEnds.fulfill() }
            return try await module.handleInitializeForHaapi(makeConfigRecord(name: "account-b"))
        }
        await fulfillment(of: [secondBuilds], timeout: 0.5)
        builderProvider.onBuildForHaapi = nil

        module.handleCloseAll()
        release.open()

        let waited = await XCTWaiter().fulfillment(of: [secondEnds], timeout: 5)
        guard waited == .completed else { return XCTFail("B still waits after A's build ended") }
        _ = await first.result
        let secondResult = await second.result
        XCTAssertThrowsError(try secondResult.get()) { error in
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.notInitialized)
        }
        XCTAssertEqual(builderProvider.buildForHaapiCalls, 1, "only A built")
    }

    // MARK: Lifecycle — cases needing a fully-wired bridge

    // `HaapiModelFixtures` provides a real `HaapiManager` + `OAuthTokenManager`, wrapped in
    // `RealHaapiAccessor`, so the production bridge constructors have non-fatal getters to read.
    func test_initializeForHaapi_happy() async throws {
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedError = nil

        let id = try await module.handleInitializeForHaapi(makeConfigRecord())

        XCTAssertEqual(builderProvider.buildForHaapiCalls, 1)
        XCTAssertNoThrow(try store.requireHaapi(id), "happy init wires the HAAPI manager bridge")
        XCTAssertNoThrow(try store.requireOAuth(id), "happy init wires the OAuth token manager bridge too")
        do {
            _ = try await module.handleInitializeForHaapi(makeConfigRecord())
            XCTFail("expected re-init of the same identity to throw HAAPI_ACCESSOR_ALREADY_INITIALIZED")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.alreadyInitialized)
        }
        XCTAssertEqual(builderProvider.buildForHaapiCalls, 1,
                       "the refused re-init must not have built a second accessor")
    }

    func test_initializeForOAuth_happy() async throws {
        builderProvider.stubbedOAuthAccessor = RealOAuthAccessor()
        builderProvider.stubbedError = nil

        let id = try await module.handleInitializeForOAuth(makeConfigRecord())

        XCTAssertEqual(builderProvider.buildForOAuthCalls, 1)
        XCTAssertNoThrow(try store.requireOAuth(id), "OAuth-only init wires the OAuth bridge")
        do {
            _ = try await module.handleStart(accessorId: id)
            XCTFail("expected handleStart on OAuth-only init to throw HAAPI_ACCESSOR_WRONG_KIND")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.wrongKind)
        }
    }

    func test_lifecycle_haapiRoundTrip() async throws {
        let firstAccessor = RealHaapiAccessor()
        builderProvider.stubbedHaapiAccessor = firstAccessor
        builderProvider.stubbedError = nil

        let firstId = try await module.handleInitializeForHaapi(makeConfigRecord())
        module.handleClose(accessorId: firstId)

        XCTAssertEqual(firstAccessor.closeCalls, 1, "close() forwards to accessor.close()")
        XCTAssertThrowsError(try store.requireHaapi(firstId), "close drops the accessor")

        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        let secondId = try await module.handleInitializeForHaapi(makeConfigRecord())
        XCTAssertNotEqual(secondId, firstId, "a reopened identity gets a new id")
        XCTAssertNoThrow(try store.requireHaapi(secondId))
    }

    func test_lifecycle_oauthRoundTrip() async throws {
        builderProvider.stubbedOAuthAccessor = RealOAuthAccessor()
        builderProvider.stubbedError = nil

        let firstId = try await module.handleInitializeForOAuth(makeConfigRecord())
        module.handleClose(accessorId: firstId)
        XCTAssertThrowsError(try store.requireOAuth(firstId), "close drops the accessor")

        builderProvider.stubbedOAuthAccessor = RealOAuthAccessor()
        let secondId = try await module.handleInitializeForOAuth(makeConfigRecord())
        XCTAssertEqual(builderProvider.buildForOAuthCalls, 2, "second init invokes builderProvider again")
        XCTAssertNoThrow(try store.requireOAuth(secondId))
    }
}

// MARK: - Token binding

/// Asserts the code, category and recovery both platforms report for an invalid configuration.
private func assertInvalidConfiguration(
    _ error: Error,
    file: StaticString = #filePath,
    line: UInt = #line
) {
    let normalized = HaapiErrorNormalizer.normalize(error)
    XCTAssertEqual(normalized.code, "HAAPI_INVALID_CONFIGURATION", file: file, line: line)
    let prefix = "HAAPI_ERROR_V1::"
    let text = normalized.description
    guard text.hasPrefix(prefix),
          let data = String(text.dropFirst(prefix.count)).data(using: .utf8),
          let envelope = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
    else {
        return XCTFail("Missing or unreadable error envelope: \(text)", file: file, line: line)
    }
    XCTAssertEqual(envelope["category"] as? String, "configuration", file: file, line: line)
    let recovery = envelope["recovery"] as? [String: Any]
    XCTAssertEqual(recovery?["kind"] as? String, "unrecoverable", file: file, line: line)
    XCTAssertEqual(
        (recovery?["action"] as? [String: Any])?["kind"] as? String,
        "modifyConfiguration",
        file: file,
        line: line
    )
}

final class TokenBindingConversionTests: XCTestCase {

    // A configuration built without the factories may still carry the deprecated
    // `tokenBoundConfiguration` ({ keyPairType }). It must stay bound — reading it as "no binding"
    // would silently drop binding the developer asked for.
    func testDeprecatedSettingStaysBoundWithItsKeyType() throws {
        let deprecated = RNTokenBindingConfigurationRecord(kind: nil, keyPairType: .p256)

        let converted = try resolveTokenBinding(nil, deprecated: deprecated)

        XCTAssertTrue(converted is BoundedTokenConfiguration)
        XCTAssertEqual(converted.keyPairType, IdsvrHaapiSdk.CryptoKeyType.p256)
    }

    func testDeprecatedSettingWithoutAKeyTypeBindsWithTheDefaultKeyType() throws {
        let converted = try resolveTokenBinding(nil, deprecated: RNTokenBindingConfigurationRecord())

        XCTAssertTrue(converted is BoundedTokenConfiguration)
        XCTAssertEqual(converted.keyPairType, IdsvrHaapiSdk.CryptoKeyType.secureEnclave)
    }

    func testBothSettingsAtOnceAreAnInvalidConfiguration() throws {
        XCTAssertThrowsError(try resolveTokenBinding(
            RNTokenBindingConfigurationRecord(kind: .unbound),
            deprecated: RNTokenBindingConfigurationRecord(kind: nil, keyPairType: .p256)
        )) { error in
            assertInvalidConfiguration(error)
        }
    }

    func testWithoutTheDeprecatedSettingTheCurrentOneDecides() throws {
        XCTAssertTrue(try resolveTokenBinding(nil, deprecated: nil) is UnboundedTokenConfiguration)
        XCTAssertTrue(try resolveTokenBinding(
            RNTokenBindingConfigurationRecord(kind: .bound, keyPairType: .p256),
            deprecated: nil
        ) is BoundedTokenConfiguration)
    }

    func testBoundRecordConvertsToBindingWithTheChosenKeyType() throws {
        let cases: [(RNCryptoKeyType, IdsvrHaapiSdk.CryptoKeyType)] = [
            (.p256, .p256),
            (.secureEnclave, .secureEnclave),
            (.security, .security),
        ]
        for (recordKeyType, nativeKeyType) in cases {
            let record: RNTokenBindingConfigurationRecord? = RNTokenBindingConfigurationRecord(
                kind: .bound,
                keyPairType: recordKeyType
            )

            let converted = try record.toNativeTokenBinding()

            XCTAssertTrue(converted is BoundedTokenConfiguration, "\(recordKeyType)")
            XCTAssertEqual(converted.keyPairType, nativeKeyType, "\(recordKeyType)")
        }
    }

    func testBoundRecordWithoutAKeyTypeIsAnInvalidConfiguration() throws {
        let record: RNTokenBindingConfigurationRecord? = RNTokenBindingConfigurationRecord(kind: .bound)

        XCTAssertThrowsError(try record.toNativeTokenBinding()) { error in
            assertInvalidConfiguration(error)
        }
    }

    // Binding a developer asked for (a legacy `{ keyPairType }` object) must never silently become
    // "no binding" — a value without a mode is rejected.
    func testRecordWithoutAKindIsAnInvalidConfiguration() throws {
        let record: RNTokenBindingConfigurationRecord? = RNTokenBindingConfigurationRecord(
            kind: nil,
            keyPairType: .secureEnclave
        )

        XCTAssertThrowsError(try record.toNativeTokenBinding()) { error in
            assertInvalidConfiguration(error)
        }
    }

    // No setting at all is the only way "no binding" is read without a mode.
    func testAbsentRecordConvertsToNoTokenBinding() throws {
        let record: RNTokenBindingConfigurationRecord? = nil

        XCTAssertTrue(try record.toNativeTokenBinding() is UnboundedTokenConfiguration)
    }

    // A leftover key type must not turn "no binding" back into binding.
    func testUnboundRecordConvertsToNoTokenBindingEvenWithAKeyType() throws {
        let record: RNTokenBindingConfigurationRecord? = RNTokenBindingConfigurationRecord(
            kind: .unbound,
            keyPairType: .secureEnclave
        )

        XCTAssertTrue(try record.toNativeTokenBinding() is UnboundedTokenConfiguration)
    }

    // The native SDK rejects a DPoP at the token exchange under `UnboundedTokenConfiguration`,
    // and the HAAPI flow always holds one — so it must be withheld when binding is off.
    func testTokenExchangeGetsNoDpopWhenBindingIsOff() throws {
        let dpop = try HaapiModelFixtures.dpop()

        let provider = tokenExchangeDpopProvider(for: UnboundedTokenConfiguration(), dpop: { dpop })

        XCTAssertNil(provider())
    }

    func testTokenExchangeGetsTheHaapiDpopWhenBindingIsOn() throws {
        let dpop = try HaapiModelFixtures.dpop()

        let provider = tokenExchangeDpopProvider(
            for: BoundedTokenConfiguration(keyPairType: IdsvrHaapiSdk.CryptoKeyType.p256),
            dpop: { dpop }
        )

        XCTAssertTrue(provider() === dpop)
    }

    // Only the configuration known to bind lets the OAuth bridge make proofs, so one the native SDK adds
    // later fails closed.
    func testOnlyABoundConfigurationBindsTokens() {
        XCTAssertTrue(bindsTokens(BoundedTokenConfiguration(keyPairType: IdsvrHaapiSdk.CryptoKeyType.p256)))
        XCTAssertFalse(bindsTokens(UnboundedTokenConfiguration()))
        XCTAssertFalse(bindsTokens(AnotherTokenBinding()))
    }
}

/// A binding neither of the two the native SDK ships today.
private final class AnotherTokenBinding: NSObject, TokenBoundConfiguration, @unchecked Sendable {
    let keyPairType: IdsvrHaapiSdk.CryptoKeyType = .secureEnclave
}

// MARK: - App resolvers the SDK ignores are reported

/// An app resolver on the shared registry answering the default URL session, which the SDK owns. The shared
/// registry can't remove a resolver, so `deactivate()` switches it off once a test is done.
private final class ConflictingDefaultSessionResolver: Resolver, @unchecked Sendable {
    typealias Item = URLSession
    private let lock = NSLock()
    private var active = true
    private let session = URLSession(configuration: .ephemeral)

    func deactivate() {
        lock.lock()
        defer { lock.unlock() }
        active = false
    }

    func resolve(for key: String) -> URLSession? {
        lock.lock()
        defer { lock.unlock() }
        return active && key == "default" ? session : nil
    }
}

/// An app resolver on the shared registry answering only the custom URL session, as a correctly configured app's
/// does; switched off by `deactivate()` like ``ConflictingDefaultSessionResolver``.
private final class CustomOnlySessionResolver: Resolver, @unchecked Sendable {
    typealias Item = URLSession
    private let lock = NSLock()
    private var active = true
    private let session = URLSession(configuration: .ephemeral)

    func deactivate() {
        lock.lock()
        defer { lock.unlock() }
        active = false
    }

    func resolve(for key: String) -> URLSession? {
        lock.lock()
        defer { lock.unlock() }
        return active && key == "custom" ? session : nil
    }
}

/// The module's logger, recording what it logs at warning level; the handlers run off the test's thread, so it
/// locks.
private final class RecordingLogger: RNModuleLogger, @unchecked Sendable {
    private let lock = NSLock()
    private var collected = [String]()

    var warnings: [String] {
        lock.lock()
        defer { lock.unlock() }
        return collected
    }

    override func warning(_ message: String, tag: String? = nil) {
        lock.lock()
        defer { lock.unlock() }
        collected.append(message)
    }
}

final class IgnoredResolverWarningModuleTests: XCTestCase {
    private var module: IdsvrHaapiReactNativeSdkModule!
    private var builderProvider: RecordingBuilderProvider!
    private var conflicting: ConflictingDefaultSessionResolver!
    private var logger: RecordingLogger!

    private var expectedWarning: String {
        "NativeRegistry: \(String(reflecting: ConflictingDefaultSessionResolver.self)) answers 'default' for "
            + "iosConfig.urlSessionOption, a value the SDK always supplies itself; the SDK uses its own. To use "
            + "your resolver, have it answer 'custom' and select Custom for iosConfig.urlSessionOption."
    }

    override func setUp() {
        super.setUp()
        module = IdsvrHaapiReactNativeSdkModule(appContext: AppContext())
        builderProvider = RecordingBuilderProvider()
        module.accessorStore = HaapiAccessorStore()
        module.builderProvider = builderProvider
        module.haapiBuildLock = AsyncLock()
        logger = RecordingLogger(module: module)
        module.log = logger
        conflicting = ConflictingDefaultSessionResolver()
        NativeRegistry.shared.addResolver(conflicting)
    }

    override func tearDown() {
        conflicting.deactivate()
        module = nil
        builderProvider = nil
        super.tearDown()
    }

    func testInitializeForHaapiReportsAnAppResolverAnsweringAValueTheSdkOwns() async throws {
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedError = nil

        _ = try await module.handleInitializeForHaapi(makeConfigRecord())

        XCTAssertEqual(logger.warnings, [expectedWarning])
    }

    func testInitializeForOAuthReportsAnAppResolverAnsweringAValueTheSdkOwns() async throws {
        builderProvider.stubbedOAuthAccessor = RealOAuthAccessor()
        builderProvider.stubbedError = nil

        _ = try await module.handleInitializeForOAuth(makeConfigRecord())

        XCTAssertEqual(logger.warnings, [expectedWarning])
    }

    func testTheReportIsRepeatedAtEveryInitialization() async throws {
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedError = nil

        module.handleClose(accessorId: try await module.handleInitializeForHaapi(makeConfigRecord()))
        _ = try await module.handleInitializeForHaapi(makeConfigRecord())

        XCTAssertEqual(logger.warnings, [expectedWarning, expectedWarning])
    }

    func testACorrectlyConfiguredAppGetsNoReport() async throws {
        conflicting.deactivate()
        let customOnly = CustomOnlySessionResolver()
        NativeRegistry.shared.addResolver(customOnly)
        defer { customOnly.deactivate() }
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedError = nil

        _ = try await module.handleInitializeForHaapi(makeConfigRecord())

        XCTAssertEqual(logger.warnings, [])
    }

    // A rejected re-initialization does no work, the report included.
    func testARejectedReinitializationReportsNothing() async throws {
        builderProvider.stubbedHaapiAccessor = RealHaapiAccessor()
        builderProvider.stubbedError = nil
        _ = try await module.handleInitializeForHaapi(makeConfigRecord())

        do {
            _ = try await module.handleInitializeForHaapi(makeConfigRecord())
            XCTFail("Expected ALREADY_INITIALIZED, got success.")
        } catch {
            assertBridgeError(error, code: HaapiAccessorStore.ErrorCode.alreadyInitialized)
        }

        XCTAssertEqual(logger.warnings, [expectedWarning])
    }
}

// MARK: - Client authentication

/// iOS already reports every incomplete client-authentication configuration as an invalid
/// configuration; these pin that contract, which Android now matches.
final class ClientAuthenticationConversionTests: XCTestCase {
    private let registryWithoutBundles = NativeRegistry()

    private func record(
        _ kind: ClientAuthenticationKind,
        _ configure: (inout ClientAuthenticationMethodConfigurationRecord) -> Void = { _ in }
    ) -> ClientAuthenticationMethodConfigurationRecord {
        var record = ClientAuthenticationMethodConfigurationRecord()
        record.kind = kind
        configure(&record)
        return record
    }

    private func assertRejected(
        _ record: ClientAuthenticationMethodConfigurationRecord,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        XCTAssertThrowsError(try record.toAuthMethod(registryWithoutBundles), file: file, line: line) { error in
            assertInvalidConfiguration(error, file: file, line: line)
        }
    }

    func testSecretWithoutASecretIsAnInvalidConfiguration() {
        assertRejected(record(.secret))
    }

    func testMtlsWithAMissingFieldOrUnresolvableBundleIsAnInvalidConfiguration() {
        let complete: (inout ClientAuthenticationMethodConfigurationRecord) -> Void = {
            $0.pkcs12Filename = "client"
            $0.pkcs12Passphrase = "passphrase"
            $0.serverPEMFilename = "server"
            $0.bundleOption = .custom
        }
        assertRejected(record(.mtls) { complete(&$0); $0.pkcs12Filename = nil })
        assertRejected(record(.mtls) { complete(&$0); $0.pkcs12Passphrase = nil })
        assertRejected(record(.mtls) { complete(&$0); $0.serverPEMFilename = nil })
        // `.custom` has no bundle registered in this registry.
        assertRejected(record(.mtls) { complete(&$0) })
    }

    func testMtlsKeyPinningWithAMissingFieldOrUnresolvableBundleIsAnInvalidConfiguration() {
        let complete: (inout ClientAuthenticationMethodConfigurationRecord) -> Void = {
            $0.pkcs12Filename = "client"
            $0.pkcs12Passphrase = "passphrase"
            $0.serverKeyPinnings = []
            $0.bundleOption = .custom
        }
        assertRejected(record(.mtlsKeyPinning) { complete(&$0); $0.pkcs12Filename = nil })
        assertRejected(record(.mtlsKeyPinning) { complete(&$0); $0.pkcs12Passphrase = nil })
        assertRejected(record(.mtlsKeyPinning) { complete(&$0); $0.serverKeyPinnings = nil })
        assertRejected(record(.mtlsKeyPinning) { complete(&$0) })
    }

    func testJwtAsymmetricWithAMissingFieldOrUnresolvableBundleIsAnInvalidConfiguration() {
        let complete: (inout ClientAuthenticationMethodConfigurationRecord) -> Void = {
            $0.pemFilename = "client-key"
            $0.asymmetricAlgorithm = .es256
            $0.bundleOption = .custom
        }
        assertRejected(record(.jwtAsymmetric) { complete(&$0); $0.pemFilename = nil })
        assertRejected(record(.jwtAsymmetric) { complete(&$0); $0.asymmetricAlgorithm = nil })
        assertRejected(record(.jwtAsymmetric) { complete(&$0) })
    }

    func testJwtSymmetricWithAMissingFieldIsAnInvalidConfiguration() {
        let complete: (inout ClientAuthenticationMethodConfigurationRecord) -> Void = {
            $0.symmetricAlgorithm = .hs256
            $0.secretKey = "secret-key"
        }
        assertRejected(record(.jwtSymmetric) { complete(&$0); $0.symmetricAlgorithm = nil })
        assertRejected(record(.jwtSymmetric) { complete(&$0); $0.secretKey = nil })
    }

    // Regression pins: complete configurations still convert.
    func testCompleteConfigurationsStillConvert() throws {
        XCTAssertTrue(try record(.none).toAuthMethod(registryWithoutBundles) is ClientAuthenticationMethodNone)
        XCTAssertTrue(
            try record(.secret) { $0.secret = "s" }.toAuthMethod(registryWithoutBundles)
                is ClientAuthenticationMethodSecret
        )
        XCTAssertTrue(
            try record(.jwtSymmetric) { $0.symmetricAlgorithm = .hs256; $0.secretKey = "k" }
                .toAuthMethod(registryWithoutBundles) is ClientAuthenticationMethodJWTSymmetric
        )
    }
}

/// The insecure http opt-in reaches the native configuration unchanged, and stays off when absent.
final class InsecureHttpEndpointsConversionTests: XCTestCase {
    private func validRecord(allowInsecureHttpEndpoints: Bool?) -> RNHaapiConfigurationRecord {
        var record = RNHaapiConfigurationRecord()
        record.baseUrl = "https://idsvr.example.com"
        record.tokenEndpointUrl = "https://idsvr.example.com/oauth/v2/oauth-token"
        record.authorizationEndpointUrl = "https://idsvr.example.com/oauth/v2/oauth-authorize"
        record.isAutoRedirect = true
        record.minTokenTtl = 60
        record.iosConfig.name = "insecure-http-endpoints-conversion"
        record.iosConfig.clientId = "haapi-ios-client"
        record.iosConfig.appRedirect = "app://haapi"
        if let allowInsecureHttpEndpoints {
            record.allowInsecureHttpEndpoints = allowInsecureHttpEndpoints
        }
        return record
    }

    func testTheOptInTurnedOnReachesTheNativeConfiguration() throws {
        let configuration = try HaapiConfiguration(record: validRecord(allowInsecureHttpEndpoints: true))
        XCTAssertTrue(configuration.allowInsecureHttpEndpoints)
    }

    func testTheOptInTurnedOffReachesTheNativeConfiguration() throws {
        let configuration = try HaapiConfiguration(record: validRecord(allowInsecureHttpEndpoints: false))
        XCTAssertFalse(configuration.allowInsecureHttpEndpoints)
    }

    func testAnAbsentOptInLeavesTheNativeConfigurationHttpsOnly() throws {
        let configuration = try HaapiConfiguration(record: validRecord(allowInsecureHttpEndpoints: nil))
        XCTAssertFalse(configuration.allowInsecureHttpEndpoints)
    }

    // A real native refusal: the native SDK refuses the http address as a `HaapiError` before anything is sent, and
    // the app gets the refusal's own code, not the code of the `HaapiError` case that carries it.
    func testAnHttpAddressWithTheOptInOffIsRefusedWithTheInsecureConfigurationCode() throws {
        var record = validRecord(allowInsecureHttpEndpoints: false)
        record.baseUrl = "http://idsvr.example.com"
        let configuration = try HaapiConfiguration(record: record)

        XCTAssertThrowsError(try HaapiManager(haapiConfiguration: configuration)) { error in
            XCTAssertTrue(error is HaapiError, "the native SDK reports this refusal as a HaapiError")
            let normalized = HaapiErrorNormalizer.normalize(error)
            XCTAssertEqual(normalized.code, "HAAPI_INSECURE_CONFIGURATION")
            let text = normalized.description
            guard let data = String(text.dropFirst("HAAPI_ERROR_V1::".count)).data(using: .utf8),
                  let envelope = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
            else {
                return XCTFail("Expected an envelope, got \(text)")
            }
            XCTAssertEqual(envelope["category"] as? String, "configuration")
            let recovery = envelope["recovery"] as? [String: Any]
            XCTAssertEqual(recovery?["kind"] as? String, "unrecoverable")
            XCTAssertEqual((recovery?["action"] as? [String: Any])?["kind"] as? String, "modifyConfiguration")
        }
    }
}
