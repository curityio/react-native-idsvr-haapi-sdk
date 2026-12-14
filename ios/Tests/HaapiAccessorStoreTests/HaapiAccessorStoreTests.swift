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
@testable import RNIdsvrHaapiSdk

// MARK: - Mock Accessors
//
// HaapiAccessor / OAuthAccessor are @objc protocols in the native SDK. Mocks
// must inherit NSObject and conform to the protocol. The store never reads
// `haapiManager` / `oAuthTokenManager` itself — the module builds the bridges
// from them — so trapping in those getters is the right failure mode here.

// `@unchecked Sendable`: HaapiAccessor inherits Sendable from
// HaapiManagerAccessor; Swift 6 then forbids mutable stored properties on
// conforming types. The counter is guarded by a lock because `close()` runs
// outside the store's lock, possibly on another thread.

private final class MockHaapiAccessor: NSObject, HaapiAccessor, @unchecked Sendable {
    private let lock = NSLock()
    private var _closeCount = 0
    var closeCount: Int { lock.withLock { _closeCount } }

    /// Records invocations from the store. Overrides the protocol-extension
    /// default that would otherwise forward to `haapiManager.close()`.
    func close() {
        lock.withLock { _closeCount += 1 }
    }

    var haapiManager: HaapiManager {
        fatalError("MockHaapiAccessor.haapiManager is not available in store unit tests.")
    }

    var oAuthTokenManager: OAuthTokenManager {
        fatalError("MockHaapiAccessor.oAuthTokenManager is not available in store unit tests.")
    }
}

private final class MockOAuthAccessor: NSObject, OAuthAccessor, @unchecked Sendable {
    var oAuthTokenManager: OAuthTokenManager {
        fatalError("MockOAuthAccessor.oAuthTokenManager is not available in store unit tests.")
    }
}

/// Re-enters the store from inside `close()` to pin that the store's lock is
/// released **before** a native `close()` runs: `NSLock` is non-reentrant, so
/// a held lock would deadlock the `requireOAuth` below.
private final class ReentrantCloseAccessor: NSObject, HaapiAccessor, @unchecked Sendable {
    private(set) var closeCount = 0
    private(set) var observedRequireError: HaapiAccessorStore.StoreError?
    var store: HaapiAccessorStore?
    var id: String?

    func close() {
        closeCount += 1
        guard let store, let id else { return }
        do {
            _ = try store.requireOAuth(id)
        } catch let error as HaapiAccessorStore.StoreError {
            observedRequireError = error
        } catch {
            // only StoreError is interesting here
        }
    }

    var haapiManager: HaapiManager {
        fatalError("ReentrantCloseAccessor.haapiManager is not available in store unit tests.")
    }
    var oAuthTokenManager: OAuthTokenManager {
        fatalError("ReentrantCloseAccessor.oAuthTokenManager is not available in store unit tests.")
    }
}

/// A count several threads can bump at once.
private final class Counter: @unchecked Sendable {
    private let lock = NSLock()
    private var _value = 0
    var value: Int { lock.withLock { _value } }
    func increment() { lock.withLock { _value += 1 } }
}

// MARK: - Bridge doubles
//
// An entry holds the bridges built from its accessor. The store only stores
// and returns them, so the invokers behind them are never called.

private struct UnusedFlowInvoker: HaapiFlowInvoker {
    func start() async -> HaapiResult { fatalError("not used by the store") }
    func submitForm(_ form: FormActionModel, parameters: [String: any Sendable]) async -> HaapiResult {
        fatalError("not used by the store")
    }
    func followLink(_ link: Link) async -> HaapiResult { fatalError("not used by the store") }
}

private struct UnusedOAuthInvoker: OAuthTokenInvoker {
    func fetchAccessToken(authorizationCode: String, dpop: Dpop?, additionalParameters: [String: String]?)
        async -> TokenResponse { fatalError("not used by the store") }
    func refreshAccessToken(refreshToken: String, additionalParameters: [String: String]?)
        async -> TokenResponse { fatalError("not used by the store") }
    func revokeAccessToken(token: String) async -> TokenRevocationResponse { fatalError("not used by the store") }
    func revokeRefreshToken(token: String) async -> TokenRevocationResponse { fatalError("not used by the store") }
    func dpop(forAccessToken accessToken: String) throws -> Dpop? { fatalError("not used by the store") }
    func createProof(dpop: Dpop, httpMethod: String, url: URL, nonce: String?, accessToken: String) throws -> String {
        fatalError("not used by the store")
    }
}

