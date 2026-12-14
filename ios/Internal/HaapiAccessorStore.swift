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
import IdsvrHaapiSdk

/// Thread-safe store of the open accessors — any number of them, one per
/// identity — each a ``HaapiAccessor`` (full HAAPI flow + tokens) or an
/// ``OAuthAccessor`` (token-only mode), with the bridges built from it.
///
/// The store is the single source of truth for "which accessors are open?".
/// It is written by `initializeForHaapi` / `initializeForOAuth` / `close` on
/// the Expo module, and read by every flow / OAuth bridge method to resolve
/// the accessor its id names. Access is guarded by an `NSLock`, mirroring the
/// thread-safety pattern used by ``NativeRegistry``; the lock is held only
/// around the map, never across a build, an `await`, or a native `close()`.
///
/// **Identity.** An accessor's identity is the iOS configuration `name` — the
/// key the native SDK allows one open session per. The store refuses a second
/// accessor, of either kind, whose identity is already open or being built.
///
/// **Ids.** ``reserve(identity:)`` issues the accessor's id before anything is
/// built; the id is never reused, so a call carrying a closed accessor's id
/// can never reach a newer accessor opened with the same identity.
///
/// Visibility: `internal`. The store is consumed only by
/// ``IdsvrHaapiReactNativeSdkModule`` and helpers under `Internal/`. Tests reach
/// it via `@testable import`. This type must stay `internal`: the Records it
/// transitively touches are themselves `internal`, and the full native test
/// workspace catches the same access-control mistake the consuming app pod
/// build would catch.
final class HaapiAccessorStore: @unchecked Sendable {
    /// Process-wide singleton. Tests should construct their own instance.
    static let shared = HaapiAccessorStore()

    /// Stable error codes surfaced to JS via `error.code`. These must stay
    /// backwards-compatible once shipped.
    enum ErrorCode {
        static let alreadyInitialized = "HAAPI_ACCESSOR_ALREADY_INITIALIZED"
        static let notInitialized = "HAAPI_ACCESSOR_NOT_INITIALIZED"
        static let wrongKind = "HAAPI_ACCESSOR_WRONG_KIND"
        /// Raised by the flow bridge when a `submitForm` / `followLink`
        /// record can't be matched to a cached native model — typically
        /// because the host kept a `FormAction` / `Link` from another flow:
        /// an earlier one, or another accessor's.
        static let flowCacheMiss = "HAAPI_FLOW_CACHE_MISS"
    }

    /// Errors thrown by the store. Each case maps to a stable string code in
    /// ``ErrorCode``; the bridge layer uses ``code`` when re-throwing into
    /// JavaScript so callers can branch on `error.code`.
    enum StoreError: Error, Equatable {
        /// `reserve(identity:)` called for an identity that is open or being built.
        case alreadyInitialized
        /// No open accessor has the id — unknown, still being built, or closed.
        case notInitialized
        /// `requireHaapi(_:)` called with an OAuth-only accessor's id.
        case wrongKind
        /// `submitForm` / `followLink` record didn't match any cached
        /// native model — see ``ErrorCode/flowCacheMiss``.
        case flowCacheMiss(reason: String)

        /// The stable error code that should be surfaced to JavaScript.
        var code: String {
            switch self {
            case .alreadyInitialized: return ErrorCode.alreadyInitialized
            case .notInitialized: return ErrorCode.notInitialized
            case .wrongKind: return ErrorCode.wrongKind
            case .flowCacheMiss: return ErrorCode.flowCacheMiss
            }
        }

        static func == (lhs: StoreError, rhs: StoreError) -> Bool {
            switch (lhs, rhs) {
            case (.alreadyInitialized, .alreadyInitialized),
                 (.notInitialized, .notInitialized),
                 (.wrongKind, .wrongKind):
                return true
            case let (.flowCacheMiss(l), .flowCacheMiss(r)):
                return l == r
            default:
                return false
            }
        }
    }

    /// An open accessor: the native accessor and the bridges built from it.
    struct Entry: Sendable {
        let accessor: any HaapiManagerAccessor
        /// The flow bridge — present only for a ``HaapiAccessor``. It owns the
        /// accessor's flow cache.
        let flowBridge: RNHaapiManagerBridge?
        let oauthBridge: RNOAuthTokenManagerBridge
    }

    private enum Slot {
        /// Claimed by an initialization still building its accessor.
        case reserved(identity: String)
        case open(identity: String, entry: Entry)

        var identity: String {
            switch self {
            case let .reserved(identity), let .open(identity, _): return identity
            }
        }
    }

    private let lock = NSLock()
    private var slots: [String: Slot] = [:]