private func haapiEntry(_ accessor: HaapiAccessor = MockHaapiAccessor()) -> HaapiAccessorStore.Entry {
    HaapiAccessorStore.Entry(
        accessor: accessor,
        flowBridge: RNHaapiManagerBridge(invoker: UnusedFlowInvoker()),
        oauthBridge: RNOAuthTokenManagerBridge(invoker: UnusedOAuthInvoker())
    )
}

private func oauthEntry() -> HaapiAccessorStore.Entry {
    HaapiAccessorStore.Entry(
        accessor: MockOAuthAccessor(),
        flowBridge: nil,
        oauthBridge: RNOAuthTokenManagerBridge(invoker: UnusedOAuthInvoker())
    )
}

// MARK: - Tests

final class HaapiAccessorStoreTests: XCTestCase {

    /// Reserves `identity` and commits `entry` under it, returning the accessor id.
    private func open(_ store: HaapiAccessorStore, _ identity: String, _ entry: HaapiAccessorStore.Entry) throws -> String {
        let id = try store.reserve(identity: identity)
        try store.commit(id, entry: entry)
        return id
    }

    private func assertStoreError(
        _ expected: HaapiAccessorStore.StoreError,
        file: StaticString = #filePath,
        line: UInt = #line,
        _ body: () throws -> Void
    ) {
        XCTAssertThrowsError(try body(), file: file, line: line) { error in
            XCTAssertEqual(error as? HaapiAccessorStore.StoreError, expected, file: file, line: line)
        }
    }

    // MARK: - Distinct identities

    func testReserveIssuesADistinctIdPerIdentity() throws {
        let store = HaapiAccessorStore()

        let ids = try ["account-a", "account-b", "account-c"].map { try store.reserve(identity: $0) }

        XCTAssertEqual(Set(ids).count, 3)
    }

    func testCommittedAccessorsWithDistinctIdentitiesEachResolveTheirOwnBridges() throws {
        let store = HaapiAccessorStore()
        let first = haapiEntry()
        let second = haapiEntry()
        let third = oauthEntry()

        let firstId = try open(store, "account-a", first)
        let secondId = try open(store, "account-b", second)
        let thirdId = try open(store, "account-c", third)

        XCTAssertTrue(try store.requireHaapi(firstId) === first.flowBridge)
        XCTAssertTrue(try store.requireHaapi(secondId) === second.flowBridge)
        XCTAssertTrue(try store.requireOAuth(firstId) === first.oauthBridge)
        XCTAssertTrue(try store.requireOAuth(secondId) === second.oauthBridge)
        XCTAssertTrue(try store.requireOAuth(thirdId) === third.oauthBridge)
    }

    func testRequireHaapiForAnOAuthOnlyAccessorThrowsWrongKind() throws {
        let store = HaapiAccessorStore()
        let id = try open(store, "account-a", oauthEntry())

        assertStoreError(.wrongKind) { _ = try store.requireHaapi(id) }
    }

    // MARK: - Same identity is refused (HSRN-42 order: the claim precedes any build)

    func testReserveRefusesAnIdentityHeldByAnOpenHaapiAccessor() throws {
        let store = HaapiAccessorStore()
        _ = try open(store, "account-a", haapiEntry())

        assertStoreError(.alreadyInitialized) { _ = try store.reserve(identity: "account-a") }
    }

    func testReserveRefusesAnIdentityHeldByAnOpenOAuthAccessor() throws {
        let store = HaapiAccessorStore()
        _ = try open(store, "account-a", oauthEntry())

        assertStoreError(.alreadyInitialized) { _ = try store.reserve(identity: "account-a") }
    }

    /// The claim is what keeps a second build for the same identity from
    /// reaching the native SDK's own duplicate detection.
    func testReserveRefusesAnIdentityStillBeingBuilt() throws {
        let store = HaapiAccessorStore()
        _ = try store.reserve(identity: "account-a")

        assertStoreError(.alreadyInitialized) { _ = try store.reserve(identity: "account-a") }
    }

    func testIdentitiesAreComparedExactly() throws {
        let store = HaapiAccessorStore()
        _ = try open(store, "account-a", haapiEntry())

        _ = try store.reserve(identity: "Account-A")
        _ = try store.reserve(identity: "account-a ")
    }

    func testRacingReservesForOneIdentityLetExactlyOneWin() {
        let store = HaapiAccessorStore()
        let won = Counter()
        let refused = Counter()

        DispatchQueue.concurrentPerform(iterations: 50) { _ in
            do {
                _ = try store.reserve(identity: "account-a")
                won.increment()
            } catch HaapiAccessorStore.StoreError.alreadyInitialized {
                refused.increment()
            } catch {
                XCTFail("unexpected \(error)")
            }
        }

        XCTAssertEqual(won.value, 1)
        XCTAssertEqual(refused.value, 49)
    }

    // MARK: - Reservations

    /// A reservation is a claim on the identity, not an accessor: calls for its
    /// id see an accessor that is not open yet.
    func testAReservedIdIsNotYetUsable() throws {
        let store = HaapiAccessorStore()
        let id = try store.reserve(identity: "account-a")

        assertStoreError(.notInitialized) { _ = try store.requireHaapi(id) }
        assertStoreError(.notInitialized) { _ = try store.requireOAuth(id) }
    }

    /// A failed build hands its identity back, so one bad configuration cannot
    /// block that identity — and only that reservation is released.
    func testCancelReservationFreesOnlyThatIdentity() throws {
        let store = HaapiAccessorStore()
        let first = try store.reserve(identity: "account-a")
        _ = try store.reserve(identity: "account-b")

        store.cancelReservation(first)

        _ = try store.reserve(identity: "account-a")
        assertStoreError(.alreadyInitialized) { _ = try store.reserve(identity: "account-b") }
    }

    /// A stale build cancelling late must not release an open accessor.
    func testCancelReservationOfAnOpenAccessorDoesNothing() throws {
        let store = HaapiAccessorStore()
        let entry = haapiEntry()
        let id = try open(store, "account-a", entry)

        store.cancelReservation(id)

        XCTAssertTrue(try store.requireHaapi(id) === entry.flowBridge)
    }

    /// A stale build cancelling late, after a teardown dropped its claim, must
    /// not release a newer claim on the same identity.
    func testAStaleCancelReservationLeavesANewerClaimOnItsIdentity() throws {
        let store = HaapiAccessorStore()
        let stale = try store.reserve(identity: "account-a")
        store.clear()
        _ = try store.reserve(identity: "account-a")

        store.cancelReservation(stale)

        assertStoreError(.alreadyInitialized) { _ = try store.reserve(identity: "account-a") }
    }

    func testCommitForAnUnknownIdThrowsNotInitialized() {
        let store = HaapiAccessorStore()

        assertStoreError(.notInitialized) { try store.commit("never-issued", entry: haapiEntry()) }
    }

    // MARK: - Unknown and closed ids

    func testRequireForAnUnknownIdThrowsNotInitialized() {
        let store = HaapiAccessorStore()

        assertStoreError(.notInitialized) { _ = try store.requireHaapi("never-issued") }
        assertStoreError(.notInitialized) { _ = try store.requireOAuth("never-issued") }
    }

    // MARK: - close(id)

    func testCloseRemovesOnlyThatAccessorAndClosesItsNativeAccessor() throws {
        let store = HaapiAccessorStore()
        let firstAccessor = MockHaapiAccessor()
        let secondAccessor = MockHaapiAccessor()
        let first = haapiEntry(firstAccessor)
        let second = haapiEntry(secondAccessor)
        let firstId = try open(store, "account-a", first)
        let secondId = try open(store, "account-b", second)

        let tornDown = store.close(firstId)

        XCTAssertTrue(tornDown === first.flowBridge, "close returns the flow bridge so its cache can be cleared")
        XCTAssertEqual(firstAccessor.closeCount, 1)
        XCTAssertEqual(secondAccessor.closeCount, 0)
        assertStoreError(.notInitialized) { _ = try store.requireHaapi(firstId) }
        XCTAssertTrue(try store.requireHaapi(secondId) === second.flowBridge)
    }

    func testCloseFreesTheIdentityAndANewAccessorGetsANewId() throws {
        let store = HaapiAccessorStore()
        let oldId = try open(store, "account-a", haapiEntry())
        store.close(oldId)

        let newEntry = haapiEntry()
        let newId = try open(store, "account-a", newEntry)

        XCTAssertNotEqual(newId, oldId)
        assertStoreError(.notInitialized) { _ = try store.requireHaapi(oldId) }
        XCTAssertTrue(try store.requireHaapi(newId) === newEntry.flowBridge)
    }

    func testClosingTwiceOrAnUnknownIdIsANoOp() throws {
        let store = HaapiAccessorStore()
        let accessor = MockHaapiAccessor()
        let id = try open(store, "account-a", haapiEntry(accessor))

        store.close(id)
        XCTAssertNil(store.close(id))
        XCTAssertNil(store.close("never-issued"))

        XCTAssertEqual(accessor.closeCount, 1)
    }