    /// Creates a new empty store. The ``shared`` singleton is the runtime
    /// instance; this initializer exists for isolated unit tests.
    init() {}

    /// Claims `identity` for an initialization about to build, and issues the
    /// accessor's id. Callers must follow a success with exactly one of
    /// ``commit(_:entry:)`` or ``cancelReservation(_:)``.
    ///
    /// Claiming before the build is what keeps a refused initialization from
    /// doing any native work: the native SDK would otherwise detect the
    /// duplicate itself, with its own error, after building.
    ///
    /// - Throws: ``StoreError/alreadyInitialized`` if an accessor with
    ///   `identity` is open or being built.
    func reserve(identity: String) throws -> String {
        lock.lock()
        defer { lock.unlock() }
        if slots.values.contains(where: { $0.identity == identity }) {
            throw StoreError.alreadyInitialized
        }
        let id = UUID().uuidString
        slots[id] = .reserved(identity: identity)
        return id
    }

    /// Releases the reservation `id` after a failed build, so one bad
    /// configuration cannot block its identity. Does nothing once `id` is open
    /// or gone — a late cancel never releases anything else.
    func cancelReservation(_ id: String) {
        lock.lock()
        defer { lock.unlock() }
        if case .reserved = slots[id] {
            slots[id] = nil
        }
    }

    /// Checks that the reservation `id` still stands, so an init that waited to
    /// build doesn't build for a JS context that is gone.
    /// - Throws: ``StoreError/notInitialized`` if the reservation is gone —
    ///   closed, or dropped by ``clear()``.
    func requireReserved(_ id: String) throws {
        lock.lock()
        defer { lock.unlock() }
        guard case .reserved = slots[id] else { throw StoreError.notInitialized }
    }

    /// Opens the accessor `id` reserved.
    /// - Throws: ``StoreError/notInitialized`` if the reservation is gone —
    ///   closed, or dropped by ``clear()`` when the JS context went away. The
    ///   caller then closes what it built: nothing could ever close it here.
    func commit(_ id: String, entry: Entry) throws {
        lock.lock()
        defer { lock.unlock() }
        guard case let .reserved(identity) = slots[id] else { throw StoreError.notInitialized }
        slots[id] = .open(identity: identity, entry: entry)
    }

    /// The flow bridge of the HAAPI accessor `id`.
    /// - Throws:
    ///   - ``StoreError/notInitialized`` if no accessor is open with `id`.
    ///   - ``StoreError/wrongKind`` if it is OAuth-only.
    func requireHaapi(_ id: String) throws -> RNHaapiManagerBridge {
        guard let flowBridge = try requireEntry(id).flowBridge else { throw StoreError.wrongKind }
        return flowBridge
    }

    /// The OAuth bridge of the accessor `id`, of either kind.
    /// - Throws: ``StoreError/notInitialized`` if no accessor is open with `id`.
    func requireOAuth(_ id: String) throws -> RNOAuthTokenManagerBridge {
        try requireEntry(id).oauthBridge
    }

    private func requireEntry(_ id: String) throws -> Entry {
        lock.lock()
        defer { lock.unlock() }
        guard case let .open(_, entry) = slots[id] else { throw StoreError.notInitialized }
        return entry
    }

    /// Closes the accessor `id` and frees its identity: removes it, then —
    /// outside the lock — closes its native ``HaapiManager`` (a
    /// ``HaapiAccessor`` only; an ``OAuthAccessor`` holds none). Ends a
    /// reservation too, so a build still running for `id` cannot commit. Does
    /// nothing for an id that is not there.
    ///
    /// - Returns: the closed accessor's flow bridge, for the caller to clear its cache.
    @discardableResult
    func close(_ id: String) -> RNHaapiManagerBridge? {
        lock.lock()
        let removed = slots.removeValue(forKey: id)
        lock.unlock()
        guard case let .open(_, entry) = removed else { return nil }
        // HaapiAccessor.close() default is provided via protocol extension in the SDK,
        // forwarding to haapiManager.close(). Mocks may override close() to record.
        (entry.accessor as? HaapiAccessor)?.close()
        return entry.flowBridge
    }

    /// Closes every accessor and drops every reservation, so a build still
    /// running cannot commit — called when the JS context goes away, leaving
    /// nothing that could close what it would store.
    ///
    /// - Returns: the closed accessors' flow bridges, for the caller to clear their caches.
    @discardableResult
    func clear() -> [RNHaapiManagerBridge] {
        lock.lock()
        let removed = slots
        slots = [:]
        lock.unlock()
        return removed.values.compactMap { slot in
            guard case let .open(_, entry) = slot else { return nil }
            (entry.accessor as? HaapiAccessor)?.close()
            return entry.flowBridge
        }
    }
}