    func testClosingAnOAuthOnlyAccessorReturnsNoFlowBridge() throws {
        let store = HaapiAccessorStore()
        let id = try open(store, "account-a", oauthEntry())

        XCTAssertNil(store.close(id))
        assertStoreError(.notInitialized) { _ = try store.requireOAuth(id) }
    }

    /// `close(id)` ends that accessor even while it is still being built: the
    /// build's commit then fails, and the module closes what it built.
    func testClosingAReservedIdMakesItsCommitFail() throws {
        let store = HaapiAccessorStore()
        let id = try store.reserve(identity: "account-a")

        store.close(id)

        assertStoreError(.notInitialized) { try store.commit(id, entry: haapiEntry()) }
    }

    // MARK: - clear()

    func testClearClosesEveryHaapiAccessorAndReturnsEveryFlowBridge() throws {
        let store = HaapiAccessorStore()
        let firstAccessor = MockHaapiAccessor()
        let secondAccessor = MockHaapiAccessor()
        let first = haapiEntry(firstAccessor)
        let second = haapiEntry(secondAccessor)
        let firstId = try open(store, "account-a", first)
        let secondId = try open(store, "account-b", second)
        let oauthId = try open(store, "account-c", oauthEntry())

        let tornDown = store.clear()

        XCTAssertEqual(tornDown.count, 2)
        XCTAssertTrue(tornDown.contains { $0 === first.flowBridge })
        XCTAssertTrue(tornDown.contains { $0 === second.flowBridge })
        XCTAssertEqual(firstAccessor.closeCount, 1)
        XCTAssertEqual(secondAccessor.closeCount, 1)
        for id in [firstId, secondId, oauthId] {
            assertStoreError(.notInitialized) { _ = try store.requireOAuth(id) }
        }
    }

    /// The JS context is gone after `clear()`, so a build still in flight must
    /// not store its accessor: nothing could ever close it.
    func testClearDropsPendingReservationsSoTheirCommitFails() throws {
        let store = HaapiAccessorStore()
        let id = try store.reserve(identity: "account-a")

        store.clear()

        assertStoreError(.notInitialized) { try store.commit(id, entry: haapiEntry()) }
        _ = try store.reserve(identity: "account-a")
    }

    /// An init waiting to build checks its claim first: after `clear()` it
    /// must not build at all.
    func testClearDropsPendingReservationsSoRequireReservedFails() throws {
        let store = HaapiAccessorStore()
        let id = try store.reserve(identity: "account-a")
        XCTAssertNoThrow(try store.requireReserved(id))

        store.clear()

        assertStoreError(.notInitialized) { try store.requireReserved(id) }
    }

    func testClearOnAnEmptyStoreIsANoOp() {
        XCTAssertTrue(HaapiAccessorStore().clear().isEmpty)
    }

    // MARK: - Lock-release ordering

    /// The store must release its lock **before** a native accessor's
    /// `close()`: a re-entrant store call from inside `close()` would deadlock
    /// on the non-reentrant `NSLock`. A regression times the expectation out
    /// instead of hanging the process.
    func testCloseAndClearRunNativeCloseOutsideTheLock() throws {
        for teardown in ["close", "clear"] {
            let store = HaapiAccessorStore()
            let accessor = ReentrantCloseAccessor()
            let id = try open(store, "account-a", haapiEntry(accessor))
            accessor.store = store
            accessor.id = id

            let done = expectation(description: "\(teardown) completes without deadlocking")
            DispatchQueue.global().async {
                if teardown == "close" { store.close(id) } else { store.clear() }
                done.fulfill()
            }
            wait(for: [done], timeout: 5.0)

            XCTAssertEqual(accessor.closeCount, 1, teardown)
            XCTAssertEqual(accessor.observedRequireError, .notInitialized,
                           "\(teardown): the accessor is already gone when its native close runs")
        }
    }

    // MARK: - Concurrency smoke test

    func testConcurrentOpensAndClosesLeaveAConsistentStore() {
        let store = HaapiAccessorStore()

        DispatchQueue.concurrentPerform(iterations: 1000) { i in
            let identity = "account-\(i % 7)"
            if i.isMultiple(of: 3) {
                store.clear()
            } else if let id = try? store.reserve(identity: identity) {
                _ = try? store.commit(id, entry: haapiEntry())
                if i.isMultiple(of: 2) { store.close(id) }
            }
        }

        store.clear()
        XCTAssertTrue(store.clear().isEmpty)
        for n in 0..<7 {
            XCTAssertNoThrow(try store.reserve(identity: "account-\(n)"), "every identity is free after clear()")
        }
    }
}
